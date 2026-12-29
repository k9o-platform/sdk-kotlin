package dev.k9o.core

import com.google.gson.Gson
import com.google.gson.GsonBuilder
import com.google.gson.JsonElement
import com.google.gson.JsonNull
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody

/** One part of a multipart/form-data body: a text field, or a file when [filename] is set. */
class FormPart(
    val name: String,
    val bytes: ByteArray,
    val filename: String? = null,
    val contentType: String? = null,
)

/**
 * A request handed to the transport. When [parts] is set the body is multipart/form-data built from the parts
 * ([body] is null); otherwise [body] is JSON text, or null for no body.
 */
class HttpRequest(
    val method: String,
    val url: String,
    val headers: Map<String, String>,
    val body: String?,
    val parts: List<FormPart>? = null,
    /** True for the fetch of a verification key set: the transport ignores the plain-http opt-in and follows no redirect to http or to another origin. */
    val strict: Boolean = false,
    /** A body of raw bytes, sent unchanged with the `content-type` in [headers]; set only for extension routes. */
    val bytes: ByteArray? = null,
    /**
     * False: the transport must send the request once and return a 3xx answer as it is, and should fill
     * [HttpResponse.bytes]. A transport you pass always gets false: the client follows or refuses each redirect itself
     * (an extension route refuses every 3xx). Only [OkHttpTransport], the default, gets true and follows under the policy.
     */
    val followRedirects: Boolean = true,
    /**
     * True for a presigned read ([InsecureHttp.isPresignedReadPath]): its one redirect to another origin is followed as
     * a GET with no body and only the allow-listed headers. On every other request a redirect to another origin is
     * refused with `K9O_REDIRECT_REFUSED` (`cross_origin`). The client applies this around a transport you pass.
     */
    val presignedRead: Boolean = false,
)

/**
 * A raw response from the transport. [bytes] is the body unchanged, filled when [HttpRequest.followRedirects] is false.
 * [finalUrl] is optional: the URL the answer came from. Set it when your HTTP library says so; an answer for another
 * origin than the one asked is then refused. Without it the SDK cannot check where an answer came from.
 */
class HttpResponse(
    val status: Int,
    val body: String,
    val headers: Map<String, String> = emptyMap(),
    val bytes: ByteArray? = null,
    val finalUrl: String? = null,
)

/** A response whose body is read incrementally (server-sent events). Close it to release the connection. */
class HttpStreamResponse(
    val status: Int,
    val reader: java.io.Reader,
    val headers: Map<String, String> = emptyMap(),
    val finalUrl: String? = null,
) : java.io.Closeable {
    override fun close() = reader.close()
}

/**
 * Runs [block], which reads this response, on [Dispatchers.IO] and closes the response there when the block ends. Closing
 * is network work too. When the caller is cancelled the response is closed at once, which ends a read that is waiting.
 */
internal suspend fun HttpStreamResponse.reading(block: suspend () -> Unit) {
    try {
        withContext(Dispatchers.IO) {
            val closer = launch(start = CoroutineStart.UNDISPATCHED) {
                try {
                    awaitCancellation()
                } finally {
                    runCatching { close() }
                }
            }
            try {
                block()
            } finally {
                closer.cancel()
            }
        }
    } finally {
        // The block may never have started.
        withContext(NonCancellable + Dispatchers.IO) { runCatching { close() } }
    }
}

/**
 * Injectable transport. Throw any exception to signal a network failure. A transport you pass must not follow redirects:
 * the client hands it every request with [HttpRequest.followRedirects] false and applies the redirect policy itself.
 */
fun interface HttpTransport {
    suspend fun send(request: HttpRequest): HttpResponse

    /**
     * Open a response to read incrementally. The default delivers the whole [send] body as one readable text, which
     * is enough for fixed responses; [OkHttpTransport] overrides it to read from the live connection.
     */
    suspend fun stream(request: HttpRequest): HttpStreamResponse {
        val r = send(request)
        return HttpStreamResponse(r.status, java.io.StringReader(r.body), r.headers, r.finalUrl)
    }

    /**
     * Credential-free `HEAD` to [url] WITHOUT following redirects, used once per client to learn the regional host of a
     * region-free address. Returns the `Location` of a `308` answer, else null. The default returns null (no probe), so a
     * transport that does not override it keeps sending to the configured address. Throw to signal a network failure,
     * a 429 or a 5xx (not cached; the next call probes again).
     */
    suspend fun probe(url: String): String? = null
}

