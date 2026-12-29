package dev.k9o.gate

import com.google.gson.annotations.SerializedName

/*
 * Native sign-up, address confirmation and one-time passcodes: `signUp` (on [GateClient]), `email.verify`,
 * `passwordless.requestOtp` and `passwordless.verifyOtp`. Same routes, bodies and answers as `@k9o/gate`; no bearer token.
 * The native magic link is in `NativeMagicLink.kt`.
 */

// MARK: - Models

/** Returned by [GateClient.signUp]: the new user and never a session. */
data class SignUpResult(val user: EndUser)

/** Returned by [GateEmail.verify]. `verified` is always true: any other answer is a [GateError.Decoding]. */
data class VerifyEmailResult(val verified: Boolean)

/** The purposes of a one-time passcode. Any string is passed through to the gateway; these are the four it knows. */
object OtpPurpose {
    const val SIGNIN = "signin"
    const val MAGIC_LINK = "magic_link"
    const val PASSWORD_RESET = "password_reset"
    const val MFA_CHALLENGE = "mfa_challenge"
}

/** The passcode that was sent: its [id] and the ISO 8601 instant it [expiresAt]. */
data class OtpIssued(val id: String, @SerializedName("expires_at") val expiresAt: String)

/**
 * Returned by [GatePasswordless.requestOtp]: the same whether or not the address has an account. [debugCode] is set only by
 * a test deployment that returns it; the SDK never logs or stores it (and [toString] leaves it out).
 */
data class RequestOtpResult(val otp: OtpIssued, @SerializedName("debug_code") val debugCode: String? = null) {
    override fun toString(): String = "RequestOtpResult(otp=$otp)"
}

/**
 * Returned by [GatePasswordless.verifyOtp]. Purpose `signin`: a [session] (its refresh token is stored), or, when the
 * account has a confirmed authenticator, an [mfa] challenge and no session (nothing is stored: finish with
 * [GateMfa.challenge]). Any other purpose: only [verified] and maybe [endUserId]. [methodsRemoved] is true when set-up
 * sign-in methods were removed with this first proof: tell the person.
 */
data class VerifyOtpResult(
    val verified: Boolean,
    val session: Session?,
    val mfa: MfaChallenge?,
    @SerializedName("end_user_id") val endUserId: String?,
    @SerializedName("methods_removed") val methodsRemoved: Boolean?,
)

// MARK: - Wire shapes (internal)

/** The body is closed: `display_name` is left out when null (Gson omits nulls). */
internal data class SignUpBody(val email: String, val password: String, @SerializedName("display_name") val displayName: String?)
/** Typed loosely on purpose: an extra `session` in the answer is ignored. */
internal data class SignUpWire(val user: EndUser?)
internal data class VerifyEmailBody(val email: String, val code: String, val password: String)
internal data class VerifyEmailWire(val verified: Boolean?)
internal data class RequestOtpBody(val email: String, val purpose: String?)
internal data class VerifyOtpBody(val email: String, val code: String, val purpose: String?)

// MARK: - email.verify

class GateEmail internal constructor(private val client: GateAuthClient) {
    /**
     * Confirm the address of a password sign-up with the six-digit [code] that was emailed and the [password] the sign-up
     * chose. No bearer token is sent. The answer is `verified = true` and no session; nothing is stored: the person then
     * signs in.
     *
     * Checked before anything is sent, in this order: [email] (3 to 254 characters with an `@`, reason `email_invalid`),
     * [code] (exactly six ASCII digits, `code_format`) and [password] (1 to 1,024 UTF-16 code units, `password_length`).
     * A refusal is a [K9OGateConfigException] with code `K9O_INVALID_FIELD_VALUE` and context `field` and `reason`. No error
     * carries the code or the password.
     *
     * Throws [GateError.InvalidCredentials] (401) when the code or the password is not right, the code expired or was used,
     * or no sign-up is waiting for this address (the answer does not say which), and [GateError.RateLimited] (429) after
     * too many wrong tries for the address.
     *
     * Mirrors: `POST /@<projectSlug>/gate/email/verify`
     */
    suspend fun verify(email: String, code: String, password: String): VerifyEmailResult {
        if (email.length < 3 || email.length > 254 || !email.contains('@')) throw refuse("email", "email_invalid")
        if (code.length != 6 || !code.all { it in '0'..'9' }) throw refuse("code", "code_format")
        if (password.length < 1 || password.length > 1024) throw refuse("password", "password_length")
        return guarded(listOf(code, password), minLength = 4) {
            val out: VerifyEmailWire? = client.post("email/verify", VerifyEmailBody(email, code, password))
            if (out?.verified != true) throw decodingError(IllegalStateException("verified is not true"), client.redacted)
            VerifyEmailResult(true)
        }
    }
}

// MARK: - passwordless

/** One-time passcode by email. No bearer token is sent. Both calls ask the project which region holds the email first, like [GateClient.signIn]. */
class GatePasswordless internal constructor(private val client: GateAuthClient, private val tokenStore: TokenStore?) {
    /** The verifier's random source: null is `SecureRandom`. Set only by a test. */
    internal var random: PkceRandom? = null

