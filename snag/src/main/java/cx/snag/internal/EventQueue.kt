package cx.snag.internal

import cx.snag.SnagError
import cx.snag.SnagJson
import kotlinx.coroutines.sync.Mutex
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

/** `context` is optional so queues saved by older SDK versions still load. */
@Serializable
internal data class QueuedEvent(
    val id: String,
    val name: String,
    val properties: JsonObject,
    val timestamp: String,
    val context: EventContext? = null,
)

/** Disk-backed event queue: batches of 100, backoff on failure, oldest dropped past the cap. */
internal class EventQueue(
    private val api: ApiClient,
    private val file: File,
    private val maxQueued: Int,
    var clock: () -> Long = System::currentTimeMillis,
    /** Backoff jitter factor in [0.5, 1.0]; injectable so tests are deterministic. */
    var jitter: () -> Double = { Random.nextDouble(0.5, 1.0) },
) {
    companion object {
        val NAME = Regex("^[A-Za-z0-9_.:\\- ]{1,100}$")
        const val BATCH = 100
    }

    private val events = mutableListOf<QueuedEvent>()
    private val flushing = Mutex()
    @Volatile private var failures = 0
    @Volatile private var retryAfter = 0L
    @Volatile private var lastUpload = 0L
    /** Remote config `min_flush_interval_seconds`, in ms: uploads are at least this far apart. */
    @Volatile var minFlushIntervalMs = 0L
    /** Earliest time the next upload may start (backoff, API pause, min flush interval). */
    val nextRetryAt: Long get() = maxOf(retryAfter, clock() + api.pauseRemainingMs())

    init { load() }

    val size: Int get() = synchronized(events) { events.size }
    fun snapshot(): List<QueuedEvent> = synchronized(events) { events.toList() }

    fun validate(name: String) {
        if (!NAME.matches(name) || name.startsWith("snag_")) throw SnagError.InvalidEventName(name)
    }

    /** Returns the queue size after adding. */
    fun add(name: String, properties: JsonObject, timestamp: String, context: EventContext? = null): Int = synchronized(events) {
        val ev = QueuedEvent(UUID.randomUUID().toString(), name, properties, timestamp, context)
        val idx = events.indexOfFirst { it.timestamp > timestamp }.let { if (it < 0) events.size else it }
        events.add(idx, ev)
        while (events.size > maxQueued) events.removeAt(0)
        persist()
        events.size
    }

    fun clear() = synchronized(events) { events.clear(); persist() }

    /** Sends everything queued. Returns true if the queue is empty afterwards. */
    suspend fun flush(): Boolean {
        // Dormant: keep everything on disk, don't try and don't grow the backoff.
        if (api.dormant) return size == 0
        if (clock() < nextRetryAt) return size == 0
        if (!flushing.tryLock()) return false
        try {
            while (true) {
                val batch = synchronized(events) { events.take(BATCH) }
                if (batch.isEmpty()) return true
                if (api.dormant) return false
                if (minFlushIntervalMs > 0 && lastUpload > 0 && clock() - lastUpload < minFlushIntervalMs) return false
                lastUpload = clock()
                val body = buildJsonObject {
                    put("events", JsonArray(batch.map { e ->
                        buildJsonObject {
                            put("id", e.id); put("name", e.name); put("properties", e.properties); put("timestamp", e.timestamp)
                            e.context?.let { put("context", SnagJson.encodeToJsonElement(EventContext.serializer(), it)) }
                        }
                    }))
                }
                try {
                    api.request("POST", "sdk/events", body)
                    remove(batch)
                    failures = 0; retryAfter = 0
                } catch (e: SnagError.Api) {
                    if (e.code == "sdk_disabled") return false
                    if (e.status in 400..499 && e.status != 401 && e.status != 429) {
                        Log.e { "Dropped ${batch.size} events the API rejected: ${e.message}" }
                        remove(batch)
                    } else return backoff(e)
                } catch (e: SnagError) {
                    return backoff(e)
                }
            }
        } finally {
            flushing.unlock()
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

    private fun remove(batch: List<QueuedEvent>) = synchronized(events) {
        val ids = batch.map { it.id }.toSet()
        events.removeAll { it.id in ids }
        persist()
    }

    private fun persist() {
        try {
            file.parentFile?.mkdirs()
            val tmp = File(file.parentFile, file.name + ".tmp")
            tmp.writeText(SnagJson.encodeToString(ListSerializer(QueuedEvent.serializer()), events))
            if (!tmp.renameTo(file)) { file.delete(); tmp.renameTo(file) }
        } catch (e: Exception) { Log.w { "Couldn't save queued events: ${e.message}" } }
    }

    private fun load() {
        try {
            if (file.exists()) synchronized(events) {
                events.addAll(SnagJson.decodeFromString(ListSerializer(QueuedEvent.serializer()), file.readText()))
            }
        } catch (e: Exception) { Log.w { "Discarded an unreadable event queue: ${e.message}" } }
    }
}
