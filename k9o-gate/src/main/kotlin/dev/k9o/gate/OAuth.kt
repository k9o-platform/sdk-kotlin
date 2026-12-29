package dev.k9o.gate

import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import okhttp3.CookieJar
import okhttp3.FormBody
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.InterruptedIOException
import java.net.URI
import java.net.URISyntaxException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * Opens [authorizeUrl] in a browser and returns the full URL the browser was sent back to on [redirectUri], or null when
 * the user closed the browser. It must not change the returned URL. On Android this wraps a Custom Tab (see the README).
 */
typealias OAuthBrowser = suspend (authorizeUrl: String, redirectUri: String) -> String?

/** A signed-in end user's verified access token and its claims. [toString] leaves the token out. */
data class OAuthSession(
    val accessToken: String,
    /** `exp`, in seconds since the epoch. */
    val expiresAt: Long,
    /** The end user's id (`eu_...`). */
    val sub: String,
    /** The app session's id (`eus_...`). */
    val sid: String,
    /** The app the token was issued to (`app_...`): always this client's `clientId`. */
    val appId: String,
    /** The end user's group names. Empty when the token carries none. */
    val groups: List<String>,
    val roles: List<String>,
    /** When the end user last authenticated, in seconds since the epoch, or null when the token carries none. */
    val authTime: Long?,
    /** How the end user authenticated (`pwd`, `hwk`, `otp`, `mfa`, `fed`). Empty when the token carries none. */
    val amr: List<String>,
) {
    override fun toString(): String = "OAuthSession(sub=$sub, sid=$sid, appId=$appId, expiresAt=$expiresAt, accessToken=[removed])"
}

/** The result of [OAuthClient.authorize]: pass it to [OAuthClient.exchangeCode], once, within 60 seconds. It holds no token. */
class AuthorizationGrant internal constructor(code: String, verifier: String) {
    internal class Pending(val code: String, val verifier: String)

    private val pending = AtomicReference<Pending?>(Pending(code, verifier))

    /** Takes the code and verifier; every later call gets null, so a grant is spent by its first exchange. */
    internal fun take(): Pending? = pending.getAndSet(null)

    override fun toString(): String = "AuthorizationGrant"
}

/**
 * An in-memory [TokenStore] FOR TESTS ONLY. It keeps the session in a variable, so the session is lost when the process
 * ends and is readable by any code in the process. Never use it in an app.
 */
class InMemoryTokenStoreForTestsOnly : TokenStore {
    @Volatile private var value: String? = null
    override fun save(token: String) { value = token }
    override fun load(): String? = value
    override fun delete() { value = null }

    /** The stored record, for a test's assertions. */
    fun peek(): String? = value
}

/** The fields of the Gate host's RFC 8414 metadata this client relies on. */
data class AuthorizationServerMetadata(
    val issuer: String,
    val authorizationEndpoint: String,
    val tokenEndpoint: String,
    val revocationEndpoint: String,
    val responseTypesSupported: List<String>,
    val grantTypesSupported: List<String>,
    val codeChallengeMethodsSupported: List<String>,
    val authorizationResponseIssParameterSupported: Boolean,
)

// MARK: - configuration

private fun configError(
    field: String,
    reason: String,
    message: String,
    code: String = "K9O_INVALID_FIELD_VALUE",
) = K9OGateConfigException(code = code, message = message, context = mapOf("field" to field, "reason" to reason))

private fun hostWithBrackets(u: HttpUrl) = if (u.host.contains(':')) "[${u.host}]" else u.host

private fun originOf(u: HttpUrl): String =
    "${u.scheme}://${hostWithBrackets(u)}" + if (u.port != HttpUrl.defaultPort(u.scheme)) ":${u.port}" else ""

/** The origin of [value] when it is exactly an https origin (or loopback http with the test flag); else a config error. */
internal fun checkOrigin(field: String, value: String?, allowLoopbackHttp: Boolean): String {
    if (value.isNullOrEmpty()) throw configError(field, "required", "$field is required", "K9O_INVALID_BASE_URL")
    val u = value.toHttpUrlOrNull() ?: throw configError(field, "not_url", "$field is not a URL", "K9O_INVALID_BASE_URL")
    if (u.username.isNotEmpty() || u.password.isNotEmpty()) throw configError(field, "userinfo", "$field must not carry credentials", "K9O_INVALID_BASE_URL")
    if (u.encodedPath != "/" || u.query != null || u.fragment != null || value.contains('?') || value.contains('#')) {
        throw configError(field, "not_origin", "$field must be an origin, with no path, query or fragment", "K9O_INVALID_BASE_URL")
    }
    if (u.scheme == "https") return originOf(u)
    if (u.scheme == "http" && allowLoopbackHttp && InsecureHttp.isLoopbackHost(u.host)) return originOf(u)
    throw configError(field, "insecure_scheme", "$field must be https", "K9O_INVALID_BASE_URL")
}

private val CLIENT_ID = Regex("^app_[A-Za-z0-9]{8,40}$")
private val PROJECT_SLUG = Regex("^[a-z0-9][a-z0-9-]{0,62}$")
private val GATE_LABEL = Regex("^gate(-staging)?-([a-z]{2}[0-9]{2})$")

// Printable ASCII without space, `?` or `#`: a redirect is an exact URL with no query or fragment.
private val REDIRECT = Regex("^[\\x21-\\x22\\x24-\\x3e\\x40-\\x7e]{1,1024}$")