/** A transport error's text, with the query of any URL it quotes removed. */
internal fun transportText(e: Throwable): String = (e.message ?: "").replace(Regex("\\?[^\\s\"<>`]+"), "")

/**
 * What an SDK error keeps of a transport failure: the class name and the stripped message. Never the error itself, whose
 * message, fields or own causes can hold the request URL with its query.
 */
internal class TransportFailure(e: Throwable) : java.io.IOException("${e.javaClass.name}: ${transportText(e)}") {
    override fun toString(): String = message!!
}

/** Default OkHttp-backed transport. [readTimeoutMillis] (default 60 s) bounds each read of a response; streams are exempt. */
class OkHttpTransport(internal val client: OkHttpClient, allowInsecureHttp: Boolean? = null) : HttpTransport {
    constructor(readTimeoutMillis: Long = DEFAULT_READ_TIMEOUT_MILLIS, allowInsecureHttp: Boolean? = null) : this(
        OkHttpClient.Builder().readTimeout(readTimeoutMillis, java.util.concurrent.TimeUnit.MILLISECONDS)
            .followRedirects(false).followSslRedirects(false).build(),
        allowInsecureHttp,
    )

    /** The plain-http opt-in, resolved once; see [InsecureHttp]. Redirects follow its policy, never OkHttp's own. */
    private val optIn: Boolean = InsecureHttp.resolveOptIn(allowInsecureHttp)

    companion object {
        /** Default read timeout for a request/response call. */
        const val DEFAULT_READ_TIMEOUT_MILLIS: Long = 60_000
    }

    // On Dispatchers.IO: Android refuses network work on the main thread, which is where an app often calls from.
    override suspend fun send(request: HttpRequest): HttpResponse = withContext(Dispatchers.IO) {
        if (!request.followRedirects) {
            InsecureHttp.executeOnce(client, build(request)).use { r ->
                HttpResponse(r.code, "", flatten(r.headers), r.body?.bytes() ?: ByteArray(0))
            }
        } else {
            InsecureHttp.execute(client, build(request), optIn, request.strict, request.presignedRead).use { r ->
                HttpResponse(r.code, r.body?.string() ?: "", flatten(r.headers))
            }
        }
    }

    override suspend fun probe(url: String): String? = withContext(Dispatchers.IO) {
        // Without the caller's interceptors, cookies and authenticator: none of them may add a credential here.
        val c = client.newBuilder().followRedirects(false).followSslRedirects(false)
            .cookieJar(okhttp3.CookieJar.NO_COOKIES).authenticator(okhttp3.Authenticator.NONE).apply {
                interceptors().clear()
                networkInterceptors().clear()
            }.build()
        val req = Request.Builder().url(url).head().header("accept", "*/*").build()
        c.newCall(req).execute().use { r ->
            if (r.code == 429 || r.code >= 500) throw java.io.IOException("the region lookup answered ${r.code}")
            if (r.code == 308) r.header("location") else null
        }
    }

    override suspend fun stream(request: HttpRequest): HttpStreamResponse = withContext(Dispatchers.IO) {
        // A live feed idles between events, so the read timeout is lifted for this call.
        val live = client.newBuilder().readTimeout(0, java.util.concurrent.TimeUnit.MILLISECONDS).build()
        var call: okhttp3.Call? = null
        val r = InsecureHttp.execute(live, build(request), optIn, request.strict, request.presignedRead) { call = it }
        val body = r.body
        HttpStreamResponse(
            r.code,
            object : java.io.InputStreamReader(body?.byteStream() ?: java.io.ByteArrayInputStream(ByteArray(0)), Charsets.UTF_8) {
                override fun close() {
                    // First, so that a read waiting for the next event ends: it holds the lock the lines below need.
                    call?.cancel()
                    super.close()
                    r.close()
                }
            },
            flatten(r.headers),
        )
    }

    private fun flatten(h: okhttp3.Headers): Map<String, String> {
        val m = linkedMapOf<String, String>()
        for (i in 0 until h.size) m[h.name(i).lowercase()] = h.value(i)
        return m
    }

