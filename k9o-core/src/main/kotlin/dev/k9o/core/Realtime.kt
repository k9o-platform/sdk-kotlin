package dev.k9o.core

import com.google.gson.Gson
import com.google.gson.JsonElement
import com.google.gson.JsonNull
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.isActive
import java.io.BufferedReader
import java.io.IOException

/** One event on a realtime topic. [eventId] is the same on every gateway replica (`evt_...`). */
data class RealtimeEvent(
    val topic: String,
    val eventType: String,
    val payload: JsonElement,
    val occurredAt: String,
    val eventId: String,
) {
    /** The row change a `collections.*` event carries, or null when this is not a collection row event. */
    fun collectionRow(): CollectionRow? {
        if (!topic.startsWith("collections.") || eventType !in ROW_EVENT_TYPES || !payload.isJsonObject) return null
        val p = payload.asJsonObject
        val collection = p.string("collection") ?: return null
        val raw = p.get("id")?.takeIf { it.isJsonPrimitive }?.asJsonPrimitive ?: return null
        val id: Any = when {
            raw.isString -> raw.asString
            raw.isNumber -> raw.asString.toLongOrNull() ?: raw.asBigDecimal
            else -> return null
        }
        return CollectionRow(
            collection = collection,
            id = id,
            values = p.get("values")?.takeIf { it.isJsonObject }?.asJsonObject,
            sealed = p.names("sealed"),
            changed = p.names("changed"),
            valuesOmitted = p.string("values_omitted"),
        )
    }
}

/**
 * The payload of a collection row event (`row_inserted`, `row_updated`, `row_deleted`) on a `collections.*` topic.
 * There are no old values.
 *
 * @property id the row id: a [String], or a number ([Long] or [java.math.BigDecimal])
 * @property values the row's new image: only the columns you may read, with the column names exactly as the collection
 *   has them. Null for `row_deleted` and when [valuesOmitted] is set
 * @property sealed the protected columns in [values]. Their value is the opaque stored form, never plaintext: read them
 *   with `reveal` through the data API
 * @property changed on an update, the columns the write set that you can read
 * @property valuesOmitted `"too_large"` when the row is over the platform bound and carries no values: read it by id
 */
data class CollectionRow(
    val collection: String,
    val id: Any,
    val values: JsonObject?,
    val sealed: List<String>,
    val changed: List<String>,
    val valuesOmitted: String?,
)

/** Why the gateway could not resume a feed (its `event: resync` frame). */
data class RealtimeResync(val reason: String, val action: String)

/** One event from [Realtime.replay]: the ledger adds [sequence] (a string, as the gateway sends it); [eventId] may be null. */
data class RealtimeReplayEvent(
    val topic: String,
    val eventType: String,
    val payload: JsonElement,
    val occurredAt: String,
    val sequence: String?,
    val eventId: String?,
)

/**
 * One answer of [Realtime.replay]. [nextCursor] is where the next call starts (the last event's `sequence`), or null when
 * there is none. [hasMore] is true when more events follow this page. [resync] is `"reread-source"` when the topic keeps
 * no ledger (only `audit.project.*` topics keep one): read current state from the data plane, then [Realtime.subscribe].
 */
data class RealtimeReplayPage(
    val topic: String,
    val events: List<RealtimeReplayEvent>,
    val nextCursor: String?,
    val hasMore: Boolean,
    val resync: String?,
)

private const val REPLAY_MAX = 10_000
private const val TOPIC_MAX = 200
private const val DEDUPE_MAX = 1000
private const val DEDUPE_TTL_MS = 60_000L
private val ROW_EVENT_TYPES = setOf("row_inserted", "row_updated", "row_deleted")
private val DIGITS = Regex("^[0-9]+$")
private val AUDIT_EVENT_ID = Regex("^evt_[0-9A-Za-z]{1,40}$")

private fun JsonObject.text(k: String): String? = get(k)?.takeIf { it.isJsonPrimitive }?.asString

private fun JsonObject.string(k: String): String? =
    get(k)?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }?.asString

private fun JsonObject.names(k: String): List<String> =
    get(k)?.takeIf { it.isJsonArray }?.asJsonArray
        ?.mapNotNull { e -> e.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }?.asString }
        ?: emptyList()

