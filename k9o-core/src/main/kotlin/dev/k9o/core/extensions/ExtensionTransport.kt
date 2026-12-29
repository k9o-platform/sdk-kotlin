package dev.k9o.core.extensions

/**
 * What a generated extension handle talks to. The handle holds no credential and sends nothing itself; the transport
 * `k9o.extensions.get(slug, ...)` supplies sends through the client's own configuration.
 */
interface ExtensionTransport {
    /**
     * Call one route. [pathParams] maps each placeholder name to the caller's value; [query] holds the query parameters
     * (a null value is left out, a list is sent as a repeated parameter); [body] is a JSON-able value, a `ByteArray` for
     * a "bytes" route, or null for none. Returns the extension's own body: a Gson `JsonElement` for JSON, a `String`
     * for a `text` answer, a `ByteArray` for anything else, or null for 204.
     */
    suspend fun send(operation: ExtensionOperation, pathParams: Map<String, String>, query: Map<String, Any?>, body: Any?): Any?
}