    private fun build(request: HttpRequest): Request {
        val b = Request.Builder().url(request.url)
        request.headers.forEach { (k, v) -> b.header(k, v) }
        val body: RequestBody? = when {
            request.parts != null -> MultipartBody.Builder().setType(MultipartBody.FORM).also { m ->
                for (p in request.parts) {
                    val type = p.contentType?.toMediaTypeOrNull()
                    if (p.filename != null) m.addFormDataPart(p.name, p.filename, p.bytes.toRequestBody(type))
                    else m.addFormDataPart(p.name, null, p.bytes.toRequestBody(type))
                }
            }.build()
            request.bytes != null -> request.bytes.toRequestBody(request.headers["content-type"]?.toMediaTypeOrNull())
            request.body != null -> request.body.toRequestBody("application/json".toMediaType())
            request.method in setOf("POST", "PUT", "PATCH") -> ByteArray(0).toRequestBody()
            else -> null
        }
        return b.method(request.method, body).build()
    }
}

/** Successful `{ data, meta }` envelope; `meta` is empty when absent. */
data class Envelope<T>(val data: T, val meta: Map<String, Any?>)

/** On a raw-SQL query result: the row cap that applied; null on other responses. */
val Envelope<*>.limit: Int? get() = (meta["limit"] as? Number)?.toInt()

/** On a raw-SQL query result: whether the result was cut short. False elsewhere. */
val Envelope<*>.truncated: Boolean get() = meta["truncated"] == true

/** On a truncated raw-SQL result: `"rows"` or `"bytes"`; null when not truncated. */
val Envelope<*>.truncatedBy: String? get() = meta["truncated_by"] as? String

/** An answer to an extension call: as it came, or as a run finished with it. */
internal class Answer(val status: Int, val headers: Map<String, String>, val bytes: ByteArray, val url: String) {
    fun header(name: String): String? = headers.entries.firstOrNull { it.key.equals(name, ignoreCase = true) }?.value

    fun at(url: String) = Answer(status, headers, bytes, url)
}