private fun checkTopic(topic: String, what: String) {
    if (topic.isEmpty() || topic.length > TOPIC_MAX) {
        throw invalidValue("$what: topic must be a non-empty string of at most $TOPIC_MAX characters", mapOf("field" to "topic"))
    }
}

private fun checkSequence(name: String, v: String?) {
    if (v != null && !DIGITS.matches(v)) {
        throw invalidValue("realtime.replay: $name must be a non-negative integer", mapOf("field" to name))
    }
}

/** The ids of recently delivered events, bounded by count and age, so the events a resume re-sends are dropped. */
internal class SeenEventIds(private val max: Int = DEDUPE_MAX, private val ttlMs: Long = DEDUPE_TTL_MS, private val now: () -> Long = System::currentTimeMillis) {
    private val seen = LinkedHashMap<String, Long>()

    /** True the first time an id is offered (and remembers it); false for a duplicate still remembered. */
    fun firstTime(id: String): Boolean {
        val t = now()
        val it = seen.entries.iterator()
        while (it.hasNext()) {
            val e = it.next()
            if (t - e.value <= ttlMs && seen.size <= max) break
            it.remove()
        }
        if (seen.containsKey(id)) return false
        seen[id] = t
        if (seen.size > max) seen.remove(seen.keys.first())
        return true
    }
}

private fun resyncOf(data: String?): RealtimeResync {
    val o = try {
        data?.let { JsonParser.parseString(it) }?.takeIf { it.isJsonObject }?.asJsonObject
    } catch (e: Exception) {
        null
    }
    return RealtimeResync(o?.text("reason") ?: "cursor-unknown", o?.text("action") ?: "reread-source")
}

private val AUDIT_PAYLOAD_NAMES = mapOf(
    "actor_id" to "actorId", "actor_kind" to "actorKind", "target_kind" to "targetKind", "target_id" to "targetId",
)

/** The platform's own keys of an `audit.*` payload under the SDK's names; every other payload as sent. */
private fun eventPayload(topic: String, payload: JsonElement): JsonElement {
    if (!topic.startsWith("audit.") || !payload.isJsonObject) return payload
    val out = JsonObject()
    for ((k, v) in payload.asJsonObject.entrySet()) out.add(AUDIT_PAYLOAD_NAMES[k] ?: k, v)
    return out
}

/** The filter with each operator in its wire spelling. Column names and values are the caller's own. */
private fun wireFilter(filter: JsonObject): JsonObject {
    fun ops(o: JsonObject): JsonObject {
        val out = JsonObject()
        for ((k, v) in o.entrySet()) {
            when {
                k == "notIn" -> out.add("not_in", v)
                k == "not" && v.isJsonObject -> out.add(k, ops(v.asJsonObject))
                else -> out.add(k, v)
            }
        }
        return out
    }
    val out = JsonObject()
    for ((column, v) in filter.entrySet()) out.add(column, if (v.isJsonObject) ops(v.asJsonObject) else v)
    return out
}

private fun page(data: JsonElement, topic: String): RealtimeReplayPage {
    val o = if (data.isJsonObject) data.asJsonObject else JsonObject()
    val events = (o.get("events")?.takeIf { it.isJsonArray }?.asJsonArray ?: emptyList<JsonElement>()).mapNotNull { e ->
        val item = e.takeIf { it.isJsonObject }?.asJsonObject ?: return@mapNotNull null
        val type = item.get("event_type")?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }?.asString
            ?: return@mapNotNull null
        RealtimeReplayEvent(
            topic = item.text("topic") ?: topic,
            eventType = type,
            payload = eventPayload(item.text("topic") ?: topic, item.get("payload") ?: JsonNull.INSTANCE),
            occurredAt = item.text("occurred_at") ?: "",
            sequence = item.text("sequence"),
            eventId = item.text("event_id")?.takeIf { it.isNotEmpty() },
        )
    }
    return RealtimeReplayPage(
        topic = o.text("topic") ?: topic,
        events = events,
        nextCursor = o.text("next_cursor"),
        hasMore = o.get("has_more")?.let { it.isJsonPrimitive && it.asJsonPrimitive.isBoolean && it.asBoolean } ?: false,
        resync = o.text("resync"),
    )
}

