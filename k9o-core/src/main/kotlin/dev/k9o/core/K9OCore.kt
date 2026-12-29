package dev.k9o.core

import com.google.gson.JsonArray
import com.google.gson.JsonObject

/**
 * Kilimanjaro project-plane core client.
 *
 * @param baseUrl e.g. `https://acme.api.k9o.dev`; optional when [orgSlug] is given. A region-free org address is resolved
 *   once to the org's regional address (`https://acme.api-de01.k9o.dev`) with a credential-free probe, and every request
 *   goes there. A full org address or a custom domain is used as given.
 * @param projectSlug the project the client is bound to; operations needing one refuse client-side without it
 * @param accessToken static Bearer token; wins over [tokenProvider]
 * @param tokenProvider called per request when no static [accessToken] is set
 * @param transport injectable HTTP transport (defaults to OkHttp). The SDK applies the redirect policy around it: each
 *   request reaches it with [HttpRequest.followRedirects] false, and it must send that request once and hand a 3xx back
 *   as the answer. One that follows a redirect itself has already sent the request, `authorization` header and body
 *   included, to the redirect target, and the SDK cannot tell.
 * @param readTimeoutMillis read timeout of the default transport, 60000 by default; ignored when [transport] is given.
 *   Server-sent-event streams have no total read timeout.
 * @param orgSlug your organization's slug. With no [baseUrl] the client uses `https://<orgSlug>.api.k9o.dev`; with the
 *   platform host `https://api.k9o.dev` it adds the slug to the host. Any other [baseUrl] is used as given. With neither
 *   [baseUrl] nor [orgSlug], construction throws `K9O_INVALID_BASE_URL`.
 * @param allowInsecureHttp opt in to a plain `http://` base URL on a host that is not loopback (`localhost`, `127.0.0.1`,
 *   `[::1]`, `*.localhost`); without it construction throws `K9O_INVALID_BASE_URL`. Credentials and tokens then travel
 *   unencrypted, and one warning per process per host names the host. Null reads the environment variable
 *   `K9O_ALLOW_INSECURE_HTTP` (`1` or `true`); an explicit value, true or false, wins over it. Never stored.
 */
class K9OCore(
    baseUrl: String? = null,
    projectSlug: String? = null,
    accessToken: String? = null,
    tokenProvider: (suspend () -> String?)? = null,
    transport: HttpTransport? = null,
    readTimeoutMillis: Long = OkHttpTransport.DEFAULT_READ_TIMEOUT_MILLIS,
    orgSlug: String? = null,
    allowInsecureHttp: Boolean? = null,
) {
    private val http = HttpCore(
        resolveBaseUrl(baseUrl, orgSlug).also { InsecureHttp.checkBaseUrlTransport(it, allowInsecureHttp) },
        projectSlug, accessToken, tokenProvider,
        // A transport of yours never decides a redirect: the SDK sends through it one hop at a time and follows or
        // refuses each redirect itself. An [OkHttpTransport] already does that around its own client.
        when (transport) {
            null -> OkHttpTransport(readTimeoutMillis, allowInsecureHttp)
            is OkHttpTransport -> transport
            else -> CallerTransport(transport, InsecureHttp.resolveOptIn(allowInsecureHttp))
        },
    )

    val ai: Ai = Ai(http)

    /** Calls to an installed extension's own routes: `extensions.get(slug, ::Binding)`. */
    val extensions: Extensions = Extensions(http)

    /** Buckets and objects. */
    val storage: Storage = Storage(http)

    /** User data streams (publish, replay, subscribe). */
    val streams: Streams = Streams(http)

    /** Realtime change feed: [Realtime.subscribe] tails a topic, [Realtime.replay] reads its ledger. */
    val realtime: Realtime = Realtime(http)

    /** Embedding collections: [Vectors.nearest] searches with a vector in the request body, [Vectors.upsert] stores rows. */
    val vectors: Vectors = Vectors(http)

    /** Declared columns on a collection: [Metadata.filter], [Metadata.set], [Metadata.search], `vectors.nearest` and `index`. */
    val metadata: Metadata = Metadata(http)

    /**
     * Hosted classification with a signed receipt: [Rampart.classify], [Rampart.jwks] and [Rampart.verifyReceipt].
     * Advisory: it blocks nothing. Moat, the local prompt pin, is the separate [Moat] class and needs no client.
     */
    val rampart: Rampart = Rampart(http)

    private val querier = Querier(http)

    /** Start a data call on one collection: `from("posts").select().eq("status", "open").execute()`. */
    fun from(collection: String): FromBuilder = FromBuilder(http, collection)

    /**
     * `POST /@<projectSlug>/query` with no parameters. Read-only: one SELECT statement per call; writes are refused
     * with `K9O_RAW_SQL_READ_ONLY` (mutate through [from]). Row-level security applies. At most 100000 characters of
     * SQL and 1000 parameters; the caller needs the project-editor role. `data` is the list of rows.
     *
     * [limit] caps the rows (1 to 10000, gateway default 1000) and [timeoutSeconds] is the statement timeout (gateway
     * default 60; the maximum is set by the deployment); each is sent only when set, and out of range throws
     * `K9O_INVALID_FIELD_VALUE`. Read the outcome from the envelope: [Envelope.limit], [Envelope.truncated] and
     * [Envelope.truncatedBy] (`"rows"` or `"bytes"`, null when not truncated). A statement that outruns its timeout
     * throws a [KError] coded `K9O_QUERY_TIMEOUT` with `timeoutSeconds` in its context.
     */
    suspend fun query(sql: String, limit: Int? = null, timeoutSeconds: Int? = null): Envelope<List<JsonObject>> =
        querier.query(sql, null, null, limit, timeoutSeconds)

    /** Positional parameters, bound to `$1, $2, ...`; the SQL is sent as written. Values: String, Number, Boolean or null. */
    suspend fun query(
        sql: String,
        params: List<Any?>,
        limit: Int? = null,
        timeoutSeconds: Int? = null,
    ): Envelope<List<JsonObject>> = querier.query(sql, params, null, limit, timeoutSeconds)

    /**
     * Named parameters: `:name` placeholders in the SQL are rewritten to `$n` here and the values become the
     * positional list. A placeholder with no key throws `K9O_INVALID_FIELD_VALUE` before any request.
     */
    suspend fun query(
        sql: String,
        params: Map<String, Any?>,
        limit: Int? = null,
        timeoutSeconds: Int? = null,
    ): Envelope<List<JsonObject>> = querier.query(sql, null, params, limit, timeoutSeconds)

    /**
     * Full-text search over one text column of [collection], best matches first. Sugar over
     * `from(collection).select().textSearch(column, q, language, type)`; [limit] and [cursor] page the result.
     */
    suspend fun search(
        collection: String,
        column: String,
        q: String,
        language: String? = null,
        type: TextSearchType? = null,
        limit: Int? = null,
        cursor: String? = null,
    ): Envelope<List<JsonObject>> = querier.search(collection, column, q, language, type, limit, cursor)
}