internal class HttpCore(
    private val configuredUrl: String,
    val projectSlug: String?,
    private val accessToken: String?,
    private val tokenProvider: (suspend () -> String?)?,
    private val transport: HttpTransport,
) {
    private val gson = GsonBuilder().serializeNulls().create()
    private val originLock = Mutex()
    @Volatile private var origin: String? = null

    /**
     * The origin requests go to. A region-free org address (`<org>.api.<rest>` / `<org>.api-staging.<rest>`) refuses
     * credentials, so one credential-free probe learns the regional address and it is cached for the client's life; any
     * other address (regional, localhost, IP, internal) is used as given. A network failure is not cached.
     */
    private suspend fun resolveOrigin(): String {
        origin?.let { return it }
        return originLock.withLock {
            origin?.let { return@withLock it }
            val host = try { java.net.URI(configuredUrl).host } catch (e: Exception) { null }
            val parsed = host?.let { parseApiHost(it) }
            if (parsed == null || parsed.orgSlug == null || parsed.region != null) {
                origin = configuredUrl
                return@withLock configuredUrl
            }
            val learned = try {
                val loc = transport.probe("$configuredUrl/")
                loc?.let { regionalOriginFrom(host, it, configuredUrl) }
            } catch (e: Exception) {
                if (e is kotlin.coroutines.cancellation.CancellationException) throw e
                return@withLock origin ?: configuredUrl
            }
            // A 421 may have named the address while the lookup ran: that answer is newer.
            origin ?: (learned ?: configuredUrl).also { origin = it }
        }
    }

    suspend fun post(path: String, body: JsonObject): Envelope<JsonObject> {
        val env = request("POST", path, body = body)
        val data = env.data.takeIf { it.isJsonObject }?.asJsonObject
            ?: throw internal("Malformed envelope from ${configuredUrl + path}: expected {data, meta}", 200)
        return Envelope(data, env.meta)
    }

    /**
     * One call. [query] values are percent-encoded here; a JSON [body] or multipart [parts] is sent as given.
     * `data` is whatever JSON the gateway returned (object, array or null); a 204 gives an empty envelope.
     */
    suspend fun request(
        method: String,
        path: String,
        query: Map<String, String> = emptyMap(),
        body: JsonElement? = null,
        parts: List<FormPart>? = null,
    ): Envelope<JsonElement> {
        var url = buildUrl(resolveOrigin(), path, query)
        val hdrs = headers(parts == null && body != null, "application/json")
        val json = body?.let { gson.toJson(it) }
        suspend fun sendTo(at: String): HttpResponse = try {
            transport.send(HttpRequest(method, at, hdrs, json, parts, presignedRead = InsecureHttp.isPresignedReadPath(path)))
        } catch (e: Exception) {
            throw network(at, e)
        }
        var response = sendTo(url)
        // The gateway's `421 K9O_WRONG_REGION`: remember the address it names and, when safe, send the call there once.
        val region = wrongRegionOrigin(url, path, response.status, response.body)
        if (region != null) {
            origin = region
            if (maySendAgain(method, hdrs.keys)) {
                url = buildUrl(region, path, query)
                response = sendTo(url)
            }
        }
        if (response.status == 204) return Envelope(JsonNull.INSTANCE, emptyMap())
        val obj = parseObject(response.body)
        if (response.status in 200..299) {
            if (obj == null || !obj.has("data")) {
                throw internal("Malformed envelope from ${loggedUrl(url)}: expected {data, meta}", response.status)
            }
            val meta = obj.get("meta")?.takeIf { it.isJsonObject }?.let { toMap(it.asJsonObject) } ?: emptyMap()
            return Envelope(obj.get("data"), meta)
        }
        throw failure(response.status, obj, response.headers)
    }

    /** A value as JSON bytes, for an extension route's body. */
    fun encodeJson(value: Any): ByteArray = try {
        gson.toJson(value).toByteArray(Charsets.UTF_8)
    } catch (e: Exception) {
        // The cause is left out: it can quote the body.
        throw KError(code = "K9O_INTERNAL_ERROR", message = "failed to marshal request body")
    }

    /**
     * One request to a route under an extension: same origin, token and project header as [request]. Sent once: every
     * 3xx is refused and nothing is retried. [extraHeaders] go on top.
     */
    suspend fun exchange(
        method: String,
        path: String,
        query: List<Pair<String, String>>,
        body: ByteArray?,
        contentType: String?,
        extraHeaders: Map<String, String>,
        accept: String = "application/json, text/*;q=0.5, */*;q=0.1",
    ): Answer {
        val qs = query.joinToString("&") { (k, v) -> "${formEncode(k)}=${formEncode(v)}" }
        checkRequestPath(path)
        val url = resolveOrigin() + path + if (qs.isEmpty()) "" else "?$qs"
        val hdrs = headers(false, accept).toMutableMap()
        if (contentType != null) hdrs["content-type"] = contentType
        hdrs.putAll(extraHeaders)
        val response = try {
            transport.send(HttpRequest(method, url, hdrs, null, bytes = body, followRedirects = false))
        } catch (e: Exception) {
            throw network(url, e)
        }
        val answer = Answer(response.status, response.headers, response.bytes ?: response.body.toByteArray(Charsets.UTF_8), url)
        if (answer.status in 300..399) throw InsecureHttp.refusedHere(answer.status, answer.header("location"), url)
        return answer
    }

    /** [exchange] with no header of its own, read as an extension's answer. */
    suspend fun passthrough(method: String, path: String, query: List<Pair<String, String>>, body: ByteArray?, contentType: String?): Any? =
        answerBody(exchange(method, path, query, body, contentType, emptyMap()))

    /** The URL a path is asked at, for errors about an answer that did not come from a request of its own. */
    suspend fun lastUrl(path: String): String = resolveOrigin() + path

    /** The error a non-2xx answer carries. */
    fun failureOf(answer: Answer): KError {
        val e = failure(answer.status, parseObject(answer.bytes.toString(Charsets.UTF_8)), answer.headers)
        val wait = answer.header("retry-after")?.trim()?.toDoubleOrNull()?.takeIf { it.isFinite() && it >= 0 }
        if (e.retryAfterSec != null || wait == null) return e
        return KError(e.code, e.message ?: "", e.context, e.recommendation, e.status, e.requestId, retryAfterSec = wait)
    }

    /** An extension's own answer: its JSON, text or bytes, or the error it carries. */
    fun answerBody(answer: Answer): Any? {
        if (answer.status !in 200..299) throw failureOf(answer)
        val requestId = answer.header("x-k9o-request-id")?.takeIf { it.isNotEmpty() }
        return extensionBody(answer.status, answer.header("content-type") ?: "", answer.bytes, answer.url, requestId)
    }

    /**
     * `GET` a public path (no project prefix) WITHOUT a credential or project header, and return the whole JSON object
     * (it is not a `{data, meta}` envelope). Used for the Rampart key feed.
     */
    suspend fun getPublicObject(path: String, strict: Boolean = false): JsonObject {
        val url = buildUrl(resolveOrigin(), path, emptyMap())
        // A key set decides which signatures are trusted: plain http off loopback is refused whatever the opt-in says.
        if (strict) InsecureHttp.checkHttpsOnly(url)
        val response = try {
            transport.send(HttpRequest("GET", url, mapOf("accept" to "application/json"), null, strict = strict))
        } catch (e: Exception) {
            throw network(url, e)
        }
        val obj = parseObject(response.body)
        if (response.status in 200..299) {
            return obj ?: throw internal("Malformed response from ${loggedUrl(url)}: expected a JSON object", response.status)
        }
        throw failure(response.status, obj, response.headers)
    }

    /** Open a server-sent-events response. Throws the gateway's [KError] on a non-2xx answer. */
    suspend fun openStream(
        path: String,
        query: Map<String, String> = emptyMap(),
        extraHeaders: Map<String, String> = emptyMap(),
    ): HttpStreamResponse {
        var url = buildUrl(resolveOrigin(), path, query)
        val hdrs = headers(false, "text/event-stream") + extraHeaders
        var followed = false
        while (true) {
            val response = try {
                transport.stream(HttpRequest("GET", url, hdrs, null, presignedRead = InsecureHttp.isPresignedReadPath(path)))
            } catch (e: Exception) {
                throw network(url, e)
            }
            if (response.status in 200..299) return response
            val text = withContext(Dispatchers.IO) {
                try {
                    response.reader.use { it.readText() }
                } catch (e: Exception) {
                    ""
                }
            }
            val region = if (followed) null else wrongRegionOrigin(url, path, response.status, text)
            if (region != null) {
                followed = true
                origin = region
                if (maySendAgain("GET", hdrs.keys)) {
                    url = buildUrl(region, path, query)
                    continue
                }
            }
            throw failure(response.status, parseObject(text), response.headers)
        }
    }

    private fun buildUrl(base: String, path: String, query: Map<String, String>): String {
        checkRequestPath(path)
        val qs = query.entries.joinToString("&") { (k, v) -> "${formEncode(k)}=${formEncode(v)}" }
        return base + path + if (qs.isEmpty()) "" else "?$qs"
    }

    private suspend fun headers(json: Boolean, accept: String): Map<String, String> {
        val headers = linkedMapOf("accept" to accept)
        if (json) headers["content-type"] = "application/json"
        if (!projectSlug.isNullOrEmpty()) headers["x-k9o-project-slug"] = projectSlug
        val token = accessToken ?: tokenProvider?.invoke()
        if (!token.isNullOrEmpty()) headers["authorization"] = "Bearer $token"
        return headers
    }

    private fun network(url: String, e: Exception): Exception {
        if (e is kotlin.coroutines.cancellation.CancellationException || e is KError) return e
        return KError(
            code = "K9O_UPSTREAM_UNAVAILABLE",
            message = "Network error reaching ${loggedUrl(url)}: ${transportText(e).ifEmpty { e.javaClass.simpleName }}",
            context = mapOf("url" to loggedUrl(url)),
            recommendation = "Check connectivity to the gateway; retry with backoff if transient.",
            cause = TransportFailure(e),
        )
    }

    private fun parseObject(text: String): JsonObject? = try {
        JsonParser.parseString(text).takeIf { it.isJsonObject }?.asJsonObject
    } catch (e: Exception) {
        null
    }

    private fun failure(status: Int, obj: JsonObject?, headers: Map<String, String> = emptyMap()): KError {
        val headerId = headers.entries.firstOrNull { it.key.equals("x-k9o-request-id", ignoreCase = true) }?.value?.takeIf { it.isNotEmpty() }
        val code = obj?.get("code")?.takeIf { it.isJsonPrimitive }?.asString
        val message = obj?.get("message")?.takeIf { it.isJsonPrimitive }?.asString
        if (obj != null && code != null && message != null) {
            val rec = obj.get("recommendation")
            var text: String? = null
            var wait: Double? = null
            if (rec != null && rec.isJsonPrimitive && rec.asJsonPrimitive.isString) {
                text = rec.asString
            } else if (rec != null && rec.isJsonObject) {
                val ro = rec.asJsonObject
                text = ro.stringField("action") ?: ro.stringField("note")
                val w = ro.get("retry_after_sec")
                if (w != null && w.isJsonPrimitive && w.asJsonPrimitive.isNumber) {
                    val d = w.asDouble
                    if (d.isFinite() && d >= 0) wait = d
                }
            }
            return KError(
                code = code,
                message = message,
                context = obj.get("context")?.takeIf { it.isJsonObject }?.let { toMap(it.asJsonObject) } ?: emptyMap(),
                recommendation = text,
                status = status,
                requestId = obj.get("request_id")?.takeIf { it.isJsonPrimitive }?.asString ?: headerId,
                retryAfterSec = wait,
            )
        }
        return internal("Upstream returned $status with non-KError body", status, headerId)
    }

    private fun JsonObject.stringField(name: String): String? =
        get(name)?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }?.asString

    private fun internal(message: String, status: Int, requestId: String? = null) =
        KError(code = "K9O_INTERNAL_ERROR", message = message, status = status, requestId = requestId)

    @Suppress("UNCHECKED_CAST")
    private fun toMap(o: JsonObject): Map<String, Any?> =
        Gson().fromJson(o, Map::class.java) as Map<String, Any?>
}

