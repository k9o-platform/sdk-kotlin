package dev.k9o.gate

import com.google.gson.annotations.SerializedName
import com.google.gson.Gson

// MARK: - Push devices: models

/**
 * What [GateDevices.register] takes. The same body the gateway takes, checked before it is sent.
 *
 * [app] is your app's id: a lowercase slug you choose, `^[a-z][a-z0-9-]{0,62}$`. [platform] is `ios` or `android`.
 * [service] is `apns` (Apple, `ios` only: [token] is even-length hex, 64 to 200 characters) or `fcm` (Firebase, `ios` or `android`: [token] is
 * 100 to 4,096 characters of letters, digits, `_`, `:` and `-`). [environment] is the Apple environment of the build,
 * `sandbox` or `production`: required with `apns`, refused with `fcm`.
 *
 * [toString] leaves the token out.
 */
data class RegisterDeviceInput(
    val app: String,
    val platform: String,
    val service: String,
    val token: String,
    val environment: String? = null,
) {
    override fun toString(): String =
        "RegisterDeviceInput(app=$app, platform=$platform, service=$service, token=[removed], environment=$environment)"
}

/** What [GateDevices.refresh] takes: the device's new token, in either service's format. [toString] leaves the token out. */
data class RefreshDeviceInput(val token: String) {
    override fun toString(): String = "RefreshDeviceInput(token=[removed])"
}

/**
 * One registered device. The token is never returned. [deviceId] is `dvc_<base62>`; [environment] is null for `fcm`;
 * [registeredAt] and [lastRefreshedAt] are ISO 8601 instants in UTC.
 */
data class Device(
    @SerializedName("device_id") val deviceId: String,
    val app: String,
    val platform: String,
    val service: String,
    val environment: String?,
    @SerializedName("registered_at") val registeredAt: String,
    @SerializedName("last_refreshed_at") val lastRefreshedAt: String,
)

/** Returned by [GateDevices.remove]. */
data class RemoveDeviceResult(@SerializedName("device_id") val deviceId: String, val deleted: Boolean)

// MARK: - Push devices: checks before sending

private val APP = Regex("^[a-z][a-z0-9-]{0,62}$")
private val APNS_TOKEN = Regex("^(?:[0-9A-Fa-f]{2}){32,100}$")
private val FCM_TOKEN = Regex("^[A-Za-z0-9_:-]{100,4096}$")
private const val DEVICE_ID_MAX = 68
private const val PROJECT_SLUG_MAX = 63
private const val REMOVED = "[removed]"

/** The refusal. [reason] is a fixed word; no value the caller passed is put in the message or the context. */
internal fun refuse(field: String, reason: String) = K9OGateConfigException(
    code = "K9O_INVALID_FIELD_VALUE",
    message = "$field is not valid: ${reason.replace('_', ' ')}",
    context = mapOf("field" to field, "reason" to reason),
)

/** JavaScript's `encodeURIComponent`: everything but letters, digits and `-_.!~*'()` is percent-encoded as UTF-8 bytes. */
internal fun encodeUriComponent(value: String): String {
    val out = StringBuilder()
    for (b in value.toByteArray(Charsets.UTF_8)) {
        val c = (b.toInt() and 0xff).toChar()
        if (c in 'A'..'Z' || c in 'a'..'z' || c in '0'..'9' || c in "-_.!~*'()") {
            out.append(c)
        } else {
            out.append('%').append("0123456789ABCDEF"[(b.toInt() shr 4) and 0xf]).append("0123456789ABCDEF"[b.toInt() and 0xf])
        }
    }
    return out.toString()
}

/**
 * One path segment, percent-encoded. Empty, too long, `.` and `..` are refused, and so is a value that becomes `.` or
 * `..` once `%2e` is read as a dot, so no encoding walks the path up or sideways.
 */
internal fun devicePathSegment(value: String, field: String, max: Int): String {
    if (value.isEmpty()) throw refuse(field, "required")
    if (value.length > max) throw refuse(field, "too_long")
    val plain = value.replace(Regex("%2e", RegexOption.IGNORE_CASE), ".")
    if (plain == "." || plain == "..") throw refuse(field, "dot_segment")
    return encodeUriComponent(value)
}

