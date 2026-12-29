package dev.k9o.core

import com.google.gson.Gson
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.google.gson.JsonPrimitive
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import okio.ByteString.Companion.decodeBase64
import java.security.SecureRandom

/*
 * Calls to an extension that outlast the request.
 *
 * The platform holds a request to an extension open for a limited time. Past it, the extension is not stopped: the call
 * goes on as a run, and the platform answers 202 with the run's id in its own `K9O-Run` header, which it removes from
 * every extension's answer. A 202 without that header is the extension's own answer and is returned as it is.
 *
 * A method waits for the run and then behaves as if the answer had come at once. The status is read from this client's
 * own address, at a path built from the run id; no address in an answer is ever followed, because the request carries
 * the client's credential.
 */

/**
 * How one handle's calls behave: `k9o.extensions.get(slug, options, ::Binding)`. To stop a wait, cancel the calling
 * coroutine; the run goes on.
 */
class ExtensionCallOptions(
    /**
     * The longest to wait for a call that went on as a run (default 16 minutes, past the platform's own limit). After it
     * the method throws `K9O_EXTENSION_RUN_PENDING` with `context["runId"]`, and the run goes on. 0 throws at once.
     */
    val maxWaitMillis: Long? = null,
    /**
     * How long the platform waits for the answer before the call goes on as a run: seconds, 1 to 30 (30 when not given).
     * For a host that gives up on a request sooner than that. An answer that comes in time is returned directly.
     */
    val runAfterSec: Int? = null,
    /** Called with the run each time its status is known, first when the call becomes a run. */
    val onUpdate: ((ExtensionRun) -> Unit)? = null,
    /**
     * The key of the one call this handle makes, 1 to 255 printable characters with no space. Each call that may write
     * sends a fresh key of its own; give one to repeat a call whose answer was lost (`context["idempotencyKey"]`)
     * without running it twice.
     */
    val idempotencyKey: String? = null,
)

/** Where a run is. */
enum class ExtensionRunState { QUEUED, RUNNING, FINISHED, FAILED, CANCELLED }

/** A run, as the platform reports it. */
class ExtensionRun internal constructor(val runId: String, val state: ExtensionRunState, wire: JsonObject) {
    /** The status the extension answered with; null until it is `FINISHED`. */
    val httpStatus: Int?

    /** Whether the platform kept the answer. False for a project whose keys are its own (BYOK, HYOK). */
    val resultStored: Boolean

    /** Why the run is `FAILED`: one of the platform's own reasons. */
    val reason: String? = wire.text("reason")

    /** The code the extension's function gave when it failed. Written by the extension, not the platform. */
    val functionCode: String? = wire.text("function_code")

    /** The message the extension's function gave when it failed. Written by the extension: show it as plain text. */
    val functionMessage: String? = wire.text("function_message")

    /** How much the run has written so far, as the platform counted it. */
    val writes: Map<String, Any?>?

    /** What the extension says about its progress. Written by the extension, not the platform: show it as such, as plain text. */
    val extensionProgress: String? = wire.text("progress")

    /** When the run was made, as the platform gives it (ISO 8601); null when not known. */
    val createdAt: String? = wire.text("created_at")

    /** When the run ended, as the platform gives it (ISO 8601); null when not known. */
    val endedAt: String? = wire.text("ended_at")

    init {
        val result = wire.get("result")?.takeIf { it.isJsonObject }?.asJsonObject
        val status = result?.get("http_status")?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isNumber }?.asDouble
        httpStatus = status?.takeIf { it == it.toInt().toDouble() }?.toInt()
        resultStored = result?.text("body") != null
        @Suppress("UNCHECKED_CAST")
        writes = wire.get("writes")?.takeIf { it.isJsonObject }
            ?.let { java.util.Collections.unmodifiableMap(Gson().fromJson(it, Map::class.java) as Map<String, Any?>) }
    }
}

private fun JsonObject.text(name: String): String? =
    get(name)?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }?.asString

/**
 * The runs of calls that took longer than a request may: `k9o.extensions.runs`, by the extension's slug and the run's id.
 */