/** A URL as errors name it: never the query or the fragment, which can carry personal data or tokens. */
internal fun loggedUrl(url: String): String = url.substringBefore('?').substringBefore('#')

/** application/x-www-form-urlencoded encoding of one query component (a space becomes `+`). */
internal fun formEncode(s: String): String = java.net.URLEncoder.encode(s, "UTF-8")

/** Percent-encoding of one path segment, as JavaScript's `encodeURIComponent` does it (a space becomes `%20`). */
internal fun encodeSegment(s: String): String {
    val keep = "-_.!~*'()"
    val sb = StringBuilder()
    for (b in s.toByteArray(Charsets.UTF_8)) {
        val c = (b.toInt() and 0xff).toChar()
        if ((c in 'A'..'Z' || c in 'a'..'z' || c in '0'..'9' || c in keep) && b >= 0) sb.append(c)
        else sb.append('%').append("%02X".format(b.toInt() and 0xff))
    }
    return sb.toString()
}

/**
 * The base URL the client uses. A given [baseUrl] is used as given (trailing slashes removed), except a platform host
 * (`api.<domain>` or `api-staging.<domain>`, no org label, no region) with [orgSlug]: that becomes
 * `<scheme>://<orgSlug>.<host>`, keeping the port. Any other host (an org host, a regional host, a custom domain,
 * localhost, an IP) is used as given and [orgSlug] is ignored. With only [orgSlug] the result is
 * `https://<orgSlug>.api.k9o.dev`. With neither, `K9O_INVALID_BASE_URL`.
 */