/** Result of [Ai.embed]: one vector per input string, in input order. */
data class EmbedResult(val embeddings: List<List<Double>>, val model: String, val dimensions: Int)

/** Token counts the model server reported for an inference call. */
data class InferenceUsage(val promptTokens: Int, val completionTokens: Int, val totalTokens: Int)

/** Result of [Ai.generate]; [content] is the generated text. */
data class InferenceResult(
    val modelId: String,
    val content: String,
    val finishReason: String?,
    val usage: InferenceUsage,
    val usageType: String?,
)

class Ai internal constructor(private val http: HttpCore) {
    /**
     * `POST /@<projectSlug>/ai/embeddings` — embed one string or a list of strings.
     *
     * The gateway refuses an end user's token; this is callable with a project member's or an
     * extension's token only. The input is sent exactly as given (the server owns bounds) and is
     * never included in an error. [model] is omitted from the request when null.
     *
     * Throws [KError] `K9O_MISSING_PROJECT_CONTEXT` (before any request) if no projectSlug is bound.
     */
    suspend fun embed(input: String, model: String? = null): Envelope<EmbedResult> =
        send(model) { it.addProperty("input", input) }

    suspend fun embed(input: List<String>, model: String? = null): Envelope<EmbedResult> =
        send(model) { o -> o.add("input", JsonArray().also { a -> input.forEach(a::add) }) }

    /**
     * `POST /@<projectSlug>/ai/generate` — run one inference call.
     *
     * [model] is optional: when null the org's default LLM is used, and the gateway answers 400
     * `K9O_INVALID_FIELD_VALUE` if the org has none. [maxTokens] (1 to 32000) and
     * [temperature] (0 to 2) and [usageType] (a free-form label recorded with the call) are sent flat in the body; every null field is omitted. Callable with a
     * project author's or admin's token or an extension's token. A model that needs your own provider key answers 400
     * `K9O_INVALID_FIELD_VALUE` with context reason `tenant_key_only`. The prompt is never included in an error.
     *
     * Throws [KError] `K9O_MISSING_PROJECT_CONTEXT` (before any request) if no projectSlug is bound.
     */
    suspend fun generate(
        prompt: String,
        model: String? = null,
        maxTokens: Int? = null,
        temperature: Double? = null,
        usageType: String? = null,
    ): Envelope<InferenceResult> {
        val slug = requireSlug()
        val body = JsonObject()
        body.addProperty("prompt", prompt)
        if (model != null) body.addProperty("model", model)
        if (maxTokens != null) body.addProperty("max_tokens", maxTokens)
        if (temperature != null) body.addProperty("temperature", temperature)
        if (usageType != null) body.addProperty("usage_type", usageType)
        val env = http.post("/@$slug/ai/generate", body)
        val d = env.data
        val u = d.getAsJsonObject("usage")
        fun str(k: String) = d.get(k)?.takeIf { !it.isJsonNull }?.asString
        return Envelope(
            InferenceResult(
                d.get("model_id").asString,
                d.get("content").asString,
                str("finish_reason"),
                InferenceUsage(u.get("prompt_tokens").asInt, u.get("completion_tokens").asInt, u.get("total_tokens").asInt),
                str("usage_type"),
            ),
            env.meta,
        )
    }

    private fun requireSlug(): String {
        val slug = http.projectSlug
        if (slug.isNullOrEmpty()) {
            throw KError(
                code = "K9O_MISSING_PROJECT_CONTEXT",
                message = "ai operations require projectSlug bound on the client",
                recommendation = "Construct K9OCore with projectSlug.",
            )
        }
        return slug
    }

    private suspend fun send(model: String?, setInput: (JsonObject) -> Unit): Envelope<EmbedResult> {
        val slug = http.projectSlug
        if (slug.isNullOrEmpty()) {
            throw KError(
                code = "K9O_MISSING_PROJECT_CONTEXT",
                message = "ai operations require projectSlug bound on the client",
                recommendation = "Construct K9OCore with projectSlug.",
            )
        }
        val body = JsonObject()
        if (model != null) body.addProperty("model", model)
        setInput(body)
        val env = http.post("/@$slug/ai/embeddings", body)
        val d = env.data
        val vectors = d.getAsJsonArray("embeddings").map { v -> v.asJsonArray.map { it.asDouble } }
        return Envelope(
            EmbedResult(vectors, d.get("model").asString, d.get("dimensions").asInt),
            env.meta,
        )
    }
}
