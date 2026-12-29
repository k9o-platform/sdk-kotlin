package dev.k9o.core

import com.google.gson.JsonParser
import dev.k9o.core.extensions.ExtensionOperation
import dev.k9o.core.extensions.ExtensionTransport
import dev.k9o.core.extensions.generated.GeneratedExtensions

private val EXTENSION_SLUG = Regex("[a-z0-9-]+")
private val PLACEHOLDER = Regex("\\{([A-Za-z][A-Za-z0-9_]*)\\}")
private val ROUTE_METHODS = setOf("GET", "POST", "PUT", "PATCH", "DELETE")

/**
 * Calls to an extension's own routes: `k9o.extensions`. `get(slug, ::Binding).<group>.<verb>(...)` calls one declared
 * route, sent as `<METHOD> /@<projectSlug>/extensions/<slug>/api<path>`.
 */
class Extensions internal constructor(private val http: HttpCore) {
    /** The runs of calls that took longer than a request may: `get`, `wait`, `cancel`, by slug and run id. */
    val runs: ExtensionRuns = ExtensionRuns(http)

    /**
     * The handle for one extension: `get("paperless", ::Paperless).forms.get("frm_1")`. [binding] is the constructor of
     * the extension's generated class (`dev.k9o.core.extensions.generated`). A route goes through this client's own
     * origin and token and answers with the extension's own body, not the gateway envelope. A non-2xx answer throws the
     * gateway's [KError], every redirect is refused (`K9O_REDIRECT_REFUSED`) and no call is sent twice. Nothing is sent
     * until a method is called. A call that takes longer than a request may goes on as a run, and the method waits for
     * its answer; when the platform kept no copy of it, the method returns the [ExtensionRun].
     *
     * Throws [KError] `K9O_INVALID_FIELD_VALUE` for a slug that is not a plain slug, `K9O_MISSING_PROJECT_CONTEXT` with
     * no project bound, and `K9O_EXTENSION_BINDING_UNAVAILABLE` for an extension this version has no generated binding
     * for.
     */
    fun <T> get(slug: String, binding: (ExtensionTransport) -> T): T = get(slug, ExtensionCallOptions(), binding)

    /** As [get], with how the handle's calls wait and repeat: `get("paperless", ExtensionCallOptions(...), ::Paperless)`. */
    fun <T> get(slug: String, options: ExtensionCallOptions, binding: (ExtensionTransport) -> T): T {
        // Lower-case letters, digits and hyphens: no dot, slash, percent or empty value can move the route.
        if (!EXTENSION_SLUG.matches(slug)) {
            throw invalid("the extension slug must be lower-case letters, digits and hyphens", "slug", "grammar")
        }
        val project = http.projectSlug
        if (project.isNullOrEmpty()) {
            throw KError(
                code = "K9O_MISSING_PROJECT_CONTEXT",
                message = "extensions operations require projectSlug bound on the client",
                recommendation = "Construct K9OCore with projectSlug.",
            )
        }
        if (!EXTENSION_SLUG.matches(project)) {
            throw invalid("the client's projectSlug must be lower-case letters, digits and hyphens", "projectSlug", "grammar")
        }
        val operations = GeneratedExtensions.OPERATION_TABLES[slug] ?: throw KError(
            code = "K9O_EXTENSION_BINDING_UNAVAILABLE",
            message = "this version of dev.k9o:core-kotlin has no generated binding for the extension \"$slug\"",
            recommendation = "Use a newer dev.k9o:core-kotlin, or call the extension's routes directly.",
        )
        return binding(ExtensionCalls(http, "/@$project/extensions/$slug/api", slug, operations, project, options))
    }
}