internal fun resolveBaseUrl(baseUrl: String?, orgSlug: String?): String {
    val given = baseUrl?.trimEnd('/')?.takeIf { it.isNotBlank() }
    if (given == null) {
        if (orgSlug.isNullOrEmpty()) {
            throw KError(
                code = "K9O_INVALID_BASE_URL",
                message = "baseUrl or orgSlug is required",
                context = mapOf("field" to "baseUrl"),
                recommendation = "Pass baseUrl (for example `https://acme.api.k9o.dev`) or orgSlug.",
            )
        }
        requireOrgSlug(orgSlug)
        return "https://$orgSlug.api.k9o.dev"
    }
    if (orgSlug.isNullOrEmpty()) return given
    val uri = try { java.net.URI(given) } catch (e: Exception) { return given }
    val host = uri.host ?: return given
    val parsed = parseApiHost(host)
    if (parsed == null || parsed.orgSlug != null || parsed.region != null) return given
    requireOrgSlug(orgSlug)
    val port = if (uri.port == -1) "" else ":${uri.port}"
    return "${uri.scheme}://$orgSlug.$host$port"
}

private fun requireOrgSlug(slug: String) {
    if (!SLUG.matches(slug) || slug.endsWith("-")) {
        throw KError(
            code = "K9O_INVALID_FIELD_VALUE",
            message = "orgSlug \"$slug\" does not match required format ^[a-z][a-z0-9-]{1,62}\$ (must not end with '-')",
            context = mapOf("field" to "orgSlug", "slug" to slug),
            recommendation = "Pass a slug of 2 to 63 lowercase letters, digits or hyphens, starting with a letter and not ending with a hyphen.",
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
    val u = try { java.net.URI(base).resolve(location) } catch (e: Exception) { return null }
    if (u.scheme != "https" || u.userInfo != null || u.port != -1 || u.host == null) return null
    val to = parseApiHost(u.host) ?: return null
    if (to.region == null || to.orgSlug != from.orgSlug || to.family != from.family || to.apex != from.apex) return null
    return "https://${u.host}"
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
    if (dot) throw KError(code = "K9O_INVALID_FIELD_VALUE", message = "the request was not sent: its path holds a dot segment")
}
