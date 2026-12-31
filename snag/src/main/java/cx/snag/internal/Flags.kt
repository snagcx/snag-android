package cx.snag.internal

import cx.snag.SnagError
import cx.snag.SnagJson
import cx.snag.long
import cx.snag.obj
import cx.snag.objAt
import cx.snag.str
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.math.BigDecimal

/** One flag as served to this user (`GET /v1/sdk/flags`). */
internal data class FlagValue(val value: JsonElement, val variant: String?)

/**
 * The last flags response, as cached on device. [user] is who it was fetched for: the app user id, or the anonymous id
 * of a user who wasn't signed in (null in caches written by older versions, which recorded only signed-in users).
 */
internal data class FlagsSnapshot(
    val flags: Map<String, FlagValue> = emptyMap(),
    val etag: String? = null,
    val fetchedAt: Long = 0,
    val checkAgainInSeconds: Long = DEFAULT_CHECK_SECONDS,
    val user: String? = null,
) {
    fun encode(): String = buildJsonObject {
        put("flags", JsonObject(flags.mapValues { (_, f) ->
            buildJsonObject { put("value", f.value); f.variant?.let { put("variant", it) } }
        }))
        etag?.let { put("etag", it) }
        put("fetched_at", fetchedAt)
        put("check_again_in", checkAgainInSeconds)
        user?.let { put("user", it) }
    }.toString()

    companion object {
        const val DEFAULT_CHECK_SECONDS = 300L

        fun decode(s: String?): FlagsSnapshot? = try {
            s?.let { SnagJson.parseToJsonElement(it).obj() }?.let { o ->
                fromJson(o, o.long("fetched_at") ?: 0L, o.long("check_again_in")).copy(user = o.str("user"))
            }
        } catch (_: Exception) { null }

        /** `{"flags": {key: {"value", "variant"}}, "check_again_in", "etag"}`; malformed entries are skipped. */
        fun fromJson(o: JsonObject, fetchedAt: Long, checkAgainIn: Long? = o.long("check_again_in")): FlagsSnapshot {
            val flags = LinkedHashMap<String, FlagValue>()
            o.objAt("flags")?.forEach { (key, v) ->
                val entry = v as? JsonObject ?: return@forEach
                flags[key] = FlagValue(entry["value"] ?: JsonNull, entry.str("variant"))
            }
            return FlagsSnapshot(flags, o.str("etag"), fetchedAt, checkAgainIn?.takeIf { it >= 0 } ?: DEFAULT_CHECK_SECONDS)
        }
    }
}

/**
 * Feature flags and remote config (backend docs/FEATURE_FLAGS.md). Reads come from the in-memory copy of the last
 * response (persisted per app key) and never block or throw; fetches run on the core's scope.
 */
