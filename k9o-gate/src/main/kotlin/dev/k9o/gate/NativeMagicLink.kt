package dev.k9o.gate

import com.google.gson.annotations.SerializedName
import android.content.Context
import android.content.SharedPreferences
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import java.security.MessageDigest

/*
 * Native magic link: `passwordless.requestNativeMagicLink`, `passwordless.completeNativeMagicLink` and
 * `passwordless.parseNativeMagicLinkUrl`. The link is bound to this app on this device the way a PKCE sign-in is: the
 * request makes a secret verifier (32 bytes from `SecureRandom`, base64url), sends only its S256 challenge and keeps the
 * verifier in a [NativeMagicLinkStore]; the emailed link carries the token in the URL fragment (`<redirect>#t=<token>`).
 * Same routes, bodies and answers as `@k9o/gate`. Nothing here logs, or puts in an error, the token, the verifier, the
 * challenge or the opened URL.
 */

// MARK: - The store

/**
 * Where the verifier waits between the request and the link. Implement it over the platform's secure storage:
 * [KeystoreNativeMagicLinkStore] is the Android Keystore-backed one. It holds ONE verifier: a new request replaces the one
 * before it, so only the newest link opens on this device.
 */
interface NativeMagicLinkStore {
    /** Keep this entry, replacing any other. The verifier and the origin are written together, as ONE entry. */
    fun put(entry: NativeMagicLinkEntry)

    /** The entry, or null when none is held. */
    fun get(): NativeMagicLinkEntry?

    /** Delete the entry. Deleting when none is held is not an error. */
    fun remove()
}

/**
 * What waits between the request and the link: the [verifier] and the [origin] the send actually went to (the located
 * region origin, or the configured base when there was no usable locate answer). The redeem goes to that origin. The
 * origin comes only from the SDK's own configuration and the locate answer, never from the link. [toString] leaves the
 * verifier out.
 */
data class NativeMagicLinkEntry(val verifier: String, val origin: String) {
    override fun toString(): String = "NativeMagicLinkEntry(origin=$origin)"
}

/**
 * An in-memory [NativeMagicLinkStore] FOR TESTS ONLY. It is not secure storage: the verifier is readable by any code in
 * the process and is lost when the process ends. Never use it in an app.
 */
class InMemoryNativeMagicLinkStoreForTestsOnly : NativeMagicLinkStore {
    @Volatile private var held: NativeMagicLinkEntry? = null
    override fun put(entry: NativeMagicLinkEntry) { held = NativeMagicLinkEntry(entry.verifier, entry.origin) }
    override fun get(): NativeMagicLinkEntry? = held
    override fun remove() { held = null }

    /** What is held, for a test's assertions. */
    fun peek(): NativeMagicLinkEntry? = held
}

/** One file name for the whole entry, so a backup exclusion is one line: `<exclude domain="sharedpref" path="k9o_gate_magic_link.xml"/>`. */
private const val ML_PREFS_FILE = "k9o_gate_magic_link"
private const val ML_KEY_ENTRY = "entry"
private val mlGson = com.google.gson.Gson()

/** The one serialized form: the verifier and the origin in a single string, so one write and one read cover both. */
private data class MlWire(val v: String?, val o: String?)

/**
 * Android [NativeMagicLinkStore] backed by `EncryptedSharedPreferences`, like [KeystoreTokenStore]: the verifier is
 * encrypted at rest with AES-256-GCM under a key held in the Android Keystore (hardware-backed where the device supports
 * it). It uses its own preferences file, so it never touches the refresh token that [KeystoreTokenStore] keeps.
 *
 * The verifier and the origin are kept as ONE entry (one key, one serialized value), never two items. The file is
 * `shared_prefs/k9o_gate_magic_link.xml`. The Keystore key does not leave the device, so a restored copy of the file
 * could not be read: if your app allows backup, exclude that file from it (see the README). A value that cannot be
 * read or decoded counts as no entry and is deleted.
 *
 * ```kotlin
 * val link = KeystoreNativeMagicLinkStore(applicationContext)
 * gate.passwordless.requestNativeMagicLink(email, clientId, redirectUri, link)
 * ```
 *
 * Requires Android API 23+.
 */
