package dev.k9o.gate

import com.google.gson.annotations.SerializedName
import com.google.gson.Gson
import com.google.gson.reflect.TypeToken
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import java.net.URI

private val JSON = "application/json; charset=utf-8".toMediaType()
private val gson = Gson()

/** The client this module builds when the caller passes none: it follows no redirect by itself. */
internal fun defaultHttpClient(): OkHttpClient = OkHttpClient.Builder().followRedirects(false).followSslRedirects(false).build()

/**
 * Internal OkHttp transport layer for K9OGate.
 *
 * Requests go to `<origin>/@<projectSlug>/gate/<suffix>` (`auth` replaces `gate` for [postAuthorized]). A region-free org address
 * (`<org>.api.<rest>` or `<org>.api-staging.<rest>`) refuses requests that carry a body or credentials,
 * so one credential-free probe learns the regional address, which is then used for every request.
 * Any other address (regional, localhost, IP, internal) is used as given.
 * All requests are dispatched on `Dispatchers.IO`.
 */
internal class GateAuthClient(
    private val orgBaseUrl: String,
    internal val projectSlug: String,
    private val httpClient: OkHttpClient = defaultHttpClient(),
    private val probe: (suspend (url: String) -> String?)? = defaultProbe(httpClient),
    /** True for `errors = "redacted"`: failures carry no gateway text, see [GateError]. */
    internal val redacted: Boolean = false,
    /** The resolved plain-http opt-in (see [InsecureHttp]); redirects follow its policy, never OkHttp's own. */
    private val allowInsecureHttp: Boolean = false,
) {
    private val originLock = Mutex()
    @Volatile private var origin: String? = null

    /**
     * The origin requests go to. Decided once per client: a definite answer is kept for the client's life,
     * a network failure is not kept (the next call asks again) and falls back to the configured address.
     */
    private suspend fun resolveOrigin(): String {
        origin?.let { return it }
        return originLock.withLock {
            origin?.let { return@withLock it }
            val host = try { URI(orgBaseUrl).host } catch (e: Exception) { null }
            val parsed = host?.let { parseApiHost(it) }
            if (host == null || parsed == null || parsed.orgSlug == null || parsed.region != null || probe == null) {
                origin = orgBaseUrl
                return@withLock orgBaseUrl
            }
            val learned = try {
                probe.invoke("$orgBaseUrl/")?.let { regionalOriginFrom(host, it, orgBaseUrl) }
            } catch (e: Exception) {
                if (e is kotlin.coroutines.cancellation.CancellationException) throw e
                return@withLock origin ?: orgBaseUrl
            }
            // A 421 may have named the address while the lookup ran: that answer is newer.
            origin ?: (learned ?: orgBaseUrl).also { origin = it }
        }
    }

    private suspend fun url(suffix: String, origin: String? = null, area: String = "gate") =
        address(origin ?: resolveOrigin(), "/@$projectSlug/$area/$suffix")

    private fun address(origin: String, path: String): String {
        checkRequestPath(path)
        return origin + path
    }

    /**
     * Ask the project which region holds [email] and return the origin the credential goes to: the located origin if it
     * passes the rule in `Locate.kt`, else the base. A 404 means the base. Any other non-2xx answer (429, 503, anything else) is raised like any other
     * gateway error and nothing is retried; a 2xx with a malformed body means the base.
     */
    suspend fun locate(email: String): String {
        val base = resolveOrigin()
        val answer: LocateAnswer? = try {
            post<LocateBody, LocateAnswer>("locate", LocateBody(email))
        } catch (e: GateError.Decoding) {
            null
        } catch (e: GateError.Unknown) {
            // A door that is switched off answers 404: no located origin, so the base is used. Every other failure raises.
            if (e.statusCode == 404) return base
            throw e
        }
        return chooseLocatedOrigin(base, answer?.region, answer?.origin)
    }

    /** The origin recorded for a session's refresh token, else the base. A hint only: a stale one gets a 401. */
    suspend fun originFor(hint: String?): String = hint ?: resolveOrigin()

    suspend inline fun <reified B, reified R : Any> post(
        path: String,
        body: B,
        origin: String? = null,
    ): R = withContext(Dispatchers.IO) {
        val requestBody = gson.toJson(body).toRequestBody(JSON)
        val request = Request.Builder()
            .url(url(path, origin))
            .post(requestBody)
            .header("Accept", "application/json")
            .header("User-Agent", "k9o-gate-kotlin")
            .build()
        execute(request, ownOrigin = origin != null)
    }

    /**
     * POST to `<origin>/@<projectSlug>/gate/<path>`. A null [body] sends an empty body; a null [bearerToken] sends no
     * `Authorization` header.
     */
    suspend inline fun <reified B, reified R : Any> postBearer(
        path: String,
        body: B?,
        bearerToken: String?,
        origin: String? = null,
    ): R = withContext(Dispatchers.IO) {
        val requestBody = if (body == null) ByteArray(0).toRequestBody(null) else gson.toJson(body).toRequestBody(JSON)
        val builder = Request.Builder()
            .url(url(path, origin))
            .post(requestBody)
            .header("Accept", "application/json")
            .header("User-Agent", "k9o-gate-kotlin")
        if (bearerToken != null) builder.header("Authorization", "Bearer $bearerToken")
        execute(builder.build(), ownOrigin = origin != null)
    }

    /** POST with no body and an `Authorization: Bearer` header, to `<origin>/@<projectSlug>/auth/<path>`. */
    suspend inline fun <reified R : Any> postAuthorized(
        path: String,
        bearerToken: String,
        origin: String? = null,
    ): R = withContext(Dispatchers.IO) {
        val request = Request.Builder()
            .url(url(path, origin, "auth"))
            .post(ByteArray(0).toRequestBody(null))
            .header("Authorization", "Bearer $bearerToken")
            .header("Accept", "application/json")
            .header("User-Agent", "k9o-gate-kotlin")
            .build()
        execute(request, ownOrigin = origin != null)
    }

    /** PATCH `<origin>/@<projectSlug>/gate/<path>` with a JSON body and an `Authorization: Bearer` header. */
    suspend inline fun <reified B, reified R : Any> patchBearer(
        path: String,
        body: B,
        bearerToken: String,
    ): R = withContext(Dispatchers.IO) {
        val request = Request.Builder()
            .url(url(path))
            .header("Authorization", "Bearer $bearerToken")
            .header("Accept", "application/json")
            .header("User-Agent", "k9o-gate-kotlin")
            .patch(gson.toJson(body).toRequestBody(JSON))
            .build()
        execute(request)
    }

    /**
     * DELETE `<origin>/@<projectSlug>/gate/<path>` with an `Authorization: Bearer` header. A null [body] sends no body.
     */
    suspend inline fun <reified B, reified R : Any> deleteBearer(
        path: String,
        body: B?,
        bearerToken: String,
    ): R = withContext(Dispatchers.IO) {
        val builder = Request.Builder()
            .url(url(path))
            .header("Authorization", "Bearer $bearerToken")
            .header("Accept", "application/json")
            .header("User-Agent", "k9o-gate-kotlin")
        if (body == null) builder.delete() else builder.delete(gson.toJson(body).toRequestBody(JSON))
        execute(builder.build())
    }

    /**
     * One call to a push-device route: `<origin>/@<projectSegment>/messaging/<tail>`, with the end user's bearer token.
     * [projectSegment] and [tail] are already encoded and checked by the caller. The route answers only at the project's
     * home region, so its one `308` is followed under [InsecureHttp.executeHomeRegion]; every other gate call refuses a
     * redirect to another origin. [body] is sent as JSON, and a null [body] sends none. The answer is decoded as `Envelope<[type]>`.
     */
    suspend fun <R : Any> deviceCall(
        method: String,
        projectSegment: String,
        tail: String,
        body: Any?,
        bearerToken: String,
        type: java.lang.reflect.Type,
    ): R = withContext(Dispatchers.IO) {
        val builder = Request.Builder()
            .url(address(resolveOrigin(), "/@$projectSegment/messaging/$tail"))
            .header("Authorization", "Bearer $bearerToken")
            .header("Accept", "application/json")
            .header("User-Agent", "k9o-gate-kotlin")
        val json = body?.let { gson.toJson(it).toRequestBody(JSON) }
        when (method) {
            "POST" -> builder.post(json ?: ByteArray(0).toRequestBody(null))
            "PUT" -> builder.put(json ?: ByteArray(0).toRequestBody(null))
            "DELETE" -> builder.delete()
            else -> builder.get()
        }
        val response = try {
            followRegion(builder.build()) { InsecureHttp.executeHomeRegion(httpClient, it) }
        } catch (e: RedirectRefusedException) {
            throw redirectRefused(e, redacted)
        } catch (e: IOException) {
            throw networkError(e, redacted)
        }
        val bodyString = try {
            response.body?.string()
        } catch (e: IOException) {
            throw networkError(e, redacted)
        }
        if (!response.isSuccessful) {
            throw gateErrorFromResponse(response.code, bodyString, response.header(REQUEST_ID_HEADER), redacted)
        }
        try {
            val envelopeType = TypeToken.getParameterized(Envelope::class.java, type).type
            val envelope = gson.fromJson<Envelope<R>>(bodyString, envelopeType)
            val data: R? = envelope.data
            data ?: throw IllegalStateException("the answer has no data")
        } catch (e: Exception) {
            throw decodingError(e, redacted)
        }
    }

    suspend inline fun <reified R : Any> get(
        path: String,
        bearerToken: String,
    ): R = withContext(Dispatchers.IO) {
        val request = Request.Builder()
            .url(url(path))
            .get()
            .header("Authorization", "Bearer $bearerToken")
            .header("Accept", "application/json")
            .header("User-Agent", "k9o-gate-kotlin")
            .build()
        execute(request)
    }

    /**
     * Send [request] with [sendTo] and answer the gateway's `421 K9O_WRONG_REGION`: remember the address it names for
     * this client (unless the call went to [ownOrigin], an origin of its own) and, when safe, send the call there once.
     */
    internal fun followRegion(request: Request, ownOrigin: Boolean = false, sendTo: (Request) -> okhttp3.Response): okhttp3.Response {
        val response = sendTo(request)
        if (response.code != 421) return response
        val region = wrongRegionOrigin(request.url.toString(), request.url.encodedPath, response.code, response.peekBody(65_536).string())
            ?: return response
        if (!ownOrigin) origin = region
        // A followed redirect may already have ended at that address.
        val there = region == "https://${response.request.url.host}"
        if (there || !maySendAgain(request.method, request.headers.names())) return response
        response.close()
        val query = request.url.encodedQuery?.let { "?$it" } ?: ""
        return sendTo(request.newBuilder().url(region + request.url.encodedPath + query).build())
    }

    /** One gateway call under the redirect policy. A plain function, so the inline callers hold no lambda of their own. */
    internal fun dispatch(request: Request, ownOrigin: Boolean): okhttp3.Response = followRegion(request, ownOrigin) {
        InsecureHttp.execute(httpClient, it, allowInsecureHttp, presignedRead = InsecureHttp.isPresignedReadPath(it.url.encodedPath))
    }

    @Suppress("UNCHECKED_CAST")
    private inline fun <reified R : Any> execute(request: Request, ownOrigin: Boolean = false): R {
        val response = try {
            dispatch(request, ownOrigin)
        } catch (e: RedirectRefusedException) {
            throw redirectRefused(e, redacted)
        } catch (e: IOException) {
            throw networkError(e, redacted)
        }
        val bodyString = response.body?.string()
        if (!response.isSuccessful) {
            throw gateErrorFromResponse(response.code, bodyString, response.header(REQUEST_ID_HEADER), redacted)
        }
        return try {
            val envelopeType = object : TypeToken<Envelope<R>>() {}.type
            val envelope = gson.fromJson<Envelope<R>>(bodyString, envelopeType)
            envelope.data
        } catch (e: Exception) {
            throw decodingError(e, redacted)
        }
    }
}