/** The body `register` sends, or a refusal. Checked in the order the gateway checks: service, token, app, platform, pairing, environment. */
internal fun checkRegistration(input: RegisterDeviceInput): Map<String, String> {
    val service = input.service
    if (service != "apns" && service != "fcm") throw refuse("service", "service_unknown")
    if (!(if (service == "apns") APNS_TOKEN else FCM_TOKEN).matches(input.token)) throw refuse("token", "token_format")
    if (!APP.matches(input.app)) throw refuse("app", "app_invalid")
    if (input.platform != "ios" && input.platform != "android") throw refuse("platform", "platform_unknown")
    if (input.platform == "android" && service != "fcm") throw refuse("service", "service_platform_mismatch")
    val body = linkedMapOf("app" to input.app, "platform" to input.platform, "service" to service, "token" to input.token)
    if (service == "apns") {
        val env = input.environment
        if (env != "sandbox" && env != "production") throw refuse("environment", "environment_required")
        body["environment"] = env
    } else if (input.environment != null) {
        throw refuse("environment", "environment_not_fcm")
    }
    return body
}

internal fun checkRefresh(input: RefreshDeviceInput): Map<String, String> {
    if (!(APNS_TOKEN.matches(input.token) || FCM_TOKEN.matches(input.token))) throw refuse("token", "token_format")
    return mapOf("token" to input.token)
}

// MARK: - Push devices: no secret in an error

private val scrubGson = Gson()

/** [text] with every given secret replaced, wherever it sits. A secret shorter than [minLength] (8 for tokens; 4 for authenticator and email codes) is left alone. */
internal fun scrubText(text: String, secrets: List<String>, minLength: Int = 8): String {
    var out = text
    for (s in secrets) {
        if (s.length < minLength) continue
        val jsonForm = scrubGson.toJson(s).let { it.substring(1, it.length - 1) }
        for (form in linkedSetOf(s, encodeUriComponent(s), jsonForm)) out = out.replace(form, REMOVED)
    }
    return out
}

private fun scrubValue(v: Any?, secrets: List<String>, minLength: Int): Any? = when (v) {
    is String -> scrubText(v, secrets, minLength)
    is List<*> -> v.map { scrubValue(it, secrets, minLength) }
    is Map<*, *> -> v.entries.associate { (k, x) -> (if (k is String) scrubText(k, secrets, minLength) else k.toString()) to scrubValue(x, secrets, minLength) }
    else -> v
}

/** What stands in for a cause: its text with the secrets taken out, and none of its own cause or stack. */
private class ScrubbedCause(message: String) : Exception(message) {
    override fun fillInStackTrace(): Throwable = this
}

/** [e] again, with the push token and the bearer token taken out of every text it carries, its cause included. */
private fun scrubbed(e: GateError, secrets: List<String>, minLength: Int): GateError {
    val fields = GateErrorFields(
        message = scrubText(e.message ?: "", secrets, minLength),
        publicMessage = e.publicMessage,
        cause = e.cause?.let { ScrubbedCause(scrubText(it.toString(), secrets, minLength)) },
        status = e.status,
        code = e.code,
        recommendation = e.recommendation?.let { scrubText(it, secrets, minLength) },
        retryAfterSec = e.retryAfterSec,
        context = e.context.entries.associate { (k, x) -> scrubText(k, secrets, minLength) to scrubValue(x, secrets, minLength) },
        requestId = e.requestId,
        body = e.body?.let { scrubText(it, secrets, minLength) },
        sessionEndReason = e.sessionEndReason,
    )
    return when (e) {
        is GateError.Unauthenticated -> GateError.Unauthenticated(fields)
        is GateError.Forbidden -> GateError.Forbidden(fields)
        is GateError.InvalidCredentials -> GateError.InvalidCredentials(fields)
        is GateError.RateLimited -> GateError.RateLimited(e.statusCode, fields)
        is GateError.RegionUnavailable -> GateError.RegionUnavailable(e.statusCode, fields)
        is GateError.Network -> GateError.Network(fields)
        is GateError.Decoding -> GateError.Decoding(fields)
        is GateError.Unknown -> GateError.Unknown(e.statusCode, fields)
    }
}

/**
 * Run [call]; an error it throws leaves with the push token and the bearer token taken out of its message, context,
 * recommendation, body and cause, in case a server or a network layer put one back. The gateway never does; this is the
 * second lock.
 */
internal suspend fun <T> guarded(secrets: List<String>, minLength: Int = 8, call: suspend () -> T): T {
    try {
        return call()
    } catch (e: GateError) {
        throw scrubbed(e, secrets.filter { it.isNotEmpty() }, minLength)
    }
}

// MARK: - Push devices: the calls