/** The error of an `event: error` frame: the gateway sends a code only. An unreadable frame is an internal error. */
private fun streamError(data: String?): KError {
    val code = try {
        val o = if (data == null) null else JsonParser.parseString(data)
        o?.takeIf { it.isJsonObject }?.asJsonObject?.text("code")
    } catch (e: Exception) {
        null
    } ?: "K9O_INTERNAL_ERROR"
    return KError(code = code, message = "The realtime stream ended with an error: $code")
}

/**
 * `core.realtime`: a change feed over topics. [subscribe] tails a topic live; [replay] reads the topic's ledger.
 * Only `audit.project.*` topics keep a ledger; for every other topic [replay] answers no events and
 * `resync = "reread-source"`. A filter narrows what you receive; row-level security still decides what you may see.
 * Gateway codes such as `K9O_INVALID_FILTER` and `K9O_SUBSCRIPTION_LIMIT_EXCEEDED` arrive as [KError]. A stream the
 * gateway ends with `event: error` (a filter that timed out, a column that became reveal-gated) also ends the flow
 * with a [KError] carrying that code. This covers `K9O_METER_UNAVAILABLE` (a batch could not be recorded, so it was
 * not sent) and the periodic access re-check's `K9O_SESSION_EXPIRED` and `K9O_ACCESS_DENIED`.
 *
 * On a `collections.*` topic, [RealtimeEvent.collectionRow] gives the row change.
 *
 * End users: a client built with an end user's access token (`accessToken`, or a `tokenProvider` that returns it) may
 * subscribe to `collections.*`, `collections.<name>.*` and `collections.<name>.<eventType>` only; another topic is
 * refused with 403 `K9O_ACCESS_DENIED` (`context` reason `end_user_topic`). Rows are scoped as the end user's own data
 * read, and `row_deleted` is not delivered to them: re-read on reconnect. The token is sent only in the
 * `Authorization` header; the gateway refuses one in the query string (401 `K9O_INVALID_TOKEN`, reason
 * `token_in_query`). A refusal at connect is thrown and not retried.
 */
class Realtime internal constructor(private val http: HttpCore) {
    private val gson = Gson()

    /**
     * `GET /@<projectSlug>/realtime/subscribe?topic=&filter=<json>` (server-sent events): tail [topic] live as a cold
     * [Flow]. [topic] is 1 to 200 characters. [filter] is a per-topic predicate, sent as JSON: the `/data` filter without
     * `or`. A bare value means `eq` and `null` means `is null`; an operator object ANDs its operators
     * (`{"amount": {"gte": 1000, "lt": 5000}}`); `{"not": {...}}` negates one column's operators and cannot be nested;
     * columns are ANDed, at most 16 columns and 32 conditions. The gateway applies it and accepts only columns you can
     * read in plaintext: anything else is refused with 400 `K9O_INVALID_FILTER` before the stream opens. The SDK does not
     * check the filter. A filter that fails while the stream is open ends it with `event: error`, which is thrown as a
     * [KError] (`K9O_QUERY_TIMEOUT`, `K9O_INVALID_FILTER`, or `K9O_REALTIME_FILTER_UNAVAILABLE`); events before it
     * are delivered and the flow does not reconnect. Whenever the connection
     * ends the flow reconnects after the server's `retry` hint (default 1 second, at most 30) with `Last-Event-ID` set to
     * the last event received, and drops events it already delivered (by `eventId`). When the gateway cannot resume
     * (`event: resync`), events may have been missed: [onResync] is called so you can re-read current state, and the flow
     * carries on live from a fresh connection; without [onResync] the flow ends. The flow also ends when the collector is
     * cancelled; a non-2xx answer is thrown as a [KError].
     */
    fun subscribe(
        topic: String,
        filter: JsonObject? = null,
        onResync: (suspend (RealtimeResync) -> Unit)? = null,
    ): Flow<RealtimeEvent> {
        checkTopic(topic, "realtime.subscribe")
        val api = http.projectPath("realtime operations", "realtime/subscribe")
        val query = linkedMapOf("topic" to topic)
        if (filter != null) query["filter"] = gson.toJson(wireFilter(filter))
        return channelFlow {
            var lastEventId: String? = null
            var seen = SeenEventIds()
            var wait = 1000L
            while (isActive) {
                val sentLastEventId = lastEventId
                val response = http.openStream(api, query, if (sentLastEventId == null) emptyMap() else mapOf("last-event-id" to sentLastEventId))
                var resynced = false
                var sawData = false
                var resyncInfo = RealtimeResync("cursor-unknown", "reread-source")
                try {
                    val reader = BufferedReader(response.reader)
                    response.reading {
                        while (true) {
                            val frame = readFrame(reader) ?: break
                            frame.retry?.let { wait = minOf(it, 30_000L) }
                            if (frame.event == "resync") {
                                // A resync that opens a connection made without Last-Event-ID, before any data, only
                                // reports the head of the stream: the events follow on this connection.
                                if (sentLastEventId == null && !sawData) continue
                                resynced = true
                                resyncInfo = resyncOf(frame.data)
                                lastEventId = null
                                seen = SeenEventIds()
                                break
                            }
                            if (frame.event == "error") throw streamError(frame.data)
                            val text = frame.data ?: continue
                            sawData = true
                            val parsed = try {
                                JsonParser.parseString(text)
                            } catch (e: Exception) {
                                continue
                            }
                            if (!parsed.isJsonObject) continue
                            val o = parsed.asJsonObject
                            val type = o.get("event_type")?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }?.asString
                                ?: continue
                            val eventId = o.text("event_id") ?: frame.id ?: ""
                            val cursor = frame.id?.takeIf { it.isNotEmpty() } ?: eventId
                            if (cursor.isNotEmpty()) lastEventId = cursor
                            if (eventId.isNotEmpty() && !seen.firstTime(eventId)) continue
                            send(
                                RealtimeEvent(
                                    topic = o.text("topic") ?: topic,
                                    eventType = type,
                                    payload = eventPayload(o.text("topic") ?: topic, o.get("payload") ?: JsonNull.INSTANCE),
                                    occurredAt = o.text("occurred_at") ?: "",
                                    eventId = eventId,
                                ),
                            )
                        }
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: IOException) {
                    // A break in the connection is treated like the server closing it, unless we were cancelled.
                    if (!isActive) return@channelFlow
                }
                if (resynced) {
                    // The position is lost: with nobody to re-read, the feed ends here.
                    if (onResync == null) return@channelFlow
                    onResync(resyncInfo)
                }
                delay(wait)
            }
        }
    }