// MARK: - Request body shapes (internal)

internal data class SignInBody(val email: String, val password: String)
/** The refresh body is closed to `{ refresh_token }`; the gateway refuses any other field. */
internal data class RefreshTokenBody(@SerializedName("refresh_token") val refreshToken: String)
internal data class SignOutBody(@SerializedName("refresh_token") val refreshToken: String)
internal data class SignOutResponse(val revoked: Boolean)
internal data class RevokeAllResponse(@SerializedName("revoked_count") val revokedCount: Int)

/**
 * The org base URL the client uses. A given [orgBaseUrl] is used as given (trailing slashes removed), except a platform
 * host (`api.<domain>` or `api-staging.<domain>`, no org label, no region) with [orgSlug]: that becomes
 * `<scheme>://<orgSlug>.<host>`, keeping the port. Any other host (an org host, a regional host, a custom domain,
 * localhost, an IP) is used as given and [orgSlug] is ignored. With only [orgSlug] the result is
 * `https://<orgSlug>.api.k9o.dev`. With neither, [K9OGateConfigException] (`K9O_INVALID_BASE_URL`).
 */
internal fun resolveOrgBaseUrl(orgBaseUrl: String?, orgSlug: String?): String {
    val given = orgBaseUrl?.trimEnd('/')?.takeIf { it.isNotBlank() }
    if (given == null) {
        if (orgSlug.isNullOrEmpty()) {
            throw K9OGateConfigException(
                code = "K9O_INVALID_BASE_URL",
                message = "orgBaseUrl or orgSlug is required",
                context = mapOf("field" to "baseUrl"),
            )
        }
        requireOrgSlug(orgSlug)
        return "https://$orgSlug.api.k9o.dev"
    }
    if (orgSlug.isNullOrEmpty()) return given
    val uri = try { URI(given) } catch (e: Exception) { return given }
    val host = uri.host ?: return given
    val parsed = parseApiHost(host)
    if (parsed == null || parsed.orgSlug != null || parsed.region != null) return given
    requireOrgSlug(orgSlug)
    val port = if (uri.port == -1) "" else ":${uri.port}"
    return "${uri.scheme}://$orgSlug.$host$port"
}