class KeystoreNativeMagicLinkStore internal constructor(private val prefs: SharedPreferences) : NativeMagicLinkStore {
    /** Production constructor: `EncryptedSharedPreferences` with an AES-256-GCM `MasterKey` in the Android Keystore. Pass `applicationContext`. */
    constructor(context: Context) : this(
        EncryptedSharedPreferences.create(
            context,
            ML_PREFS_FILE,
            MasterKey.Builder(context).setKeyScheme(MasterKey.KeyScheme.AES256_GCM).build(),
            EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
            EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM,
        ),
    )

    // commit(), not apply(): the entry must be on disk before the request is sent, and gone when remove() returns.
    override fun put(entry: NativeMagicLinkEntry) {
        prefs.edit().putString(ML_KEY_ENTRY, mlGson.toJson(MlWire(entry.verifier, entry.origin))).commit()
    }

    override fun get(): NativeMagicLinkEntry? {
        val raw = try { prefs.getString(ML_KEY_ENTRY, null) } catch (e: Exception) { null } ?: return dropIfUnreadable()
        val wire = try { mlGson.fromJson(raw, MlWire::class.java) } catch (e: Exception) { null }
        val v = wire?.v
        val o = wire?.o
        if (v == null || o == null) { remove(); return null }
        return NativeMagicLinkEntry(v, o)
    }

    override fun remove() { try { prefs.edit().remove(ML_KEY_ENTRY).commit() } catch (e: Exception) { } }

    /** Nothing readable under the key: an entry that cannot be decrypted is cleared, so it is not held forever. */
    private fun dropIfUnreadable(): NativeMagicLinkEntry? {
        if (try { prefs.contains(ML_KEY_ENTRY) } catch (e: Exception) { true }) remove()
        return null
    }
}

// MARK: - Models

/** The link that was sent: [sent] and, when the gateway gives one, the ISO 8601 instant it [expiresAt]. */
data class MagicLinkSent(val sent: Boolean, @SerializedName("expires_at") val expiresAt: String? = null)

/**
 * Returned by [GatePasswordless.requestNativeMagicLink]: the same whether or not the address has an account. [debugLink] is
 * set only by a test deployment that returns it; the SDK never logs or stores it (and [toString] leaves it out).
 */
data class RequestMagicLinkResult(@SerializedName("magic_link") val magicLink: MagicLinkSent, @SerializedName("debug_link") val debugLink: String? = null) {
    override fun toString(): String = "RequestMagicLinkResult(magicLink=$magicLink)"
}

/** The refusals that make no gateway call. */
enum class NativeMagicLinkRefusal(val code: String, val errorDescription: String) {
    /** The URL carries no usable `t` in its fragment. Nothing in the store is touched. */
    MALFORMED_LINK("malformed_link", "This link does not carry a sign-in token. Request a new link."),

    /** This device holds no verifier: the link was requested elsewhere, or the app was reinstalled. */
    VERIFIER_MISSING("verifier_missing", "This sign-in link was not requested on this device. Request a new link on the device you are using now."),
}

/** What [GatePasswordless.parseNativeMagicLinkUrl] makes of an opened URL. */
sealed class NativeMagicLinkParseResult {
    /** The token from the fragment. [toString] leaves it out. */
    class Token internal constructor(val token: String) : NativeMagicLinkParseResult() {
        override fun toString(): String = "Token"
        override fun equals(other: Any?): Boolean = other is Token && other.token == token
        override fun hashCode(): Int = token.hashCode()
    }