    /**
     * `POST /@<projectSlug>/realtime/replay`: one call of the topic's ledger catch-up. [topic] is 1 to 200 characters.
     * [fromSequence] and [untilSequence] are non-negative whole numbers as strings of digits; [limit] is 1 to 10000 (without
     * it the gateway chooses). [afterAuditEventId] is for `audit.project.*` topics: replay the events after this one (the
     * last `eventId` you received); it looks like `evt_` followed by letters and digits. Only the given fields are sent.
     * Page on with `fromSequence = nextCursor` while `hasMore` is true. `audit.project.*` topics need the audit log's access
     * (403 `K9O_RBAC_DENY` otherwise); an unknown [afterAuditEventId] answers 400 `K9O_INVALID_CURSOR`.
     */
    suspend fun replay(
        topic: String,
        fromSequence: String? = null,
        untilSequence: String? = null,
        limit: Int? = null,
        afterAuditEventId: String? = null,
    ): Envelope<RealtimeReplayPage> {
        val path = http.projectPath("realtime operations", "realtime/replay")
        checkTopic(topic, "realtime.replay")
        checkSequence("fromSequence", fromSequence)
        checkSequence("untilSequence", untilSequence)
        if (afterAuditEventId != null && !AUDIT_EVENT_ID.matches(afterAuditEventId)) {
            throw invalidValue(
                "realtime.replay: afterAuditEventId must look like evt_ followed by letters and digits",
                mapOf("field" to "afterAuditEventId"),
            )
        }
        if (limit != null && (limit < 1 || limit > REPLAY_MAX)) {
            throw invalidValue("realtime.replay: limit must be an integer from 1 to $REPLAY_MAX", mapOf("field" to "limit"))
        }
        val body = JsonObject()
        body.addProperty("topic", topic)
        fromSequence?.let { body.addProperty("from_sequence", it) }
        untilSequence?.let { body.addProperty("until_sequence", it) }
        limit?.let { body.addProperty("limit", it) }
        afterAuditEventId?.let { body.addProperty("after_audit_event_id", it) }
        val env = http.request("POST", path, body = body)
        return Envelope(page(env.data, topic), env.meta)
    }
}