private fun checkRedirectUri(value: String, allowLoopbackHttp: Boolean): String {
    val bad = { configError("redirectUri", "not_redirect_uri", "redirectUri must be an exact URL with no query or fragment") }
    if (!REDIRECT.matches(value)) throw bad()
    val u = try { URI(value) } catch (e: URISyntaxException) { throw bad() }
    val scheme = u.scheme ?: throw bad()
    if (u.rawUserInfo != null) throw configError("redirectUri", "userinfo", "redirectUri must not carry credentials")
    if (scheme.lowercase() == "http") {
        val host = u.host ?: throw bad()
        val loopback = InsecureHttp.isLoopbackHost(host) && (allowLoopbackHttp || host in listOf("127.0.0.1", "[::1]", "localhost"))
        if (!loopback) throw configError("redirectUri", "insecure_scheme", "An http redirectUri must be on a loopback host")
    }
    return value
}

/**
 * The region API issuer of the project's end-user tokens: `<scheme>://<api family>-<region>.<apex>[:port]`, the family
 * and apex read from the API host and the region from the Gate host. Null when either host has another shape.
 */
internal fun deriveTokenIssuer(apiBaseUrl: String, gateOrigin: String): String? {
    val api = apiBaseUrl.toHttpUrlOrNull() ?: return null
    val gate = gateOrigin.toHttpUrlOrNull() ?: return null
    val host = parseApiHost(api.host) ?: return null
    val labels = gate.host.lowercase().split(".")
    if (labels.size < 3) return null
    val m = GATE_LABEL.matchEntire(labels[1]) ?: return null
    val gateStaging = m.groupValues[1].isNotEmpty()
    if (gateStaging != (host.family == "api-staging")) return null
    val port = if (api.port == HttpUrl.defaultPort(api.scheme)) "" else ":${api.port}"
    return "${api.scheme}://${host.family}-${m.groupValues[2]}.${host.apex}$port"
}

// MARK: - the callback

private val CALLBACK_KEYS = setOf("code", "state", "iss", "error", "error_description", "error_uri")
private const val MAX_CALLBACK_LENGTH = 16 * 1024
private val CODE = Regex("^[\\x21-\\x7e]{1,4096}$")
private val AUTHORIZATION_ERRORS = setOf(
    "invalid_request", "unauthorized_client", "access_denied", "unsupported_response_type", "invalid_scope", "server_error", "temporarily_unavailable",
)

private fun refused(r: OAuthError.CallbackRefusal) = OAuthError.CallbackRefused(r)

/** `application/x-www-form-urlencoded` decoding: `+` is a space, `%XX` is a byte, and the bytes must be UTF-8. Null otherwise. */
private fun formDecode(s: String): String? {
    val out = java.io.ByteArrayOutputStream(s.length)
    var i = 0
    while (i < s.length) {
        val c = s[i]
        when {
            c == '+' -> { out.write(' '.code); i++ }
            c == '%' -> {
                if (i + 2 >= s.length) return null
                val hi = Character.digit(s[i + 1], 16)
                val lo = Character.digit(s[i + 2], 16)
                if (hi < 0 || lo < 0) return null
                out.write(hi * 16 + lo)
                i += 3
            }
            c.code < 0x80 -> { out.write(c.code); i++ }
            else -> {
                val cp = s.codePointAt(i)
                out.write(String(Character.toChars(cp)).toByteArray(Charsets.UTF_8))
                i += Character.charCount(cp)
            }
        }
    }
    return utf8Strict(out.toByteArray())
}

/** The `name=value` pairs of a query or fragment, in order. Null when a pair is not valid percent-encoding. */
private fun formPairs(text: String): List<Pair<String, String>>? {
    val out = ArrayList<Pair<String, String>>()
    for (seg in text.split('&')) {
        if (seg.isEmpty()) continue
        val eq = seg.indexOf('=')
        val name = formDecode(if (eq < 0) seg else seg.substring(0, eq)) ?: return null
        val value = formDecode(if (eq < 0) "" else seg.substring(eq + 1)) ?: return null
        out.add(name to value)
    }
    return out
}

/**
 * Check a callback URL against the registered redirect, the Gate origin and the expected state. Returns the code. Throws
 * [OAuthError.CallbackRefused] or [OAuthError.Authorization]. Nothing the callback carried is put in either.
 */
internal fun parseAuthorizationCallback(callbackUrl: String, redirectUri: String, gateOrigin: String, state: String): String {
    if (callbackUrl.length > MAX_CALLBACK_LENGTH) throw refused(OAuthError.CallbackRefusal.MALFORMED_CALLBACK)
    val cut = callbackUrl.indexOfFirst { it == '?' || it == '#' }
    val base = if (cut == -1) callbackUrl else callbackUrl.substring(0, cut)
    if (base != redirectUri) throw refused(OAuthError.CallbackRefusal.REDIRECT_MISMATCH)
    val rest = if (cut == -1) "" else callbackUrl.substring(cut)
    val query: String
    val fragment: String
    if (rest.startsWith("?")) {
        val hash = rest.indexOf('#')
        query = if (hash == -1) rest.substring(1) else rest.substring(1, hash)
        fragment = if (hash == -1) "" else rest.substring(hash + 1)
    } else {
        query = ""
        fragment = if (rest.startsWith("#")) rest.substring(1) else ""
    }
    val params = formPairs(query) ?: throw refused(OAuthError.CallbackRefusal.MALFORMED_CALLBACK)
    // The Gate host answers in the query. A fragment that also carries response parameters is ambiguous: refused.
    if (fragment.isNotEmpty()) {
        val frag = formPairs(fragment) ?: throw refused(OAuthError.CallbackRefusal.MALFORMED_CALLBACK)
        if (frag.any { it.first in CALLBACK_KEYS }) throw refused(OAuthError.CallbackRefusal.FRAGMENT_PARAMS)
    }
    val seen = HashSet<String>()
    for ((k, _) in params) if (!seen.add(k)) throw refused(OAuthError.CallbackRefusal.DUPLICATE_PARAM)
    val byName = params.toMap()
    // RFC 9207: the issuer is checked before anything else in the answer, the error included.
    val iss = byName["iss"] ?: throw refused(OAuthError.CallbackRefusal.ISS_MISSING)
    if (!timingSafeEqualString(iss, gateOrigin)) throw refused(OAuthError.CallbackRefusal.ISS_MISMATCH)
    val got = byName["state"]
    if (got == null || !timingSafeEqualString(got, state)) throw refused(OAuthError.CallbackRefusal.STATE_MISMATCH)
    val error = byName["error"]
    if (error != null) throw OAuthError.Authorization(if (error in AUTHORIZATION_ERRORS) error else "unknown")
    val code = byName["code"]
    if (code == null || !CODE.matches(code)) throw refused(OAuthError.CallbackRefusal.CODE_MISSING)
    return code
}