class ExtensionRuns internal constructor(private val http: HttpCore) {
    /** The run's status now. Only the credential that made the call, or a project admin, may read it. */
    suspend fun get(slug: String, runId: String): ExtensionRun {
        val path = path(check(slug, runId), slug, runId)
        return readRun(runId, statusData(http, "GET", path, null)).run
    }

    /**
     * Waits for the run, then returns what the method would have returned: the extension's body, or throws its error.
     * Returns the [ExtensionRun] when it finished and its answer was not kept. Cancel the coroutine to stop waiting.
     */
    suspend fun wait(
        slug: String,
        runId: String,
        maxWaitMillis: Long? = null,
        onUpdate: ((ExtensionRun) -> Unit)? = null,
    ): Any? {
        val project = check(slug, runId)
        val read = waitForRun(http, project, slug, PlatformRun(runId, null), true, maxWaitMillis, onUpdate)
        val answer = read.answer ?: return read.run
        return http.answerBody(answer.at(http.lastUrl(path(project, slug, runId))))
    }

    /** Asks the platform to stop the run. What it has written stays written. Returns the run as it is after that. */
    suspend fun cancel(slug: String, runId: String): ExtensionRun {
        val path = path(check(slug, runId), slug, runId) + "/cancel"
        return readRun(runId, statusData(http, "POST", path, "{}".toByteArray())).run
    }

    private fun check(slug: String, runId: String): String {
        val project = http.projectSlug
        if (project == null || !SLUG.matches(project)) {
            throw KError(
                code = "K9O_MISSING_PROJECT_CONTEXT",
                message = "extensions operations require projectSlug bound on the client",
                recommendation = "Construct K9OCore with projectSlug.",
            )
        }
        if (!SLUG.matches(slug)) throw invalidOption("the extension slug must be lower-case letters, digits and hyphens", "slug", "grammar")
        if (!RUN_ID.matches(runId)) throw invalidOption("the run id must be the id a run was given", "runId", "grammar")
        return project
    }

    private companion object {
        val SLUG = Regex("[a-z0-9-]+")
    }
}

/** A run id as a path segment: nothing in it can move the route. */
private val RUN_ID = Regex("[A-Za-z0-9_-]{1,128}")

/** A key as a header value: printable, no space, no longer than the platform keeps. */
private val KEY = Regex("[\\x21-\\x7e]{1,255}")

private const val FIRST_DELAY_MS = 2_000.0
private const val MAX_DELAY_MS = 10_000.0

/** The least, whatever the platform names: a wait of 0 must not turn into a tight loop. */
private const val MIN_DELAY_MS = 200.0
private const val DEFAULT_MAX_WAIT_MS = 16 * 60_000L
private const val LONGEST_WAIT_MS = 365L * 24 * 60 * 60_000

/** A call the platform moved to a run. */
internal class PlatformRun(val runId: String, val retryAfterSec: Double?)

/** A run as last read, and the answer it finished with: null unless it finished and the answer was kept. */
internal class RunRead(val run: ExtensionRun, val answer: Answer?)

private fun invalidOption(message: String, field: String, reason: String) =
    KError(code = "K9O_INVALID_FIELD_VALUE", message = message, context = mapOf("field" to field, "reason" to reason))

/** The key for one call: the caller's, or a fresh random one. */
internal fun callKey(options: ExtensionCallOptions): String {
    options.idempotencyKey?.let {
        if (!KEY.matches(it)) throw invalidOption("idempotencyKey must be 1 to 255 printable characters with no space", "idempotencyKey", "grammar")
        return it
    }
    val random = ByteArray(16).also { SecureRandom().nextBytes(it) }
    return random.joinToString("") { "%02x".format(it.toInt() and 0xff) }
}

/** The headers of one call: its key when it may write, and how long the platform should wait. */
internal fun callHeaders(options: ExtensionCallOptions, key: String?): Map<String, String> {
    val headers = linkedMapOf<String, String>()
    if (key != null) headers["x-k9o-idempotency-key"] = key
    options.runAfterSec?.let {
        if (it !in 1..30) throw invalidOption("runAfterSec must be a whole number of seconds from 1 to 30", "runAfterSec", "range")
        headers["prefer"] = "wait=$it"
    }
    return headers
}