/** Turns a generated table entry into one request under [mount], on the client's own origin. */
private class ExtensionCalls(
    private val http: HttpCore,
    private val mount: String,
    private val slug: String,
    private val operations: Map<String, ExtensionOperation>,
    private val project: String,
    private val options: ExtensionCallOptions,
) : ExtensionTransport {
    override suspend fun send(
        operation: ExtensionOperation,
        pathParams: Map<String, String>,
        query: Map<String, Any?>,
        body: Any?,
    ): Any? {
        // Only an entry of this extension's own table: a handle paired with another slug sends nothing.
        if (operations.values.none { it === operation }) throw internalError("the operation is not one of the extension \"$slug\"")
        val name = "${operation.method} ${operation.path}"
        if (operation.method !in ROUTE_METHODS || !operation.path.startsWith("/")) {
            throw internalError("$name: the operation table holds an entry that does not match its path")
        }
        for (k in pathParams.keys) {
            if (k !in operation.pathParams) throw invalid("$name: unexpected argument $k", k, "unknown")
        }
        val path = PLACEHOLDER.replace(operation.path) { m ->
            val p = m.groupValues[1]
            if (p !in operation.pathParams) throw internalError("$name: the table uses {$p} without declaring it")
            segment(name, p, pathParams[p])
        }
        // A value is encoded, so a brace here is a placeholder nothing filled: it is never sent as it stands.
        if ('{' in path || '}' in path) throw internalError("$name: the path holds a placeholder that was not filled")
        var bytes: ByteArray? = null
        var contentType: String? = null
        if (operation.body == null) {
            if (body != null) throw invalid("$name: this route takes no body", "body", "unexpected")
        } else if (operation.body == "bytes") {
            bytes = body as? ByteArray ?: throw invalid("$name: body must be a ByteArray", "body", "type")
            contentType = "application/octet-stream"
        } else if (body != null) {
            bytes = http.encodeJson(body)
            contentType = "application/json"
        }
        val pairs = queryPairs(name, query)
        // A call that may write carries one key, so the platform knows a repeat of it. A read is safe to repeat.
        val key = if (operation.method == "GET") null else callKey(options)
        val headers = callHeaders(options, key)
        val first = try {
            http.exchange(operation.method, mount + path, pairs, bytes, contentType, headers)
        } catch (e: KError) {
            // The answer was lost: the error names the call's key. The call is not sent again.
            if (key == null || e.status != null || e.code != "K9O_UPSTREAM_UNAVAILABLE") throw e
            throw KError(e.code, e.message ?: "", e.context + ("idempotencyKey" to key), e.recommendation, null, e.requestId, e.cause, e.retryAfterSec)
        }
        val run = platformRun(first) ?: return http.answerBody(first)
        val read = followRun(http, project, slug, run, options)
        val answer = read.answer ?: return read.run
        return http.answerBody(answer.at(first.url))
    }

    /** One path segment. A URL parser collapses "." and ".." (also as %2e), which would reach another route. */
    private fun segment(name: String, field: String, v: String?): String {
        if (v.isNullOrEmpty()) throw invalid("$name: $field must be a non-empty string", field, "required")
        val dots = v.replace("%2e", ".", ignoreCase = true)
        if (dots == "." || dots == "..") throw invalid("$name: $field must not be a dot segment", field, "dot_segment")
        // An unpaired surrogate has no UTF-8 form; encoding it would send "?" instead.
        if (!Charsets.UTF_8.newEncoder().canEncode(v)) throw invalid("$name: $field is not valid text", field, "type")
        return encodeSegment(v)
    }

    private fun queryPairs(name: String, query: Map<String, Any?>): List<Pair<String, String>> {
        val out = ArrayList<Pair<String, String>>()
        for ((k, v) in query) {
            val values: Iterable<Any?> = when (v) {
                is Iterable<*> -> v
                is Array<*> -> v.asList()
                else -> listOf(v)
            }
            for (item in values) {
                if (item == null) continue
                if (item !is String && item !is Number && item !is Boolean) {
                    throw invalid("$name: a query value must be a string, a number, a boolean or a list of them", "query", "type")
                }
                out.add(k to item.toString())
            }
        }
        return out
    }
}

private fun invalid(message: String, field: String, reason: String) =
    KError(code = "K9O_INVALID_FIELD_VALUE", message = message, context = mapOf("field" to field, "reason" to reason))

private fun internalError(message: String) = KError(code = "K9O_INTERNAL_ERROR", message = message)

/** The extension's own body: JSON (strictly read), the text of a `text` answer, else the bytes; null for 204. */
internal fun extensionBody(status: Int, contentType: String, bytes: ByteArray, url: String, requestId: String?): Any? {
    if (status == 204) return null
    val type = contentType.lowercase()
    if (type.contains("json")) {
        val text = bytes.toString(Charsets.UTF_8)
        return try {
            StrictJson.parse(text)
            JsonParser.parseString(text)
        } catch (e: IllegalArgumentException) {
            // The cause is left out: it can quote the answer.
            throw KError(
                code = "K9O_INTERNAL_ERROR",
                message = "The answer from ${loggedUrl(url)} says it is JSON and is not",
                context = mapOf("url" to loggedUrl(url), "status" to status),
                status = status,
                requestId = requestId,
            )
        }
    }
    return if (type.startsWith("text/")) bytes.toString(Charsets.UTF_8) else bytes
}