// MARK: - the record in the store, and the wire

private fun encodeRecord(at: String, rt: String): String {
    val o = JsonObject()
    o.addProperty("v", 1)
    o.addProperty("at", at)
    o.addProperty("rt", rt)
    return o.toString()
}

private class StoredRecord(val at: String, val rt: String)

private fun decodeRecord(raw: String): StoredRecord? {
    val o = JwtVerifier.parseStrictObject(raw) ?: return null
    val v = o.get("v")
    if (v == null || !v.isJsonPrimitive || !v.asJsonPrimitive.isNumber || v.asDouble != 1.0) return null
    fun str(n: String) = o.get(n)?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }?.asString?.takeIf { it.isNotEmpty() }
    return StoredRecord(str("at") ?: return null, str("rt") ?: return null)
}

private sealed class Wire {
    class Ok(val status: Int, val body: JsonObject?) : Wire()
    class Err(val status: Int, val error: String?, val retryAfterSec: Long) : Wire()
    class Redirect(val status: Int) : Wire()
    object Network : Wire()
    object Timeout : Wire()
}

private const val MAX_BODY = 1 shl 20

/** The response body as UTF-8 text, or null when it is missing, over 1 MiB, or not UTF-8. */
private fun readLimited(res: okhttp3.Response): String? {
    val src = res.body?.source() ?: return null
    src.request((MAX_BODY + 1).toLong())
    return if (src.buffer.size > MAX_BODY) null else utf8Strict(src.buffer.readByteArray())
}

private class TokenAnswer(val accessToken: String, val refreshToken: String)

private fun readTokenAnswer(body: JsonObject?): TokenAnswer? {
    if (body == null) return null
    fun str(n: String) = body.get(n)?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }?.asString
    val at = str("access_token")?.takeIf { it.isNotEmpty() } ?: return null
    val rt = str("refresh_token")?.takeIf { it.isNotEmpty() } ?: return null
    if (str("token_type")?.equals("bearer", ignoreCase = true) != true) return null
    val exp = body.get("expires_in")
    if (exp == null || !exp.isJsonPrimitive || !exp.asJsonPrimitive.isNumber || !exp.asDouble.isFinite()) return null
    return TokenAnswer(at, rt)
}

private sealed class Verified {
    class Ok(val session: OAuthSession) : Verified()
    class Bad(val failure: String) : Verified()
}

// MARK: - the client

/**
 * End-user sign-in through the project's Gate host: OAuth 2.0 authorization code with PKCE (RFC 6749, 7636, 8252, 9207)
 * for a public client, an Android or JVM app. It sits beside the password and passkey calls of [GateClient] and does not
 * change them.
 *
 * The library opens no browser and adds no dependency for one: the app passes [browser], a suspend function that opens
 * the authorize URL (a Custom Tab, see the README) and returns the URL the browser came back to. The session is kept in
 * [store], one opaque string, where the platform keeps secrets ([KeystoreTokenStore] on Android). There is no default
 * store.
 *
 * What it checks:
 * - the callback is on the registered redirect, carries each parameter once, names the Gate origin as `iss`, and carries
 *   the `state` this sign-in made (compared in constant time); an `error` callback is checked the same way first;
 * - every access token is verified before it is handed out: its signature against the project's key set on the API host,
 *   `iss` against the region API issuer (never the Gate origin), `aud` against [projectId], `exp`, and `app_id` against
 *   [clientId];
 * - a refresh is single-flight: callers that need a token while one refresh runs share it, and share its error.
 *
 * Nothing here logs, and no error, `toString` or exception message carries a code, verifier, state, token or callback
 * query. Use one client per [store]: each refresh replaces the refresh token.
 *
 * Construction throws [K9OGateConfigException] (`context` of `{field, reason}`) for a bad option, before anything is sent.
 * Everything else throws [OAuthError].
 *
 * @param gateOrigin the project's Gate origin, `https://<label>.gate-<region>.<apex>`, from the Console's Gate integration page.
 * @param apiBaseUrl your organization's API host, `https://<org>.api-<region>.<apex>` (or the region-free `<org>.api.<apex>`).
 * @param projectSlug the project's slug: the key set is read from `GET <apiBaseUrl>/@<projectSlug>/auth/jwks`.
 * @param projectId the project's id (`aud` of its tokens).
 * @param clientId the app's client id (`app_...`).
 * @param redirectUri one of the app's registered redirect URIs, exactly (for example `com.example.app:/oauth/callback`).
 * @param browser the default browser for [authorize] and [signIn].
 * @param httpClient the OkHttp client for the token, revoke and key-set requests. It is used with redirects and cookies
 *   turned off. Its interceptors see the requests, so do not add one that logs bodies.
 * @param tokenIssuer the `iss` access tokens carry. Defaults to the region API issuer derived from [apiBaseUrl] and
 *   [gateOrigin]. Set it when your API host has another shape.
 * @param jwks the project's key set as JSON (`{"keys":[...]}`), for an install where the API host is not reachable; no key request is made.
 * @param refreshSkewSeconds refresh when the access token expires within this many seconds.
 * @param maxRetryAfterSeconds a 429 is waited out and retried only when it asks for at most this many seconds.
 * @param maxRateLimitRetries how many 429 answers one token request waits out.
 * @param browserTimeoutMs how long [authorize] waits for the browser, in milliseconds; null (the default) waits as long as the person needs. On expiry it throws [OAuthError.Cancelled] with reason `timeout`.
 * @param requestTimeoutMs each token, revoke or key-set request is abandoned after this many milliseconds.
 * @param random PKCE randomness; the default is `SecureRandom`. For tests.
 * @param allowLoopbackHttpForTests allows `http://` on a loopback host, for tests only.
 * @param now the clock, in milliseconds since the epoch.
 * @param sleep waits the given milliseconds. For tests.
 */