/** The run a 202 names in the platform's header, or null: a 202 without it is the extension's own answer. */
internal fun platformRun(answer: Answer): PlatformRun? {
    if (answer.status != 202) return null
    val runId = answer.header("k9o-run") ?: return null
    if (!RUN_ID.matches(runId)) {
        val url = loggedUrl(answer.url)
        throw KError(
            code = "K9O_INTERNAL_ERROR",
            message = "The answer from $url names a run id that is not one",
            context = mapOf("url" to url, "status" to 202),
            status = 202,
            requestId = answer.header("x-k9o-request-id")?.takeIf { it.isNotEmpty() },
        )
    }
    return PlatformRun(runId, retryAfterSeconds(answer.header("retry-after")))
}

/** Seconds from a `Retry-After` header: whole seconds or an HTTP date; null when absent or unreadable. */
private fun retryAfterSeconds(value: String?): Double? {
    val v = value?.trim() ?: return null
    if (v.isNotEmpty() && v.all { it in '0'..'9' }) return v.toDouble()
    // OkHttp reads the date: java.time needs Android 8.
    val date = okhttp3.Headers.Builder().addUnsafeNonAscii("retry-after", v).build().getDate("retry-after") ?: return null
    return maxOf(0L, date.time - System.currentTimeMillis()) / 1000.0
}

private fun path(project: String, slug: String, runId: String) = "/@$project/extensions/$slug/runs/$runId"

/** The `data` of the gateway's envelope in a status answer, or the error it carries. */
private suspend fun statusData(http: HttpCore, method: String, path: String, body: ByteArray?): com.google.gson.JsonElement? {
    val answer = http.exchange(method, path, emptyList(), body, body?.let { "application/json" }, emptyMap(), "application/json")
    if (answer.status == 204) return null
    if (answer.status !in 200..299) throw http.failureOf(answer)
    val envelope = try {
        JsonParser.parseString(answer.bytes.toString(Charsets.UTF_8)).takeIf { it.isJsonObject }?.asJsonObject
    } catch (e: Exception) {
        null
    }
    if (envelope == null || !envelope.has("data")) {
        val url = loggedUrl(answer.url)
        throw KError(
            code = "K9O_INTERNAL_ERROR",
            message = "Malformed envelope from $url: expected {data, meta}",
            context = mapOf("url" to url, "status" to answer.status),
            status = answer.status,
        )
    }
    return envelope.get("data")
}

private fun unreadable(message: String, runId: String) =
    KError(code = "K9O_INTERNAL_ERROR", message = message, context = mapOf("runId" to runId))

private fun readRun(runId: String, data: com.google.gson.JsonElement?): RunRead {
    val wire = data?.takeIf { it.isJsonObject }?.asJsonObject
    val state = wire?.text("state")?.let { s -> ExtensionRunState.values().firstOrNull { it.name.lowercase() == s } }
    if (wire == null || state == null || (wire.has("run_id") && wire.get("run_id") != JsonPrimitive(runId))) {
        throw unreadable("The status of the run is not one this version can read", runId)
    }
    val run = ExtensionRun(runId, state, wire)
    if (state != ExtensionRunState.FINISHED) return RunRead(run, null)
    val status = run.httpStatus
    if (status == null || status !in 200..599) throw unreadable("The run finished with no status this version can read", runId)
    if (!run.resultStored) return RunRead(run, null)
    val result = wire.getAsJsonObject("result")
    // okio's decoder: java.util.Base64 needs Android 8.
    var bytes = result.text("body")!!.decodeBase64()?.toByteArray()
        ?: throw unreadable("The answer the run finished with is not base64", runId)
    if (status == 204 || status == 205 || status == 304) bytes = ByteArray(0)
    val headers = result.text("content_type")?.let { mapOf("content-type" to it) } ?: emptyMap()
    return RunRead(run, Answer(status, headers, bytes, ""))
}