    /**
     * Email a magic link that only this app, on this device, can finish. A fresh verifier (32 bytes from `SecureRandom`,
     * base64url) is made and put in [store]; only its S256 challenge is sent (there is no `plain`). [redirectUri] must be
     * one of the app's registered redirects; the emailed link is `<redirectUri>#t=<token>`. The answer is the same for an
     * address the project does not know; [RequestMagicLinkResult.debugLink] is set only by a test deployment.
     *
     * Order: [email] (3 to 254 characters with an `@`, `email_invalid`), [clientId] (1 to 255, `client_id_invalid`) and
     * [redirectUri] (1 to 2,048, `redirect_uri_invalid`) are checked first (a [K9OGateConfigException] with code
     * `K9O_INVALID_FIELD_VALUE`, nothing sent or stored); then the project is asked which region holds the email (a failure
     * there is raised and the store is untouched); then the verifier and the origin the send goes to (the located region origin, or the base) are stored as one entry, and the challenge is sent to that origin. If the send fails
     * for any reason the verifier is deleted again. A later request replaces the verifier, so an earlier link no longer
     * opens here. Use the SAME [store] for [completeNativeMagicLink].
     *
     * Throws [GateError.Unknown] with code `K9O_GATE_REDIRECT_NOT_ALLOWED` (400) and [GateError.RateLimited] (429). No
     * error carries the verifier or the challenge.
     *
     * Mirrors: `POST /@<projectSlug>/gate/magic-link/native/send`
     */
    suspend fun requestNativeMagicLink(
        email: String,
        clientId: String,
        redirectUri: String,
        store: NativeMagicLinkStore,
    ): RequestMagicLinkResult = requestMagicLinkImpl(client, random, email, clientId, redirectUri, store)

    /**
     * Finish the sign-in when the app is opened with the emailed link. Pass the URL exactly as the OS gave it, the app's
     * [clientId], and the same [store] as the request.
     *
     * Two cases never reach the gateway and return [CompleteNativeMagicLinkResult.Refused]: `malformed_link` (no usable `t`
     * in the fragment; the store is not touched) and `verifier_missing` (this device holds no verifier: show
     * `errorDescription`, which tells the person to request a new link on this device). Otherwise the token and the
     * verifier are sent and the answer is [CompleteNativeMagicLinkResult.Redeemed]: a `session` (its refresh token is
     * remembered with its origin and, like `verifyOtp`, saved to the token store), or an `mfa` challenge and no session
     * (nothing is stored): finish it with `mfa.challenge(result.mfa, code)`. An answer with both throws [GateError.Decoding].
     *
     * The verifier is deleted when the gateway answers and when it refuses with a 4xx other than 429 (the link is spent or
     * this verifier cannot open it); it is kept on a network error, a 5xx or a 429, so the person can open the link again.
     * The call is never retried and goes to the origin the send went to, which the store entry holds (the located region origin or the configured base; it is checked first, and an entry whose origin fails the check is deleted and returns `verifier_missing` with no request); there is no region lookup, and nothing in the link can change the origin. That origin is also remembered for the session's refresh. Throws [GateError.InvalidCredentials] (401)
     * when the link is wrong, expired, used, or was not requested by this app and device. No error carries the token or the
     * verifier.
     *
     * Mirrors: `POST /@<projectSlug>/gate/magic-link/native/redeem`
     */
    suspend fun completeNativeMagicLink(url: String, clientId: String, store: NativeMagicLinkStore): CompleteNativeMagicLinkResult {
        val result = completeMagicLinkImpl(client, url, clientId, store)
        val token = (result as? CompleteNativeMagicLinkResult.Redeemed)?.session?.refreshToken
        if (token != null) tokenStore?.save(token)
        return result
    }

    /** The token in an opened URL, from the fragment only. Pure: no store, no network. See [NativeMagicLinkParseResult]. */
    fun parseNativeMagicLinkUrl(url: String): NativeMagicLinkParseResult = parseNativeMagicLink(url)

    /**
     * Email a one-time passcode. The answer is the same whether or not the address has an account, and carries `debugCode`
     * only on a test deployment that returns it. [purpose] (see [OtpPurpose]) defaults to `signin` at the gateway; it is
     * passed through unchecked and left out when null. Nothing is stored.
     *
     * Mirrors: `POST /@<projectSlug>/gate/otp/request`
     */
    suspend fun requestOtp(email: String, purpose: String? = null): RequestOtpResult {
        val origin = client.locate(email)
        val out: RequestOtpResult? = client.post("otp/request", RequestOtpBody(email, purpose), origin)
        if (out?.otp == null) throw decodingError(IllegalStateException("otp is missing"), client.redacted)
        return out
    }

    /**
     * Verify the [code] with the same [purpose] as [requestOtp]. For `signin` the answer carries a `session`, whose refresh
     * token is stored, or, when the account has a confirmed authenticator, an `mfa` challenge and no session (nothing is
     * stored): finish it with `mfa.challenge(result.mfa, authenticatorCode)`. For any other purpose it only confirms. An
     * answer with both a session and an mfa is a [GateError.Decoding] and nothing is stored.
     *
     * Throws [GateError.InvalidCredentials] (401) for a wrong, expired or used code. No error carries the code.
     *
     * Mirrors: `POST /@<projectSlug>/gate/otp/verify`
     */
    suspend fun verifyOtp(email: String, code: String, purpose: String? = null): VerifyOtpResult {
        val origin = client.locate(email)
        val out: VerifyOtpResult? = guarded(listOf(code), minLength = 4) {
            client.post("otp/verify", VerifyOtpBody(email, code, purpose), origin)
        }
        if (out == null) throw decodingError(IllegalStateException("answer is empty"), client.redacted)
        val session = out.session
        if (session != null && out.mfa != null) throw decodingError(IllegalStateException("answer has both session and mfa"), client.redacted)
        if (session != null) {
            val refreshToken: String? = session.refreshToken
            if (refreshToken.isNullOrEmpty()) throw decodingError(IllegalStateException("session has no refresh token"), client.redacted)
            SessionOrigins.remember(refreshToken, origin)
            tokenStore?.save(refreshToken)
        }
        return out
    }
}