class OAuthClient(
    gateOrigin: String,
    apiBaseUrl: String,
    projectSlug: String,
    projectId: String,
    private val clientId: String,
    redirectUri: String,
    private val store: TokenStore,
    private val browser: OAuthBrowser? = null,
    private val browserTimeoutMs: Long? = null,
    httpClient: OkHttpClient = defaultHttpClient(),
    tokenIssuer: String? = null,
    jwks: String? = null,
    private val refreshSkewSeconds: Long = 60,
    private val maxRetryAfterSeconds: Long = 60,
    private val maxRateLimitRetries: Int = 1,
    requestTimeoutMs: Long = 30_000,
    private val random: PkceRandom? = null,
    allowLoopbackHttpForTests: Boolean = false,
    private val now: () -> Long = System::currentTimeMillis,
    private val sleep: suspend (Long) -> Unit = { delay(it) },
) {
    private val gateOrigin: String
    private val apiBaseUrl: String
    private val projectSlug: String
    private val projectId: String
    private val redirectUri: String
    private val tokenIssuer: String
    private val staticKeys: List<JsonObject>?
    private val http: OkHttpClient
    private val tokenUrl: String
    private val revokeUrl: String
    private val authorizeUrl: String

    init {
        this.gateOrigin = checkOrigin("gateOrigin", gateOrigin, allowLoopbackHttpForTests)
        this.apiBaseUrl = checkOrigin("apiBaseUrl", apiBaseUrl, allowLoopbackHttpForTests)
        if (!CLIENT_ID.matches(clientId)) throw configError("clientId", "not_client_id", "clientId must be an app_ id")
        if (!PROJECT_SLUG.matches(projectSlug)) throw configError("projectSlug", "not_slug", "projectSlug must be a project slug")
        if (projectId.isEmpty() || projectId.length > 128) throw configError("projectId", "required", "projectId is required")
        this.projectSlug = projectSlug
        this.projectId = projectId
        this.redirectUri = checkRedirectUri(redirectUri, allowLoopbackHttpForTests)
        this.tokenIssuer = if (tokenIssuer != null) {
            checkOrigin("tokenIssuer", tokenIssuer, allowLoopbackHttpForTests)
        } else {
            deriveTokenIssuer(this.apiBaseUrl, this.gateOrigin)
                ?: throw configError("tokenIssuer", "cannot_derive", "Set tokenIssuer: it cannot be derived from apiBaseUrl and gateOrigin")
        }
        staticKeys = jwks?.let { text ->
            val keys = JwtVerifier.parseStrictObject(text)?.get("keys")
            if (keys == null || !keys.isJsonArray || keys.asJsonArray.any { !it.isJsonObject }) throw configError("jwks", "not_key_set", "jwks must be a JSON key set")
            keys.asJsonArray.map { it.asJsonObject }
        }
        if (refreshSkewSeconds < 0 || maxRetryAfterSeconds < 0 || maxRateLimitRetries < 0 || requestTimeoutMs <= 0 || (browserTimeoutMs != null && browserTimeoutMs <= 0)) {
            throw configError("options", "out_of_range", "a limit is negative or zero")
        }
        http = httpClient.newBuilder()
            .followRedirects(false)
            .followSslRedirects(false)
            .cookieJar(CookieJar.NO_COOKIES)
            .callTimeout(requestTimeoutMs, TimeUnit.MILLISECONDS)
            .build()
        tokenUrl = "${this.gateOrigin}/gate/oauth/token"
        revokeUrl = "${this.gateOrigin}/gate/oauth/revoke"
        authorizeUrl = "${this.gateOrigin}/gate/oauth/authorize"
    }

    // The refresh runs in the client's own scope, so a caller that goes away does not cancel the request the others wait on.
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val lock = Any()

    // Bumped by signOut and by each exchange: a refresh that started before must not write over what came after.
    private val epoch = AtomicInteger(0)

    private class Outcome(val session: OAuthSession?, val error: Throwable?)

    // Guarded by `lock`.
    private var inflight: CompletableDeferred<Outcome>? = null

    @Volatile private var lastVerified: OAuthSession? = null

    // Key set cache, guarded by `keysLock`.
    private val keysLock = Mutex()
    private var keys: List<JsonObject>? = null
    @Volatile private var keysFetchedAt = 0L
    private var regionalOrigin: String? = null

    // MARK: wire

    private suspend fun postForm(url: String, form: List<Pair<String, String>>): Wire = withContext(Dispatchers.IO) {
        val body = FormBody.Builder().apply { for ((k, v) in form) add(k, v) }.build()
        val req = Request.Builder().url(url).post(body).header("Accept", "application/json").header("User-Agent", "k9o-gate-kotlin").build()
        exchange(req) { res, text ->
            val parsed = text?.let { JwtVerifier.parseStrictObject(it) }
            if (res.code in 200..299) {
                Wire.Ok(res.code, parsed)
            } else {
                val err = parsed?.get("error")?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }?.asString
                Wire.Err(res.code, err, retryAfterSeconds(res.header("retry-after"), res))
            }
        }
    }

    /** Sends [req] with no redirect followed; [onBody] gets the response and its body text (null when over the limit). */
    private fun exchange(req: Request, onBody: (okhttp3.Response, String?) -> Wire): Wire {
        val res = try {
            http.newCall(req).execute()
        } catch (e: InterruptedIOException) {
            return Wire.Timeout
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            return Wire.Network
        }
        return res.use {
            // No redirect is followed: a 3xx, or an answer that came from another URL than the one asked, is refused.
            if (it.code in 300..399 || it.priorResponse != null || it.request.url != req.url) return@use Wire.Redirect(it.code)
            val text = try {
                readLimited(it)
            } catch (e: InterruptedIOException) {
                return@use Wire.Timeout
            } catch (e: Exception) {
                return@use Wire.Network
            }
            onBody(it, text)
        }
    }

    /** The seconds a 429 asks for: delta-seconds or an HTTP date; 60 when absent or unreadable (what the Gate host sends). */
    private fun retryAfterSeconds(header: String?, res: okhttp3.Response): Long {
        val t = header?.trim() ?: return 60
        if (Regex("^\\d{1,9}$").matches(t)) return t.toLong()
        val at = res.headers.getDate("retry-after") ?: return 60
        return maxOf(0L, Math.ceil((at.time - now()) / 1000.0).toLong())
    }

    /** A token request, with a 429 waited out (up to the limits) and sent again unchanged: a 429 is answered before any grant is read. */
    private suspend fun tokenRequest(form: List<Pair<String, String>>, epochAtStart: Int): Wire {
        var attempt = 0
        while (true) {
            val r = postForm(tokenUrl, form)
            if (r !is Wire.Err || r.status != 429) return r
            val wait = r.retryAfterSec
            if (attempt >= maxRateLimitRetries || wait > maxRetryAfterSeconds) throw OAuthError.RateLimited(wait)
            sleep(wait * 1000)
            if (epoch.get() != epochAtStart) throw OAuthError.SignInAgain(OAuthError.SignInAgainReason.SIGNED_OUT)
            attempt++
        }
    }

    // MARK: keys and verification

    private suspend fun resolveRegionalOrigin(): String {
        regionalOrigin?.let { return it }
        val host = apiBaseUrl.toHttpUrlOrNull()?.host
        val parsed = host?.let { parseApiHost(it) }
        if (host == null || parsed == null || parsed.orgSlug == null || parsed.region != null) {
            regionalOrigin = apiBaseUrl
            return apiBaseUrl
        }
        // One credential-free HEAD learns the regional address; a hostile Location is ignored (see regionalOriginFrom).
        val learned = try {
            defaultProbe(http)("$apiBaseUrl/")?.let { regionalOriginFrom(host, it, apiBaseUrl) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            return apiBaseUrl // a network failure is not kept
        }
        val chosen = learned ?: apiBaseUrl
        regionalOrigin = chosen
        return chosen
    }

    private suspend fun fetchKeys(): List<JsonObject> {
        val origin = resolveRegionalOrigin()
        val req = Request.Builder().url("$origin/@$projectSlug/auth/jwks").get().header("Accept", "application/json").header("User-Agent", "k9o-gate-kotlin").build()
        val r = withContext(Dispatchers.IO) {
            exchange(req) { res, text ->
                val parsed = text?.let { JwtVerifier.parseStrictObject(it) }
                Wire.Ok(res.code, parsed)
            }
        }
        when (r) {
            is Wire.Redirect -> throw OAuthError.Protocol(OAuthError.ProtocolReason.REDIRECT_REFUSED, r.status, "jwks")
            is Wire.Timeout -> throw OAuthError.Protocol(OAuthError.ProtocolReason.TIMEOUT, null, "jwks")
            is Wire.Network, is Wire.Err -> throw OAuthError.Protocol(OAuthError.ProtocolReason.NETWORK, null, "jwks")
            is Wire.Ok -> {
                if (r.status != 200) throw OAuthError.Protocol(OAuthError.ProtocolReason.UNEXPECTED_STATUS, r.status, "jwks")
                // The route answers `{ data: { keys }, meta }`; a bare `{ keys }` is accepted too.
                val inner = r.body?.get("data")?.takeIf { it.isJsonObject }?.asJsonObject
                val set: JsonArray? = (inner?.get("keys") ?: r.body?.get("keys"))?.takeIf { it.isJsonArray }?.asJsonArray
                if (set == null || set.any { !it.isJsonObject }) {
                    throw OAuthError.Protocol(OAuthError.ProtocolReason.MALFORMED_RESPONSE, r.status, "jwks")
                }
                return set.map { it.asJsonObject }
            }
        }
    }

    private suspend fun loadKeys(force: Boolean): List<JsonObject> {
        staticKeys?.let { return it }
        return keysLock.withLock {
            val have = keys
            if (have != null && !force) return@withLock have
            keysFetchedAt = now()
            val fetched = fetchKeys() // a failure is not kept: the next call asks again
            keys = fetched
            fetched
        }
    }

    private fun strings(v: JsonElement?): List<String>? = when {
        v == null -> emptyList()
        v.isJsonArray && v.asJsonArray.all { it.isJsonPrimitive && it.asJsonPrimitive.isString } -> v.asJsonArray.map { it.asString }
        else -> null
    }

    private fun verifyOnce(token: String, keySet: List<JsonObject>): Verified {
        val r = JwtVerifier.verify(token, keySet, tokenIssuer, projectId, now())
        if (r is JwtResult.Invalid) return Verified.Bad(r.reason.name)
        val c = (r as JwtResult.Valid).claims
        val groups = strings(c.get("groups"))
        val roles = strings(c.get("roles"))
        val amr = strings(c.get("amr"))
        fun num(n: String): Long? = c.get(n)?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isNumber }?.asDouble?.takeIf { it.isFinite() }?.let { Math.floor(it).toLong() }
        fun str(n: String): String? = c.get(n)?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }?.asString
        val authTimeRaw = c.get("auth_time")
        val authTime = num("auth_time")
        val exp = num("exp")
        val sub = str("sub")
        val sid = str("sid")
        if (sub == null || sid == null || exp == null || groups == null || roles == null || amr == null || (authTimeRaw != null && authTime == null)) {
            return Verified.Bad("CLAIMS_SHAPE")
        }
        if (str("app_id") != clientId) return Verified.Bad("APP_MISMATCH")
        return Verified.Ok(OAuthSession(token, exp, sub, sid, clientId, groups, roles, authTime, amr))
    }

    private val rotationFailures = setOf("INVALID_SIGNATURE", "MALFORMED", "NO_MATCHING_KEY", "KEY_ALGORITHM_MISMATCH")

    /**
     * Verify an access token. A failure that a key rotation could explain is tried once more with a fresh key set: always
     * for a token just issued ([fresh]), and otherwise at most once a minute.
     */
    private suspend fun verify(token: String, fresh: Boolean = false): Verified {
        lastVerified?.let { if (it.accessToken == token && it.expiresAt * 1000 > now()) return Verified.Ok(it) }
        var r = verifyOnce(token, loadKeys(false))
        if (r is Verified.Bad && r.failure in rotationFailures && staticKeys == null && (fresh || now() - keysFetchedAt > 60_000)) {
            r = verifyOnce(token, loadKeys(true))
        }
        if (r is Verified.Ok) lastVerified = r.session
        return r
    }

    // MARK: store

    private suspend fun storeGet(): StoredRecord? {
        val raw = try {
            withContext(Dispatchers.IO) { store.load() }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            throw OAuthError.StoreFailed("load")
        } ?: return null
        val rec = decodeRecord(raw)
        if (rec == null) storeDelete()
        return rec
    }

    private suspend fun storeSet(at: String, rt: String) {
        try {
            withContext(Dispatchers.IO) { store.save(encodeRecord(at, rt)) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            throw OAuthError.StoreFailed("save")
        }
    }

    private suspend fun storeDelete() {
        lastVerified = null
        try {
            withContext(Dispatchers.IO) { store.delete() }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            throw OAuthError.StoreFailed("delete")
        }
    }

    private suspend fun revokeQuietly(refreshToken: String): Boolean = try {
        val r = postForm(revokeUrl, listOf("token" to refreshToken, "client_id" to clientId))
        r is Wire.Ok && r.status == 200
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        false
    }

    /** Persist a fresh token answer, then verify it. A token that fails verification ends the session here. */
    private suspend fun acceptAnswer(answer: TokenAnswer): OAuthSession {
        // Persisted before anything else: the previous refresh token is already spent at the Gate host.
        storeSet(answer.accessToken, answer.refreshToken)
        val v = verify(answer.accessToken, true)
        if (v is Verified.Ok) return v.session
        try { storeDelete() } catch (e: OAuthError) { /* the rejection below is what the caller needs */ }
        revokeQuietly(answer.refreshToken)
        throw OAuthError.SignInAgain(OAuthError.SignInAgainReason.TOKEN_REJECTED, (v as Verified.Bad).failure)
    }

    private fun protocolFromError(status: Int, error: String?): OAuthError.Protocol = when {
        error == "invalid_request" -> OAuthError.Protocol(OAuthError.ProtocolReason.INVALID_REQUEST, status)
        error == "invalid_client" -> OAuthError.Protocol(OAuthError.ProtocolReason.INVALID_CLIENT, status)
        error == "unsupported_grant_type" -> OAuthError.Protocol(OAuthError.ProtocolReason.UNSUPPORTED_GRANT_TYPE, status)
        status >= 500 -> OAuthError.Protocol(OAuthError.ProtocolReason.SERVER_ERROR, status)
        else -> OAuthError.Protocol(OAuthError.ProtocolReason.UNEXPECTED_STATUS, status)
    }

    // MARK: authorize and exchange

    /**
     * Opens the authorize page and checks the callback. Returns a grant for [exchangeCode]; holds no token yet.
     *
     * @param browser opens the authorize URL; defaults to the client's.
     * @param maxAge require a sign-in no older than this many seconds (0 forces a new sign-in), 0 to 999999999.
     * @throws OAuthError.Cancelled when the browser returned null or failed, or `browserTimeoutMs` passed (reason `timeout`)
     * @throws OAuthError.CallbackRefused when the callback is not exactly what this sign-in expects; nothing is sent
     * @throws OAuthError.Authorization when the Gate host answered with an RFC 6749 error
     */
    suspend fun authorize(browser: OAuthBrowser? = null, maxAge: Int? = null): AuthorizationGrant {
        val opener = browser ?: this.browser ?: throw configError("browser", "required", "authorize needs a browser")
        if (maxAge != null && (maxAge < 0 || maxAge > 999_999_999)) throw configError("maxAge", "out_of_range", "maxAge is a whole number of seconds from 0 to 999999999")
        val verifier = createCodeVerifier(random)
        val state = createState(random)
        val challenge = codeChallengeS256(verifier)
        val url = authorizeUrl.toHttpUrlOrNull()!!.newBuilder()
            .addQueryParameter("response_type", "code")
            .addQueryParameter("client_id", clientId)
            .addQueryParameter("redirect_uri", redirectUri)
            .addQueryParameter("code_challenge", challenge)
            .addQueryParameter("code_challenge_method", "S256")
            .addQueryParameter("state", state)
            .apply { if (maxAge != null) addQueryParameter("max_age", maxAge.toString()) }
            .build()
            .toString()
        val callback = try {
            if (browserTimeoutMs == null) opener(url, redirectUri) else withTimeout(browserTimeoutMs) { opener(url, redirectUri) }
        } catch (e: TimeoutCancellationException) {
            throw OAuthError.Cancelled(timedOut = true)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            throw OAuthError.Cancelled()
        } ?: throw OAuthError.Cancelled()
        val code = parseAuthorizationCallback(callback, redirectUri, gateOrigin, state)
        return AuthorizationGrant(code, verifier)
    }

    /**
     * Exchanges a grant for tokens, saves them, and returns the verified session. A grant is spent by the first call, whatever
     * the outcome.
     *
     * @throws OAuthError.SignInAgain `INVALID_GRANT` when the Gate host refuses the code, or `TOKEN_REJECTED` when the token fails verification
     */
    suspend fun exchangeCode(grant: AuthorizationGrant): OAuthSession {
        val pending = grant.take() ?: throw configError("grant", "spent_or_unknown", "This grant was already exchanged")
        val startEpoch = epoch.incrementAndGet()
        // The key set is read first, so a key-set failure happens before the code is spent.
        loadKeys(false)
        val form = listOf(
            "grant_type" to "authorization_code", "client_id" to clientId, "code" to pending.code,
            "code_verifier" to pending.verifier, "redirect_uri" to redirectUri,
        )
        return when (val r = tokenRequest(form, startEpoch)) {
            is Wire.Ok -> acceptAnswer(readTokenAnswer(r.body) ?: throw OAuthError.Protocol(OAuthError.ProtocolReason.MALFORMED_RESPONSE, r.status))
            is Wire.Err -> if (r.error == "invalid_grant") throw OAuthError.SignInAgain(OAuthError.SignInAgainReason.INVALID_GRANT) else throw protocolFromError(r.status, r.error)
            is Wire.Redirect -> throw OAuthError.Protocol(OAuthError.ProtocolReason.REDIRECT_REFUSED, r.status)
            is Wire.Network -> throw OAuthError.Protocol(OAuthError.ProtocolReason.NETWORK, null)
            is Wire.Timeout -> throw OAuthError.Protocol(OAuthError.ProtocolReason.TIMEOUT, null)
        }
    }

    /** [authorize], then [exchangeCode]. A session already in the store is replaced and revoked. */
    suspend fun signIn(browser: OAuthBrowser? = null, maxAge: Int? = null): OAuthSession {
        val previous = storeGet()
        val session = exchangeCode(authorize(browser, maxAge))
        if (previous != null) revokeQuietly(previous.rt)
        return session
    }

    // MARK: refresh

    private suspend fun doRefresh(force: Boolean): OAuthSession {
        val startEpoch = epoch.get()
        val rec = storeGet() ?: throw OAuthError.SignInAgain(OAuthError.SignInAgainReason.NOT_SIGNED_IN)
        if (!force) {
            // Another caller may have refreshed between this caller's read and now.
            val v = verify(rec.at)
            if (v is Verified.Ok && v.session.expiresAt - now() / 1000.0 > refreshSkewSeconds) return v.session
        }
        // Read before the request, so that verifying the answer needs no network once the refresh token has rotated.
        loadKeys(false)
        val form = listOf("grant_type" to "refresh_token", "client_id" to clientId, "refresh_token" to rec.rt)
        when (val r = tokenRequest(form, startEpoch)) {
            is Wire.Ok -> {
                // A 200 the client cannot read may still have rotated the token.
                val answer = readTokenAnswer(r.body) ?: throw OAuthError.RefreshUncertain(OAuthError.UncertainReason.UNEXPECTED_RESPONSE, r.status)
                if (epoch.get() != startEpoch) {
                    revokeQuietly(answer.refreshToken)
                    throw OAuthError.SignInAgain(OAuthError.SignInAgainReason.SIGNED_OUT)
                }
                return acceptAnswer(answer)
            }
            is Wire.Err -> {
                if (r.error == "invalid_grant") {
                    // Terminal: expired, revoked, ended, or a replay (which the Gate host answers by ending the session).
                    if (epoch.get() == startEpoch) storeDelete()
                    throw OAuthError.SignInAgain(OAuthError.SignInAgainReason.INVALID_GRANT)
                }
                // 5xx: the Gate host may have rotated the token before failing; sending the old one again could be a replay.
                if (r.status >= 500) throw OAuthError.RefreshUncertain(OAuthError.UncertainReason.SERVER_ERROR, r.status)
                throw protocolFromError(r.status, r.error)
            }
            is Wire.Redirect -> throw OAuthError.Protocol(OAuthError.ProtocolReason.REDIRECT_REFUSED, r.status)
            // The request may have reached the Gate host; whether it rotated the token is unknown.
            is Wire.Network -> throw OAuthError.RefreshUncertain(OAuthError.UncertainReason.NETWORK, null)
            is Wire.Timeout -> throw OAuthError.RefreshUncertain(OAuthError.UncertainReason.TIMEOUT, null)
        }
    }

    private suspend fun refreshShared(force: Boolean): OAuthSession {
        val mine = CompletableDeferred<Outcome>()
        val flight = synchronized(lock) {
            val running = inflight
            if (running != null) {
                running
            } else {
                inflight = mine
                null
            }
        }
        if (flight == null) {
            scope.launch {
                val out = try {
                    Outcome(doRefresh(force), null)
                } catch (e: Throwable) {
                    Outcome(null, e)
                }
                synchronized(lock) { if (inflight === mine) inflight = null }
                mine.complete(out)
            }
        }
        // Every waiter gets the same outcome object, so the same session or the same error instance.
        val out = (flight ?: mine).await()
        val error = out.error
        if (error != null) throw error
        return out.session!!
    }

    /** The stored session, refreshed first when its access token is within the skew of expiry; null when signed out. */
    suspend fun getSession(): OAuthSession? {
        val rec = storeGet() ?: return null
        val v = verify(rec.at)
        if (v is Verified.Ok && v.session.expiresAt - now() / 1000.0 > refreshSkewSeconds) return v.session
        if (v is Verified.Bad && v.failure != JwtFailure.EXPIRED.name) {
            // A stored token that fails a check other than expiry was not issued for this client's configuration.
            try { storeDelete() } catch (e: OAuthError) { /* the rejection below is what the caller needs */ }
            revokeQuietly(rec.rt)
            throw OAuthError.SignInAgain(OAuthError.SignInAgainReason.TOKEN_REJECTED, v.failure)
        }
        return refreshShared(false)
    }

    /** A valid access token. Throws [OAuthError.SignInAgain] with reason `NOT_SIGNED_IN` when signed out. */
    suspend fun getAccessToken(): String =
        (getSession() ?: throw OAuthError.SignInAgain(OAuthError.SignInAgainReason.NOT_SIGNED_IN)).accessToken

    /** Refreshes now. Concurrent calls share one request and its result or error. */
    suspend fun refresh(): OAuthSession = refreshShared(true)

    /**
     * Revokes the session at the Gate host (best effort) and clears the store (always, before the network is touched).
     * Returns whether the Gate host confirmed the revocation. A refresh in flight revokes its new token instead of storing it.
     * Access tokens already issued stay valid until they expire.
     */
    suspend fun signOut(): Boolean {
        epoch.incrementAndGet()
        val rec = try {
            storeGet()
        } finally {
            // The local clear always happens.
            storeDelete()
        }
        return rec != null && revokeQuietly(rec.rt)
    }
}