/** A status read that may succeed later. */
private fun mayPass(e: KError) = when (e.status) {
    null -> e.code == "K9O_UPSTREAM_UNAVAILABLE"
    429, 502, 503, 504 -> true
    else -> false
}

/** An error met while waiting, with the run's id: the run may still be going, and calling again would start another. */
private fun withRun(e: KError, runId: String): KError = if (e.context["runId"] != null) e else
    KError(e.code, e.message ?: "", e.context + ("runId" to runId), e.recommendation, e.status, e.requestId, e.cause, e.retryAfterSec)

/** Waits for a call that just became a run. */
internal suspend fun followRun(http: HttpCore, project: String, slug: String, run: PlatformRun, options: ExtensionCallOptions): RunRead {
    options.onUpdate?.invoke(ExtensionRun(run.runId, ExtensionRunState.RUNNING, JsonObject()))
    return waitForRun(http, project, slug, run, false, options.maxWaitMillis, options.onUpdate)
}

/** Waits for a run to end. Gives the answer it ended with, or only the run when it finished and its answer was not kept. */
private suspend fun waitForRun(
    http: HttpCore,
    project: String,
    slug: String,
    first: PlatformRun,
    readNow: Boolean,
    maxWaitMillis: Long?,
    onUpdate: ((ExtensionRun) -> Unit)?,
): RunRead {
    val runId = first.runId
    val max = maxWaitMillis ?: DEFAULT_MAX_WAIT_MS
    if (max < 0) {
        throw KError(
            code = "K9O_INVALID_FIELD_VALUE",
            message = "maxWaitMillis must be 0 or more",
            context = mapOf("field" to "maxWaitMillis", "reason" to "range", "runId" to runId),
        )
    }
    val until = System.nanoTime() + minOf(max, LONGEST_WAIT_MS) * 1_000_000
    var step = FIRST_DELAY_MS
    var asked = first.retryAfterSec
    var now = readNow
    var lastError: String? = null
    while (true) {
        val left = until - System.nanoTime()
        if (!now && left <= 0) {
            throw KError(
                code = "K9O_EXTENSION_RUN_PENDING",
                message = "The call is still running",
                context = mapOf("runId" to runId, "slug" to slug) + (lastError?.let { mapOf("lastError" to it) } ?: emptyMap()),
                recommendation = "Wait for it with extensions.runs.wait(\"$slug\", \"$runId\"). Calling the method again would start another run.",
            )
        }
        // The last read is at the end of the wait, not one delay before it.
        currentCoroutineContext().ensureActive()
        if (!now) delay(Math.ceil(minOf(left / 1e6, maxOf(MIN_DELAY_MS, asked?.let { it * 1000 } ?: step))).toLong())
        now = false
        step = minOf(step * 1.5, MAX_DELAY_MS)
        asked = null
        val read = try {
            readRun(runId, statusData(http, "GET", path(project, slug, runId), null))
        } catch (e: KError) {
            if (!mayPass(e)) throw withRun(e, runId)
            asked = e.retryAfterSec
            lastError = e.code
            continue
        }
        lastError = null
        val run = read.run
        onUpdate?.invoke(run)
        when (run.state) {
            ExtensionRunState.QUEUED, ExtensionRunState.RUNNING -> Unit
            ExtensionRunState.FAILED -> throw KError(
                code = "K9O_EXTENSION_RUN_FAILED",
                message = "The extension did not finish the call",
                context = mapOf("runId" to runId, "reason" to run.reason, "functionCode" to run.functionCode, "functionMessage" to run.functionMessage),
            )
            ExtensionRunState.CANCELLED -> throw KError(
                code = "K9O_EXTENSION_RUN_CANCELLED",
                message = "The call was cancelled",
                context = mapOf("runId" to runId),
            )
            ExtensionRunState.FINISHED -> {
                val status = run.httpStatus!!
                if (read.answer == null && status >= 300) {
                    throw KError(
                        code = "K9O_INTERNAL_ERROR",
                        message = "The extension answered $status; the platform keeps no copy of the answer for this project",
                        context = mapOf("runId" to runId, "status" to status),
                        status = status,
                    )
                }
                return read
            }
        }
    }
}