/**
 * `gate.devices`: the signed-in end user's own push devices.
 *
 * Every call sends the end user's access token as the bearer. A project member's token, an extension's token and a
 * service token are refused with 403 `K9O_TRUST_ZONE_VIOLATION` ([GateError.Unknown]). A device id that is unknown or
 * belongs to someone else is 404 `K9O_MESSAGING_DEVICE_NOT_FOUND`.
 *
 * What the SDK checks before it sends: `app`, `platform`, `service`, `token` and `environment` against the rules the
 * gateway applies, and every path segment. A refusal is a [K9OGateConfigException] with code `K9O_INVALID_FIELD_VALUE` and
 * `context` of `{field, reason}`; nothing is sent, and it never carries the token. No error these calls throw carries the
 * push token or the bearer token, whatever a server sent back.
 *
 * The routes answer only at the project's home region. From another region the gateway answers `308` with the home
 * region's host; the client follows that once, to the same organization's regional gateway host over https for the same
 * path, and sends the request there. Any other redirect is refused with [GateError.Network] code `K9O_REDIRECT_REFUSED`.
 *
 * Over a limit the gateway answers 429 ([GateError.RateLimited], `context["reason"]` `push_device_calls`: 30 registrations
 * and refreshes an hour for each end user). A device not refreshed in 90 days is removed, and the 11th device of one app
 * replaces the oldest.
 */
class GateDevices internal constructor(private val client: GateAuthClient) {
    private fun root(): String = devicePathSegment(client.projectSlug, "projectSlug", PROJECT_SLUG_MAX)

    /**
     * Register this device for push, or find it again: a token already registered for the same app, platform and service
     * answers the existing record. A token already held by another end user moves to the caller.
     *
     * Throws [K9OGateConfigException] for a value the gateway would refuse; [GateError.Unknown] with code
     * `K9O_MESSAGING_PUSH_PAYLOAD_INVALID` (422, `context` of `{field, reason}`), `K9O_USER_FIELD_DEK_SUBJECT_ERASED` (410,
     * the end user was erased), `K9O_KEY_SERVICE_UNAVAILABLE` (503, retry) or `K9O_TRUST_ZONE_VIOLATION` (403, not an end
     * user's token); [GateError.RateLimited] (429).
     *
     * Mirrors: `POST /@<projectSlug>/messaging/devices`
     */
    suspend fun register(input: RegisterDeviceInput, bearerToken: String): Device {
        val body = checkRegistration(input)
        val project = root()
        return guarded(listOf(input.token, bearerToken)) {
            client.deviceCall<Device>("POST", project, "devices", body, bearerToken, Device::class.java)
        }
    }

    /**
     * Give a registered device its new token (the OS rotated it). The record, its id and its app stay; the refresh time
     * moves. Errors as [register], and 404 `K9O_MESSAGING_DEVICE_NOT_FOUND` for an unknown device or another end user's.
     *
     * Mirrors: `PUT /@<projectSlug>/messaging/devices/<deviceId>`
     */
    suspend fun refresh(deviceId: String, input: RefreshDeviceInput, bearerToken: String): Device {
        val id = devicePathSegment(deviceId, "deviceId", DEVICE_ID_MAX)
        val body = checkRefresh(input)
        val project = root()
        return guarded(listOf(input.token, bearerToken)) {
            client.deviceCall<Device>("PUT", project, "devices/$id", body, bearerToken, Device::class.java)
        }
    }

    /**
     * Remove a device, for example at sign-out. 404 `K9O_MESSAGING_DEVICE_NOT_FOUND` for an unknown device or another end
     * user's.
     *
     * Mirrors: `DELETE /@<projectSlug>/messaging/devices/<deviceId>`
     */
    suspend fun remove(deviceId: String, bearerToken: String): RemoveDeviceResult {
        val id = devicePathSegment(deviceId, "deviceId", DEVICE_ID_MAX)
        val project = root()
        return guarded(listOf(bearerToken)) {
            client.deviceCall<RemoveDeviceResult>("DELETE", project, "devices/$id", null, bearerToken, RemoveDeviceResult::class.java)
        }
    }

    /**
     * The caller's own devices. Never carries a token.
     *
     * Mirrors: `GET /@<projectSlug>/messaging/devices`
     */
    suspend fun list(bearerToken: String): List<Device> {
        val project = root()
        return guarded(listOf(bearerToken)) {
            client.deviceCall<Array<Device>>("GET", project, "devices", null, bearerToken, Array<Device>::class.java).toList()
        }
    }
}