// MARK: - discovery

/**
 * Read `<gateOrigin>/.well-known/oauth-authorization-server` and check it: `issuer` equals the Gate origin, every endpoint
 * is on that origin (https, or loopback http with the test flag), `code` and S256 are supported, and the `iss` callback
 * parameter is promised. No redirect is followed. Throws [OAuthError.Protocol] with `context` of `{field, reason}`. The
 * client itself does not need this: it uses the Gate host's fixed paths. It is for an app that wants to check a deployment.
 */
suspend fun fetchAuthorizationServerMetadata(
    gateOrigin: String,
    httpClient: OkHttpClient = defaultHttpClient(),
    allowLoopbackHttpForTests: Boolean = false,
): AuthorizationServerMetadata {
    val origin = checkOrigin("gateOrigin", gateOrigin, allowLoopbackHttpForTests)
    val http = httpClient.newBuilder().followRedirects(false).followSslRedirects(false).cookieJar(CookieJar.NO_COOKIES).build()
    val req = Request.Builder().url("$origin/.well-known/oauth-authorization-server").get().header("Accept", "application/json").build()
    val (status, text) = withContext(Dispatchers.IO) {
        val res = try {
            http.newCall(req).execute()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            throw OAuthError.Protocol(OAuthError.ProtocolReason.NETWORK, null, "metadata")
        }
        res.use {
            if (it.code in 300..399 || it.priorResponse != null || it.request.url != req.url) {
                throw OAuthError.Protocol(OAuthError.ProtocolReason.REDIRECT_REFUSED, it.code, "metadata")
            }
            it.code to readLimited(it)
        }
    }
    if (status != 200) throw OAuthError.Protocol(OAuthError.ProtocolReason.UNEXPECTED_STATUS, status, "metadata")
    val body = text?.let { JwtVerifier.parseStrictObject(it) } ?: throw OAuthError.Protocol(OAuthError.ProtocolReason.MALFORMED_RESPONSE, status, "metadata")
    return checkAuthorizationServerMetadata(body, origin, allowLoopbackHttpForTests)
}