    /** No usable token: [error] is `malformed_link`, and [errorDescription] is a fixed sentence with no part of the URL. */
    object Malformed : NativeMagicLinkParseResult() {
        val error: String get() = NativeMagicLinkRefusal.MALFORMED_LINK.code
        val errorDescription: String get() = NativeMagicLinkRefusal.MALFORMED_LINK.errorDescription
    }
}

/**
 * Returned by [GatePasswordless.completeNativeMagicLink]: [Redeemed], the gateway's answer, or [Refused], a refusal that
 * made no gateway call. A gateway failure is thrown as a [GateError].
 */
sealed class CompleteNativeMagicLinkResult {
    /**
     * The gateway's redeem answer. A [session] (its refresh token is stored) or, when the account has a confirmed
     * authenticator, an [mfa] challenge and no session (nothing is stored: finish it with [GateMfa.challenge]).
     * [methodsRemoved] is true when set-up sign-in methods were removed with this first proof: tell the person.
     */
    data class Redeemed(
        val redeemed: Boolean,
        val session: Session?,
        val mfa: MfaChallenge?,
        @SerializedName("end_user_id") val endUserId: String?,
        @SerializedName("methods_removed") val methodsRemoved: Boolean?,
    ) : CompleteNativeMagicLinkResult()

    /** No gateway call was made. Show [errorDescription] to the person; [error] is `malformed_link` or `verifier_missing`. */
    data class Refused(val reason: NativeMagicLinkRefusal) : CompleteNativeMagicLinkResult() {
        val error: String get() = reason.code
        val errorDescription: String get() = reason.errorDescription
    }
}

// MARK: - Wire shapes (internal)

internal data class SendMagicLinkBody(
    val email: String,
    @SerializedName("client_id") val clientId: String,
    @SerializedName("redirect_uri") val redirectUri: String,
    @SerializedName("code_challenge") val codeChallenge: String,
    @SerializedName("code_challenge_method") val codeChallengeMethod: String,
)
internal data class RedeemMagicLinkBody(val token: String, @SerializedName("code_verifier") val codeVerifier: String, @SerializedName("client_id") val clientId: String) {
    override fun toString(): String = "RedeemMagicLinkBody"
}

// MARK: - Pure steps

private val ML_VERIFIER = Regex("^[A-Za-z0-9_-]{43}$")
private val ML_TOKEN = Regex("^[A-Za-z0-9_-]{1,512}$")

/** base64url(SHA-256(ASCII(verifier))), 43 characters. */
internal fun magicLinkChallengeS256(verifier: String): String =
    base64UrlEncode(MessageDigest.getInstance("SHA-256").digest(verifier.toByteArray(Charsets.US_ASCII)))

/**
 * The token in an opened URL: `t` in the URL FRAGMENT and nowhere else (a `t` in the query or the path is never read).
 * The fragment is what follows the first `#`; it is split on `&`; each part is split at its first `=`; the parts whose
 * name is exactly `t` count. Exactly one must count, and its value, taken verbatim with no percent-decoding, must be 1 to
 * 512 characters of `A-Z a-z 0-9 - _`. Anything else is [NativeMagicLinkParseResult.Malformed]. No URL parser is used.
 */
internal fun parseNativeMagicLink(url: String): NativeMagicLinkParseResult {
    val hash = url.indexOf('#')
    if (hash < 0) return NativeMagicLinkParseResult.Malformed
    val values = ArrayList<String>(1)
    for (part in url.substring(hash + 1).split('&')) {
        val eq = part.indexOf('=')
        if (eq > 0 && part.substring(0, eq) == "t") values.add(part.substring(eq + 1))
    }
    if (values.size != 1 || !ML_TOKEN.matches(values[0])) return NativeMagicLinkParseResult.Malformed
    return NativeMagicLinkParseResult.Token(values[0])
}

/**
 * The stored origin may be used only if it is the configured [base] itself, or a regional gateway host that passes the
 * locate-answer rule against the base (https, no port, path, query, fragment or user info; same organization, family and
 * apex; the region code in the host), AND equals its own canonical form character for character.
 */
