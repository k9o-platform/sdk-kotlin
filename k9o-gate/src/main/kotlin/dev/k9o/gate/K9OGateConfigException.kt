package dev.k9o.gate

/**
 * Thrown when the client is configured wrongly: no `orgBaseUrl` and no `orgSlug` (`K9O_INVALID_BASE_URL`, context
 * `{field: "baseUrl"}`), or an `orgSlug` that is not a valid slug (`K9O_INVALID_FIELD_VALUE`, context
 * `{field: "orgSlug", slug}`), or an `errors` value that is not `"full"` or `"redacted"` (`K9O_INVALID_FIELD_VALUE`,
 * context `{field: "errors", value}`), or a plain `http://` base URL on a host that is not loopback without the opt-in
 * (`K9O_INVALID_BASE_URL`, context `{host}`, [recommendation] names the opt-in), or a push-device value the gateway would refuse (`K9O_INVALID_FIELD_VALUE`, context `{field, reason}`, see [GateDevices]; never the token). It extends [IllegalArgumentException], so code that catches that type keeps working.
 */
class K9OGateConfigException(
    val code: String,
    message: String,
    val context: Map<String, Any?> = emptyMap(),
    /** Next step, for a refused plain-http base URL: names the opt-in. Null otherwise. */
    val recommendation: String? = null,
) : IllegalArgumentException(message) {
    override fun toString(): String = "K9OGateConfigException($code): $message"
}