/** The shape checks of [fetchAuthorizationServerMetadata], on a body already read. */
internal fun checkAuthorizationServerMetadata(body: JsonObject, gateOrigin: String, allowLoopbackHttp: Boolean = false): AuthorizationServerMetadata {
    fun bad(field: String): Nothing = throw OAuthError.Protocol(OAuthError.ProtocolReason.MALFORMED_RESPONSE, 200, field)
    fun str(field: String) = body.get(field)?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }?.asString
    if (str("issuer") != gateOrigin) bad("issuer")
    fun endpoint(field: String, path: String): String {
        val v = str(field) ?: bad(field)
        val u = v.toHttpUrlOrNull() ?: bad(field)
        val schemeOk = u.scheme == "https" || (allowLoopbackHttp && u.scheme == "http" && InsecureHttp.isLoopbackHost(u.host))
        if (!schemeOk || originOf(u) != gateOrigin || u.username.isNotEmpty() || u.password.isNotEmpty() || u.query != null || u.fragment != null || u.encodedPath != path || v.contains('?') || v.contains('#')) bad(field)
        return v
    }
    fun list(field: String, must: String): List<String> {
        val v = body.get(field)
        if (v == null || !v.isJsonArray || !v.asJsonArray.all { it.isJsonPrimitive && it.asJsonPrimitive.isString }) bad(field)
        val out = v.asJsonArray.map { it.asString }
        if (must !in out) bad(field)
        return out
    }
    val grants = list("grant_types_supported", "refresh_token")
    if ("authorization_code" !in grants) bad("grant_types_supported")
    val issParam = body.get("authorization_response_iss_parameter_supported")
    if (issParam == null || !issParam.isJsonPrimitive || !issParam.asJsonPrimitive.isBoolean || !issParam.asBoolean) bad("authorization_response_iss_parameter_supported")
    return AuthorizationServerMetadata(
        issuer = gateOrigin,
        authorizationEndpoint = endpoint("authorization_endpoint", "/gate/oauth/authorize"),
        tokenEndpoint = endpoint("token_endpoint", "/gate/oauth/token"),
        revocationEndpoint = endpoint("revocation_endpoint", "/gate/oauth/revoke"),
        responseTypesSupported = list("response_types_supported", "code"),
        grantTypesSupported = grants,
        codeChallengeMethodsSupported = list("code_challenge_methods_supported", "S256"),
        authorizationResponseIssParameterSupported = true,
    )
}