internal class FlagStore(
    private val api: ApiClient,
    private val kv: KeyValueStore,
    ns: String,
    /** The signed-in app user id (null = anonymous); the cache belongs to one user. */
    private val currentUser: () -> String?,
    /** This device's anonymous id (null right after a logout, until the next session or event). */
    private val anonymousId: () -> String?,
    /** False while the kill switch is on: no fetches. */
    private val enabled: () -> Boolean,
    /** The current analytics session id (exposures are recorded once per key per session). */
    private val sessionId: () -> String?,
    /** Queues an event through the normal event queue. */
    private val record: (String, Map<String, Any?>) -> Unit,
    /** Delivers the new values to the listeners (on the main thread). */
    private val changed: (Map<String, Any?>) -> Unit,
) {
    private val storeKey = "$ns.flags"
    @Volatile var snapshot: FlagsSnapshot = load(); private set
    /** Bumped when the user changes, so a fetch started for the old user doesn't land afterwards. */
    @Volatile private var generation = 0
    /** Above zero between [beginUserChange] and [endUserChange]: nothing is fetched or applied meanwhile. */
    private var changingUser = 0
    private val fetchLock = Mutex()
    private val exposed = HashSet<String>()
    private var exposedSession: String? = null

    private fun load(): FlagsSnapshot {
        val s = FlagsSnapshot.decode(kv.get(storeKey)) ?: return FlagsSnapshot()
        // Fetched for someone else (signed out or switched while the app was closed): never show their values.
        return if (ownsCache(s.user)) s else FlagsSnapshot().also { kv.put(storeKey, null) }
    }

    /**
     * The cache belongs to the current user: saved for them, or for this device's anonymous profile, which merged
     * into them at the first identify (the refetch then saves it under the user id). A logout or user switch replaces
     * the anonymous id, so another user's cache never matches.
     */
    private fun ownsCache(owner: String?): Boolean {
        val user = currentUser()
        if (owner == null) return user == null // written by an older version, for an anonymous user
        return owner == user || owner == anonymousId()
    }

    // --- reads --------------------------------------------------------------------------------------------------

    /**
     * The cached value for [key] through [convert] (null = not cached, or the type doesn't match). Records
     * `snag_flag_exposed` the first time per session a read returns something; a read that falls back to the default
     * records nothing.
     */
    fun <T> read(key: String, convert: (FlagValue) -> T?): T? {
        val f = snapshot.flags[key] ?: return null
        val v = convert(f) ?: return null
        expose(key, f.variant)
        return v
    }

    private fun expose(key: String, variant: String?) {
        val first = synchronized(exposed) {
            val sid = sessionId()
            if (sid != exposedSession) { exposed.clear(); exposedSession = sid }
            exposed.add(key)
        }
        if (first) record(EXPOSURE_EVENT, mapOf("flag" to key, "variant" to variant))
    }

    fun all(): Map<String, Any?> = snapshot.flags.mapValues { plain(it.value.value) }

    // --- fetching -----------------------------------------------------------------------------------------------

    /** Foreground: fetch once `check_again_in` has passed since the last successful fetch. */
    suspend fun refreshIfDue() {
        val s = snapshot
        if (api.clock() >= s.fetchedAt + s.checkAgainInSeconds * 1000) refreshQuietly(onlyIfDue = true)
    }

    /** GET sdk/flags; failures (and the kill switch) keep the cache and are only logged (the next trigger retries). */
    suspend fun refreshQuietly(onlyIfDue: Boolean = false) {
        if (!enabled()) return
        try { refresh(onlyIfDue) } catch (e: Exception) { Log.d { "Couldn't fetch Snag flags: ${e.message}" } }
    }

    /**
     * GET sdk/flags and apply the response. Throws on failure (cache unchanged). Returns the values after it. In the
     * middle of a user change nothing is fetched: the change's own refresh follows.
     */
    suspend fun refresh(onlyIfDue: Boolean = false): Map<String, Any?> {
        if (!enabled()) throw SnagError.Api(503, "sdk_disabled", "Snag is disabled for this app")
        fetchLock.withLock {
            // The user can change while a request is out: that response was the old user's, so fetch again for the
            // new one (a few times at most; an app can't switch users faster than that for long).
            repeat(STALE_RETRIES + 1) {
                val before = snapshot
                // Another trigger fetched while this one waited.
                if (onlyIfDue && api.clock() < before.fetchedAt + before.checkAgainInSeconds * 1000) return all()
                val gen = synchronized(this) { if (changingUser > 0) null else generation } ?: return all()
                val o = api.request("GET", PATH)?.obj() ?: throw SnagError.Decoding("Empty flags response")
                val applied = synchronized(this) {
                    if (gen != generation || changingUser > 0) null
                    else FlagsSnapshot.fromJson(o, api.clock()).copy(user = currentUser() ?: anonymousId()).also {
                        snapshot = it
                        kv.put(storeKey, it.encode())
                    }
                }
                if (applied != null) {
                    // The etag is a hash of the values; compare the values themselves when either side has none.
                    val differs = if (applied.etag != null && before.etag != null) applied.etag != before.etag else applied.flags != before.flags
                    if (differs) changed(all())
                    return all()
                }
            }
        }
        return all()
    }

    /**
     * The user is changing (identify as someone else, logout, delete): forget the old user's values, in memory and on
     * disk, right away. Until the matching [endUserChange], reads return defaults and no fetch is applied, so one
     * user's values never reach another.
     */
    fun beginUserChange() {
        synchronized(this) {
            generation += 1
            changingUser += 1
            snapshot = FlagsSnapshot()
            kv.put(storeKey, null)
        }
        synchronized(exposed) { exposed.clear(); exposedSession = null }
    }

    /** The new user's session is in place (or the change failed): the next [refresh] fetches their values. */
    fun endUserChange() = synchronized(this) {
        generation += 1
        changingUser = maxOf(0, changingUser - 1)
    }

    /**
     * The anonymous user is being identified: the cached values stay (the anonymous profile merges into the user),
     * but a fetch already on its way is discarded, so an anonymous response can't land after identify.
     */
    fun invalidateFetches() = synchronized(this) { generation += 1 }

    companion object {
        const val PATH = "sdk/flags"
        const val EXPOSURE_EVENT = "snag_flag_exposed"
        /** How many times one refresh fetches again after its response turned out to be a previous user's. */
        const val STALE_RETRIES = 2

        // --- type matching (FEATURE_FLAGS.md "Type match") ------------------------------------------------------

        fun boolOf(v: JsonElement): Boolean? =
            (v as? JsonPrimitive)?.takeIf { it !is JsonNull && !it.isString }?.content?.let {
                when (it) { "true" -> true; "false" -> false; else -> null }
            }

        fun stringOf(v: JsonElement): String? = (v as? JsonPrimitive)?.takeIf { it !is JsonNull && it.isString }?.content

        /** A JSON number (not a string, bool or null). */
        fun numberOf(v: JsonElement): BigDecimal? {
            val p = v as? JsonPrimitive ?: return null
            if (p is JsonNull || p.isString) return null
            return p.content.toBigDecimalOrNull()
        }

        /** Integral JSON numbers only (`3` and `3.0`, not `3.5`), within the type's range. */
        fun longOf(v: JsonElement): Long? = numberOf(v)?.let { n ->
            try { n.longValueExact() } catch (_: ArithmeticException) { null }
        }

        fun intOf(v: JsonElement): Int? = longOf(v)?.takeIf { it in Int.MIN_VALUE..Int.MAX_VALUE }?.toInt()

        fun doubleOf(v: JsonElement): Double? = numberOf(v)?.toDouble()?.takeIf { it.isFinite() }

        /** JSON object/array as org.json, else null. */
        fun jsonOf(v: JsonElement): Any? = when (v) {
            is JsonObject -> org.json.JSONObject(v.toString())
            is JsonArray -> org.json.JSONArray(v.toString())
            else -> null
        }

        /** For [all]: strings, booleans, Int/Long/Double, org.json objects and arrays, or null. */
        fun plain(v: JsonElement): Any? = when (v) {
            is JsonObject, is JsonArray -> jsonOf(v)
            is JsonNull -> null
            is JsonPrimitive -> stringOf(v) ?: boolOf(v) ?: intOf(v) ?: longOf(v) ?: doubleOf(v)
        }
    }
}