private fun requireOrgSlug(slug: String) {
    if (!SLUG.matches(slug) || slug.endsWith("-")) {
        throw K9OGateConfigException(
            code = "K9O_INVALID_FIELD_VALUE",
            message = "orgSlug \"$slug\" does not match required format ^[a-z][a-z0-9-]{1,62}\$ (must not end with '-')",
            context = mapOf("field" to "orgSlug", "slug" to slug),
        )
    }
}

/** Gateway host structure: org slug (null for a platform host), `api`/`api-staging` family, 4-char region or null. */
internal class ApiHost(val orgSlug: String?, val family: String, val region: String?, val apex: String)

private val API_LABEL = Regex("^(api|api-staging)(?:-([a-z]{2}\\d{2}))?$")
private val SLUG = Regex("^[a-z][a-z0-9-]{1,62}$")

/** Read org slug and region from a gateway host without knowing its apex; null for any other shape. */
internal fun parseApiHost(host: String): ApiHost? {
    val labels = host.lowercase().split(".")
    if (labels.any { it.isEmpty() }) return null
    fun mk(label: String, org: String?, rest: List<String>): ApiHost? {
        val m = API_LABEL.matchEntire(label) ?: return null
        if (rest.isEmpty()) return null
        return ApiHost(org, m.groupValues[1], m.groupValues[2].ifEmpty { null }, rest.joinToString("."))
    }
    if (labels.size >= 3 && SLUG.matches(labels[0]) && !labels[0].endsWith("-") && API_LABEL.matches(labels[1])) {
        return mk(labels[1], labels[0], labels.drop(2))
    }
    if (labels.size >= 2 && API_LABEL.matches(labels[0])) return mk(labels[0], null, labels.drop(1))
    return null
}

