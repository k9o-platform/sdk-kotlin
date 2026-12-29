package dev.k9o.gate

/**
 * What the end-user OAuth client ([OAuthClient]) throws, apart from [K9OGateConfigException] for a bad option.
 *
 * Every message is a fixed sentence and every [context] value is a fixed word: no error carries a code, verifier, state,
 * access token, refresh token or part of the callback URL, and none has a [cause], so nothing a server, a token store or
 * a network layer said can come back through one. [toString] is the class name and the message.
 */
sealed class OAuthError(
    /** A stable code, for example `K9O_OAUTH_SIGN_IN_AGAIN`. */
    val code: String,
    message: String,
    /** Fixed words only: `{field, reason}`, or `{reason, failure}` on a rejected token. */
    val context: Map<String, String> = emptyMap(),
    /** The HTTP status of the answer, or null when there was none. */
    val status: Int? = null,
) : Exception(message) {

    /** Why [CallbackRefused] was thrown. */
    enum class CallbackRefusal {
        MALFORMED_CALLBACK, REDIRECT_MISMATCH, DUPLICATE_PARAM, FRAGMENT_PARAMS, ISS_MISSING, ISS_MISMATCH, STATE_MISMATCH, CODE_MISSING;

        /** The lower-case word in `context["reason"]`. */
        val word: String get() = name.lowercase()
    }

    /** The callback URL was refused before anything was sent. `context` is `{field: "callback", reason}`. */
    class CallbackRefused(val reason: CallbackRefusal) : OAuthError(
        "K9O_OAUTH_CALLBACK_REFUSED", "The sign-in callback was refused: ${reason.word}.", mapOf("field" to "callback", "reason" to reason.word),
    )

    /**
     * The Gate host answered the authorize request with an RFC 6749 error. Only the error code is kept: [error] is one of
     * `invalid_request`, `unauthorized_client`, `access_denied`, `unsupported_response_type`, `invalid_scope`,
     * `server_error`, `temporarily_unavailable`, or `unknown`.
     */
    class Authorization(val error: String) : OAuthError(
        "K9O_OAUTH_AUTHORIZATION_ERROR", "The sign-in was refused: $error.", mapOf("reason" to error),
    )

    /** The user closed the browser before the sign-in finished, the browser function failed, or `browserTimeoutMs` passed (reason `timeout`). */
    class Cancelled(timedOut: Boolean = false) : OAuthError(
        "K9O_OAUTH_CANCELLED",
        if (timedOut) "The sign-in was not finished in time." else "The sign-in was cancelled.",
        mapOf("reason" to if (timedOut) "timeout" else "cancelled"),
    )

    /** Why [SignInAgain] was thrown. */
    enum class SignInAgainReason {
        NOT_SIGNED_IN, INVALID_GRANT, TOKEN_REJECTED, SIGNED_OUT;

        val word: String get() = name.lowercase()
    }

    /**
     * Terminal: the session is over and the store has been cleared. Send the user through sign-in again.
     * - `NOT_SIGNED_IN`: the store holds no session;
     * - `INVALID_GRANT`: the Gate host refused the code or the refresh token (expired, revoked, ended, or a replay, which
     *   itself ends the session);
     * - `TOKEN_REJECTED`: an access token failed verification; [failure] says which check (`INVALID_SIGNATURE`,
     *   `ISSUER_MISMATCH`, `AUDIENCE_MISMATCH`, `EXPIRED`, `NOT_YET_VALID`, `ALGORITHM_NOT_ALLOWED`, `NO_MATCHING_KEY`,
     *   `KEY_ALGORITHM_MISMATCH`, `ALGORITHM_UNAVAILABLE`, `MALFORMED`, `APP_MISMATCH` or `CLAIMS_SHAPE`);
     * - `SIGNED_OUT`: [OAuthClient.signOut] ran while this request was in flight.
     */
    class SignInAgain(val reason: SignInAgainReason, val failure: String? = null) : OAuthError(
        "K9O_OAUTH_SIGN_IN_AGAIN",
        "Sign in again: ${reason.word}.",
        if (failure == null) mapOf("reason" to reason.word) else mapOf("reason" to reason.word, "failure" to failure),
        status = if (reason == SignInAgainReason.INVALID_GRANT) 400 else null,
    )

    /** Why [RefreshUncertain] was thrown. */
    enum class UncertainReason {
        NETWORK, TIMEOUT, SERVER_ERROR, UNEXPECTED_RESPONSE;

        val word: String get() = name.lowercase()
    }

    /**
     * A refresh request was sent and no usable answer came back, so the Gate host may have rotated the refresh token. The
     * stored token is left as it was. Sending it again would, if the first request did rotate it, be a replay, which ends
     * the session; the client therefore never retries this by itself. Call [OAuthClient.refresh] again when the app
     * chooses to (for example when the network is back); the retry then throws [SignInAgain] if the session ended.
     */
    class RefreshUncertain(val reason: UncertainReason, status: Int?) : OAuthError(
        "K9O_OAUTH_REFRESH_UNCERTAIN", "The refresh did not complete: ${reason.word}.", mapOf("reason" to reason.word), status,
    ) {
        val retryable: Boolean get() = true
    }

    /** The Gate host answered 429 for longer than the client waits. Nothing was processed; retry after [retryAfterSec]. */
    class RateLimited(val retryAfterSec: Long) : OAuthError(
        "RATE_LIMITED", "Too many sign-in requests; try again later.", mapOf("reason" to "temporarily_unavailable"), 429,
    )

    /** Why [Protocol] was thrown. */
    enum class ProtocolReason {
        INVALID_REQUEST, INVALID_CLIENT, UNSUPPORTED_GRANT_TYPE, REDIRECT_REFUSED, UNEXPECTED_STATUS, MALFORMED_RESPONSE, SERVER_ERROR, NETWORK, TIMEOUT;

        val word: String get() = name.lowercase()
    }

    /** Any other failure of a token, revoke or key-set request. The stored session is left as it was. */
    class Protocol(val reason: ProtocolReason, status: Int?, val field: String = "response") : OAuthError(
        "K9O_OAUTH_PROTOCOL_ERROR", "The Gate host request failed: ${reason.word}.", mapOf("field" to field, "reason" to reason.word), status,
    )

    /** The app's [TokenStore] threw. `context["reason"]` names the operation (`load`, `save`, `delete`). */
    class StoreFailed(val operation: String) : OAuthError(
        "K9O_OAUTH_STORE_FAILED", "The token store failed to $operation.", mapOf("field" to "store", "reason" to operation),
    )

    /** No cryptographically strong random source is available; sign-in cannot start. The message is fixed. */
    class RandomUnavailable : OAuthError(
        "K9O_OAUTH_RANDOM_UNAVAILABLE", "No cryptographically strong random source is available; sign-in cannot start.", mapOf("reason" to "random_unavailable"),
    )

    override fun toString(): String = "${javaClass.simpleName}($code): $message"
}