internal fun storedOriginAllowed(base: String, origin: String): Boolean {
    if (origin == base) return true
    val host = try { java.net.URI(origin).host } catch (e: Exception) { null } ?: return false
    val region = parseApiHost(host)?.region ?: return false
    return validatedRegionOrigin(base, region, origin) == origin
}

/** A 4xx other than 429: the gateway looked at the link and said no, so it is spent or this verifier cannot open it. */
private fun settled(e: GateError): Boolean = e.status.let { it != null && it in 400..499 && it != 429 }

// MARK: - Calls (on GatePasswordless)

internal suspend fun requestMagicLinkImpl(
    client: GateAuthClient,
    random: PkceRandom?,
    email: String,
    clientId: String,
    redirectUri: String,
    store: NativeMagicLinkStore,
): RequestMagicLinkResult {
    if (email.length < 3 || email.length > 254 || !email.contains('@')) throw refuse("email", "email_invalid")
    if (clientId.length < 1 || clientId.length > 255) throw refuse("clientId", "client_id_invalid")
    if (redirectUri.length < 1 || redirectUri.length > 2048) throw refuse("redirectUri", "redirect_uri_invalid")
    // The origin is the located region origin or the configured base: never anything from a link.
    val origin = client.locate(email)
    val verifier = createCodeVerifier(random)
    val challenge = magicLinkChallengeS256(verifier)
    store.put(NativeMagicLinkEntry(verifier, origin))
    try {
        val out: RequestMagicLinkResult? = guarded(listOf(verifier, challenge), minLength = 4) {
            client.post("magic-link/native/send", SendMagicLinkBody(email, clientId, redirectUri, challenge, "S256"), origin)
        }
        if (out?.magicLink == null) throw decodingError(IllegalStateException("magicLink is missing"), client.redacted)
        return out
    } catch (e: Throwable) {
        store.remove()
        throw e
    }
}

internal suspend fun completeMagicLinkImpl(
    client: GateAuthClient,
    url: String,
    clientId: String,
    store: NativeMagicLinkStore,
): CompleteNativeMagicLinkResult {
    if (clientId.length < 1 || clientId.length > 255) throw refuse("clientId", "client_id_invalid")
    val parsed = parseNativeMagicLink(url)
    if (parsed !is NativeMagicLinkParseResult.Token) return CompleteNativeMagicLinkResult.Refused(NativeMagicLinkRefusal.MALFORMED_LINK)
    val entry = store.get() ?: return CompleteNativeMagicLinkResult.Refused(NativeMagicLinkRefusal.VERIFIER_MISSING)
    if (!ML_VERIFIER.matches(entry.verifier) || !storedOriginAllowed(client.originFor(null), entry.origin)) {
        store.remove()
        return CompleteNativeMagicLinkResult.Refused(NativeMagicLinkRefusal.VERIFIER_MISSING)
    }
    // The redeem goes to the origin the send went to, with no locate request.
    val origin = entry.origin
    val held = entry.verifier
    val out: CompleteNativeMagicLinkResult.Redeemed? = try {
        guarded(listOf(parsed.token, held), minLength = 4) {
            client.post("magic-link/native/redeem", RedeemMagicLinkBody(parsed.token, held, clientId), origin)
        }
    } catch (e: GateError) {
        if (settled(e)) store.remove()
        throw e
    }
    // The gateway answered: the link is spent whatever the answer holds, so the verifier goes first.
    store.remove()
    if (out == null) throw decodingError(IllegalStateException("answer is empty"), client.redacted)
    val session = out.session
    if (session != null && out.mfa != null) throw decodingError(IllegalStateException("answer has both session and mfa"), client.redacted)
    if (session != null) {
        val refreshToken: String? = session.refreshToken
        if (refreshToken.isNullOrEmpty()) throw decodingError(IllegalStateException("session has no refresh token"), client.redacted)
        SessionOrigins.remember(refreshToken, origin)
    }
    return out
}