/**
 * The regional origin [location] may name for the region-free [host]: https, no userinfo or port, and exactly the same
 * org, family and remainder with a region code added. Anything else is null, so a hostile redirect never gets a credential.
 */
internal fun regionalOriginFrom(host: String, location: String, base: String): String? {
    val from = parseApiHost(host) ?: return null
    if (from.orgSlug == null || from.region != null) return null
    val u = try { URI(base).resolve(location) } catch (e: Exception) { return null }
    if (u.scheme != "https" || u.userInfo != null || u.port != -1 || u.host == null) return null
    val to = parseApiHost(u.host) ?: return null
    if (to.region == null || to.orgSlug != from.orgSlug || to.family != from.family || to.apex != from.apex) return null
    return "https://${u.host}"
}

/**
 * Credential-free `HEAD` that does not follow redirects; returns the `Location` of a `308` answer, else null.
 * It is sent on a copy of [client] without its interceptors, cookies and authenticator, so no credential the caller's
 * client adds can reach the region-free address. Throws on a network failure and on a 429 or a 5xx, which say nothing
 * about the address.
 */
internal fun defaultProbe(client: OkHttpClient): suspend (String) -> String? = { url ->
    withContext(Dispatchers.IO) {
        val c = client.newBuilder().followRedirects(false).followSslRedirects(false)
            .cookieJar(okhttp3.CookieJar.NO_COOKIES).authenticator(okhttp3.Authenticator.NONE).apply {
            interceptors().clear()
            networkInterceptors().clear()
        }.build()
        val req = Request.Builder().url(url).head().header("Accept", "*/*").build()
        c.newCall(req).execute().use { r ->
            if (r.code == 429 || r.code >= 500) throw java.io.IOException("the region lookup answered ${r.code}")
            if (r.code == 308) r.header("location") else null
        }
    }
}

