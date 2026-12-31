package cx.snag.internal

import cx.snag.SnagError
import cx.snag.parseInstant
import cx.snag.SnagJson
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.File
import java.util.UUID
import kotlin.math.min
import kotlin.math.pow
import kotlin.random.Random

/** Sent next to `properties` on every event (backend docs/PRODUCT_ANALYTICS.md, "Context"). */
@Serializable
internal data class EventContext(
    @SerialName("app_version") val appVersion: String,
    @SerialName("session_id") val sessionId: String? = null,
)

/**
 * `context` is optional so queues saved by older SDK versions still load. `owner` is the anonymous id of the
 * identity that tracked the event: it decides which user's token sends it, and is never sent itself.
 */
@Serializable
internal data class QueuedEvent(
    val id: String,
    val name: String,
    val properties: JsonObject,
    val timestamp: String,
    val context: EventContext? = null,
    val owner: String? = null,
)

/**
 * Disk-backed event queue: batches of up to 100 of one owner's events, backoff on failure, oldest dropped past the
 * cap. Each batch goes out with its owner's token: the current identity's, or a retired identity's saved token,
 * never another user's (docs/IDENTITY_LIFECYCLE.md). The saved queue is read on first use, off the caller's thread.
 */
internal class EventQueue(
    private val api: ApiClient,
    private val file: File,
    maxQueued: Int,
    /** Null only in narrow unit tests: then every event is sent with the current token. */
    private val session: SessionManager? = null,
    var clock: () -> Long = System::currentTimeMillis,
    /** Backoff jitter factor in [0.5, 1.0]; injectable so tests are deterministic. */
    var jitter: () -> Double = { Random.nextDouble(0.5, 1.0) },
    /** False while the user has analytics switched off (`Snag.setAnalyticsEnabled`): nothing queued may be sent. */
    var allowed: () -> Boolean = { true },
) {
    companion object {
        val NAME = Regex("^[A-Za-z0-9_.:\\- ]{1,100}$")
        const val BATCH = 100
        /** Extra requests one flush may spend isolating bad events by splitting batches. */
        const val SPLIT_BUDGET = 16
        /** How long a retired identity's token is kept for its unsent events. After that they're dropped. */
        const val RETIRED_LIMIT_MS = 7 * 24 * 3600_000L

        /** The server rejected something in the batch (400, 422) or its size (413): halving narrows it down. */
        fun isSplittable(status: Int) = status == 400 || status == 413 || status == 422

        /** 4xx that won't change on retry. 401 re-authenticates; 408 (timeout) and 429 (rate limit) are temporary. */
        fun isPermanent(status: Int) = status in 400..499 && status !in setOf(401, 408, 429) && !isSplittable(status)
    }

    /** At least 1: a cap of zero would drop every event as it was tracked. */
    private val maxQueued = maxOf(1, maxQueued)
    private val events = mutableListOf<QueuedEvent>()
    @Volatile private var loaded = false
    /** Older versions saved no owner: the identity stored at launch is whose token they were queued under. */
    private val legacyOwner: String? = session?.identity?.anonymousId
    private val flushing = Mutex()
    @Volatile private var failures = 0
    @Volatile private var retryAfter = 0L
    @Volatile private var lastUpload = 0L
    /** Remote config `min_flush_interval_seconds`, in ms: uploads are at least this far apart. */
    @Volatile var minFlushIntervalMs = 0L
    /** Earliest time the next upload may start (backoff, API pause, min flush interval). */
    val nextRetryAt: Long get() = maxOf(retryAfter, clock() + api.pauseRemainingMs())

    val size: Int get() = synchronized(events) { ensureLoaded(); events.size }
    fun snapshot(): List<QueuedEvent> = synchronized(events) { ensureLoaded(); events.toList() }

    fun validate(name: String) {
        if (!NAME.matches(name) || name.startsWith("snag_")) throw SnagError.InvalidEventName(name)
    }

    /** Returns the queue size after adding. */
    fun add(name: String, properties: JsonObject, timestamp: String, context: EventContext? = null,
            owner: String? = session?.identity?.anonymousId): Int = synchronized(events) {
        ensureLoaded()
        val ev = QueuedEvent(UUID.randomUUID().toString(), name, properties, timestamp, context, owner)
        // After the last event that isn't later than this one. Compared as times, not text: a timestamp on a whole
        // second is written without a fraction and would sort after later ones in that second.
        val at = parseInstant(timestamp)
        var idx = events.size
        while (idx > 0 && isLater(events[idx - 1].timestamp, timestamp, at)) idx--
        events.add(idx, ev)
        var dropped = 0
        while (events.size > maxQueued) { events.removeAt(0); dropped++ }
        if (dropped > 0) Log.w { "The event queue is full ($maxQueued): dropped the $dropped oldest event(s)" }
        persist()
        events.size
    }

    private fun isLater(other: String, timestamp: String, at: java.time.Instant?): Boolean {
        val o = parseInstant(other)
        return if (o != null && at != null) o.isAfter(at) else other > timestamp
    }

    fun clear() = synchronized(events) { ensureLoaded(); events.clear(); persist() }

    /** Drops [owner]'s events (the user was erased). */
    fun clear(owner: String?) = synchronized(events) { ensureLoaded(); events.removeAll { it.owner == owner }; persist() }

    /**
     * Sends everything queued. Returns true if the queue is empty afterwards. [force] (an explicit `Snag.flush()`)
     * skips the SDK's own backoff and flush floor, never the server's Retry-After pause or the kill switch. A caller
     * arriving while a flush runs waits for it.
     */
    suspend fun flush(force: Boolean = false): Boolean {
        if (!allowed()) { clear(); return true }
        // Dormant: keep everything on disk, don't try and don't grow the backoff.
        if (api.dormant) return size == 0
        if (api.pauseRemainingMs() > 0) return size == 0
        if (!force && clock() < retryAfter) return size == 0
        if (!flushing.tryLock()) return flushing.withLock { size == 0 }
        try {
            pruneRetired()
            session?.resumePendingIdentify()
            while (true) {
                val batch = synchronized(events) {
                    ensureLoaded()
                    val owner = events.firstOrNull()?.owner
                    events.takeWhile { it.owner == owner }.take(BATCH)
                }
                if (batch.isEmpty()) return true
                if (!allowed()) { clear(); return true } // switched off while this flush was running
                if (api.dormant) return false
                if (!force && minFlushIntervalMs > 0 && lastUpload > 0 && clock() - lastUpload < minFlushIntervalMs) return false
                try {
                    if (!sendBatch(batch)) continue
                    failures = 0; retryAfter = 0
                } catch (_: IdentityChanged) {
                    continue
                } catch (e: SnagError.Api) {
                    if (e.code == "sdk_disabled") return false
                    if (isPermanent(e.status)) {
                        Log.e { "Dropped ${batch.size} events the API rejected (${e.status} ${e.code})" }
                        remove(batch)
                    } else return backoff(e)
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Exception) {
                    // Anything else (SnagError or not) keeps the events and tries again later.
                    return backoff(e)
                }
            }
        } finally {
            pruneRetired()
            flushing.unlock()
        }
    }

    /** Sends one owner's batch. Returns false when it was dropped or re-owned instead (the caller moves on). */
    private suspend fun sendBatch(batch: List<QueuedEvent>): Boolean {
        val owner = batch.first().owner
        val s = session
        val current = s?.identity?.anonymousId
        if (s == null || owner == null || owner == current) {
            val g = s?.generation
            s?.ready()
            // The identity changed while the session opened: these events now belong to a retired owner.
            if (s != null && (s.generation != g || s.identity.anonymousId != current)) return false
            deliver(batch, null, intArrayOf(SPLIT_BUDGET), g)
            return true
        }
        val retired = s.identity.retiredIdentities.firstOrNull { it.anonymousId == owner }
        val token = s.identity.token(owner) ?: retired?.let {
            try { s.tokenForRetired(it) } catch (e: SnagError.Api) {
                if (e.status != 401 && e.status != 403) throw e
                null
            }
        }
        if (token == null) {
            Log.w { "Dropping ${batch.size} event(s) from a signed-out user: their session isn't available" }
            removeOwner(owner)
            return false
        }
        try {
            deliver(batch, token, intArrayOf(SPLIT_BUDGET))
        } catch (e: SnagError.Api) {
            if (e.status != 401 && e.status != 403) throw e
            Log.w { "Dropping ${batch.size} event(s) from a signed-out user: their session is no longer valid" }
            removeOwner(owner)
            return false
        }
        return true
    }

    /** Sends [batch]; on a 400/413/422, splits it until the bad event is alone and drops only that one. */
    private suspend fun deliver(batch: List<QueuedEvent>, token: String?, budget: IntArray, generation: Int? = null) {
        val body = buildJsonObject {
            put("events", JsonArray(batch.map { e ->
                buildJsonObject {
                    put("id", e.id); put("name", e.name); put("properties", e.properties); put("timestamp", e.timestamp)
                    e.context?.let { put("context", SnagJson.encodeToJsonElement(EventContext.serializer(), it)) }
                }
            }))
        }
        try {
            lastUpload = clock()
            if (token != null) api.requestAs(token, "POST", "sdk/events", body) else api.request("POST", "sdk/events", body, generation = generation)
            remove(batch)
        } catch (e: SnagError.Api) {
            if (!isSplittable(e.status)) throw e
            if (batch.size == 1 || budget[0] <= 0) {
                Log.e { "Dropped ${batch.size} event(s) the API rejected (${e.status} ${e.code})" }
                remove(batch)
                return
            }
            budget[0] -= 2
            val mid = batch.size / 2
            deliver(batch.subList(0, mid), token, budget, generation)
            deliver(batch.subList(mid, batch.size), token, budget, generation)
        }
    }

    private fun backoff(e: Throwable): Boolean {
        failures += 1
        val ms = backoffMs(failures)
        // The next retry is the later of our own backoff and the API's Retry-After pause.
        retryAfter = maxOf(clock() + ms, clock() + api.pauseRemainingMs())
        Log.w { "Event upload failed (${e.message}); retrying in ${(retryAfter - clock()) / 1000}s" }
        return false
    }

    /** `min(5 × 2^failures, 600) × random(0.5…1.0)` seconds, in ms. */
    internal fun backoffMs(failures: Int): Long {
        val base = min(2.0.pow(failures) * 5, 600.0)
        return (base * jitter().coerceIn(0.5, 1.0) * 1000).toLong()
    }

    /** Re-enabled after being dormant: retry straight away. */
    fun resetBackoff() { failures = 0; retryAfter = 0 }

    /** Forget retired identities whose events are all sent (or too old to send), and delete their tokens. */
    private fun pruneRetired() {
        val identity = session?.identity ?: return
        val retired = identity.retiredIdentities
        if (retired.isEmpty()) return
        val now = clock()
        val keep = retired.filter { r ->
            val expired = now - r.retiredAt > RETIRED_LIMIT_MS
            val hasEvents = synchronized(events) { ensureLoaded(); events.any { it.owner == r.anonymousId } }
            if (expired && hasEvents) {
                Log.w { "Dropping events from a user who signed out over 7 days ago without a connection" }
                removeOwner(r.anonymousId)
            }
            if (expired || !hasEvents) { identity.forgetRetired(r.anonymousId); false } else true
        }
        if (keep != retired) identity.retiredIdentities = keep
    }

    private fun remove(batch: List<QueuedEvent>) = synchronized(events) {
        val ids = batch.map { it.id }.toSet()
        events.removeAll { it.id in ids }
        persist()
    }

    private fun removeOwner(owner: String?) = synchronized(events) { events.removeAll { it.owner == owner }; persist() }

    private fun persist() {
        try {
            file.parentFile?.mkdirs()
            val tmp = File(file.parentFile, file.name + ".tmp")
            tmp.writeText(SnagJson.encodeToString(ListSerializer(QueuedEvent.serializer()), events))
            if (!tmp.renameTo(file)) { file.delete(); tmp.renameTo(file) }
        } catch (e: Exception) { Log.w { "Couldn't save queued events: ${e.message}" } }
    }

    /** Call holding the `events` lock. */
    private fun ensureLoaded() {
        if (loaded) return
        loaded = true
        try {
            if (file.exists()) {
                val saved = SnagJson.decodeFromString(ListSerializer(QueuedEvent.serializer()), file.readText())
                // Saved before anything added this launch: they go first, keeping time order.
                events.addAll(0, saved.map { if (it.owner == null && legacyOwner != null) it.copy(owner = legacyOwner) else it })
            }
        } catch (e: Exception) { Log.w { "Discarded an unreadable event queue: ${e.message}" } }
    }
}