/** The regional address [baseUrl] (a 421's `context.base_url`) names for the organization [asked] was sent to, or null. */
internal fun regionalOriginFromRefusal(asked: String, baseUrl: com.google.gson.JsonElement?): String? {
    if (baseUrl == null || !baseUrl.isJsonPrimitive || !baseUrl.asJsonPrimitive.isString) return null
    // The address exactly: no user information, port, path, query or fragment can be spelled this way.
    val named = NAMED_ORIGIN.matchEntire(baseUrl.asString)?.groupValues?.get(1) ?: return null
    val askedHost = try { java.net.URI(asked).host?.lowercase() } catch (e: Exception) { null } ?: return null
    val from = parseApiHost(askedHost) ?: return null
    val to = parseApiHost(named) ?: return null
    if (from.orgSlug == null || to.region == null || named == askedHost) return null
    if (to.orgSlug != from.orgSlug || to.family != from.family || to.apex != from.apex) return null
    return "https://$named"
}

private val NAMED_ORIGIN = Regex("https://([a-z0-9.-]+)/?")

/** Routes whose answer can come from code behind the gateway (an extension, a function, an MCP server, a model, billing): a 421 there is not the gateway's. The key set is read from one address only. */
private val PASS_THROUGH = Regex(
    "^(/@[^/]+)?/(billing(/|$)|(extensions/|mcp/?$|mcp/servers/[^/]+/call/?$|functions/[^/]+/invoke/?$|compute/llms/[^/]+/invoke(-stream)?/?$|ai/|data/[^/]+/actions/[^/]+/?$|showroom/agent/invoke/?$|rampart/jwks/?$))",
)

/** A dot segment, a backslash or a control character can move a path to another route. */
private val MOVES_THE_PATH = Regex("[\\x00-\\x1f\\\\\\x7f]|(^|/)\\.\\.?(/|$)")
private val PLAIN_ESCAPE = Regex("%(2[de]|3[0-9]|4[0-9a-f]|5[0-9af]|6[1-9a-f]|7[0-9ae])", RegexOption.IGNORE_CASE)

/** Decided on the path as a server may read it. In doubt it passes through: the only cost is a 421 that is not followed. */
internal fun passesThrough(path: String): Boolean {
    val read = PLAIN_ESCAPE.replace(path.substringBefore('?').substringBefore('#')) { it.groupValues[1].toInt(16).toChar().toString() }
        .replace(Regex("/{2,}"), "/").lowercase()
    return MOVES_THE_PATH.containsMatchIn(read) || PASS_THROUGH.containsMatchIn(read)
}

/** True for a call that is safe to send twice and carries no single-use proof. */
internal fun maySendAgain(method: String, headerNames: Iterable<String>): Boolean =
    method.uppercase() in setOf("GET", "HEAD", "PUT", "DELETE") &&
        headerNames.none { it.lowercase() in setOf("x-k9o-step-up-proof", "x-k9o-step-up-handoff") }

/** The address the gateway's `421 K9O_WRONG_REGION` answer to [url] names, or null for any other answer. */
internal fun wrongRegionOrigin(url: String, path: String, status: Int, body: String?): String? {
    if (status != 421 || body == null || passesThrough(path)) return null
    val answer = try {
        com.google.gson.JsonParser.parseString(body).takeIf { it.isJsonObject }?.asJsonObject
    } catch (e: Exception) {
        null
    } ?: return null
    fun text(name: String) = answer.get(name)?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }?.asString
    if (text("code") != "K9O_WRONG_REGION" || text("message") == null) return null
    val context = answer.get("context")?.takeIf { it.isJsonObject }?.asJsonObject ?: return null
    return regionalOriginFromRefusal(url, context.get("base_url"))
}

/**
 * Refuse a request path with a segment a URL reader takes as `.` or `..`, written out or percent-encoded. The query is
 * not read, and the message does not quote the path.
 */
private fun checkRequestPath(path: String) {
    val read = path.substringBefore('?').substringBefore('#').filterNot { it in "\t\n\u000C\r" }.trimEnd { it <= ' ' }
    val dot = read.split('/', '\\').any {
        val segment = it.replace("%2e", ".", ignoreCase = true)
        segment == "." || segment == ".."
    }
    if (dot) throw K9OGateConfigException("K9O_INVALID_FIELD_VALUE", "the request was not sent: its path holds a dot segment")
}
