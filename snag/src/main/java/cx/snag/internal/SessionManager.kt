package cx.snag.internal

import cx.snag.SnagError
import cx.snag.SnagRemoteSettings
import cx.snag.SnagTraits
import cx.snag.SnagUser
import cx.snag.int
import cx.snag.objAt
import cx.snag.str
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** Owns the SDK session: opening, resuming from the stored token, identify, reset and re-auth. */
internal class SessionManager(
    private val api: ApiClient,
    val identity: Identity,
    private val deviceInfo: (deviceId: String?) -> JsonObject,
) : TokenProvider {
    @Volatile var token: String? = null; private set
    @Volatile var user: SnagUser? = null; private set
    @Volatile var settings: SnagRemoteSettings = SnagRemoteSettings.EMPTY; private set

    /** Called after every applied session/identify response. */
    var onApplied: ((user: SnagUser, userChanged: Boolean, unread: Int?) -> Unit)? = null

    private val lock = Mutex()
    @Volatile private var inFlight: CompletableDeferred<String>? = null

    init { api.tokens = this }

    override suspend fun ready(): String {
        token?.let { return it }
        identity.anonymousId?.let { anon -> identity.token(anon)?.let { token = it; return it } }
        return open()
    }

    override suspend fun reauthenticate(): String {
        if (inFlight == null) token = null
        return open()
    }

    /** POST sdk/session. Concurrent callers share one request. */
    suspend fun open(): String {
        val (deferred, owner) = lock.withLock {
            inFlight?.let { it to false } ?: CompletableDeferred<String>().also { inFlight = it }.let { it to true }
        }
        if (!owner) return deferred.await()
        try {
            val anon = identity.ensureAnonymousId()
            val body = buildJsonObject {
                put("anonymous_id", anon)
                identity.userId?.let { put("user_id", it) }
                identity.userHash?.let { put("user_hash", it) }
                put("device", deviceInfo(identity.deviceId))
            }
            val res = api.request("POST", "sdk/session", body, auth = false) as? JsonObject
                ?: throw SnagError.Decoding("Empty session response")
            val tok = apply(res)
            deferred.complete(tok)
            return tok
        } catch (e: Throwable) {
            deferred.completeExceptionally(e)
            throw e
        } finally {
            lock.withLock { if (inFlight === deferred) inFlight = null }
        }
    }

    suspend fun identify(userId: String, userHash: String?, traits: SnagTraits?): SnagUser {
        val stored = identity.userId
        if (stored != null && stored != userId) reset()
        ready()
        val body = buildJsonObject {
            put("user_id", userId)
            userHash?.let { put("user_hash", it) }
            traits?.takeUnless { it.isEmpty }?.let { put("traits", it.toJson()) }
        }
        val res = api.request("POST", "sdk/identify", body) as? JsonObject ?: throw SnagError.Decoding("Empty identify response")
        identity.userId = userId
        identity.userHash = userHash
        apply(res)
        return user!!
    }

    suspend fun setTraits(traits: SnagTraits): SnagUser {
        val res = api.request("PATCH", "sdk/user", traits.toJson()) as? JsonObject ?: throw SnagError.Decoding("Empty user")
        val u = SnagUser.from(res).let { if (it.appAccountToken == null) it.copy(appAccountToken = user?.appAccountToken) else it }
        val changed = u != user
        user = u
        if (changed) onApplied?.invoke(u, true, null)
        return u
    }

    /** Forget the current identity and open a fresh anonymous session. */
    suspend fun reset() {
        identity.clear()
        token = null
        user = null
        open()
    }

    /** Store the token/user/settings from a session-shaped response. Returns the token. */
    fun apply(res: JsonObject): String {
        val tok = res.str("token") ?: throw SnagError.Decoding("Session response has no token")
        token = tok
        identity.anonymousId?.let { identity.setToken(it, tok) }
        res.str("device_id")?.takeIf { it.isNotEmpty() }?.let { identity.deviceId = it }
        val u = res.objAt("user")?.let { SnagUser.from(it) }
        res.objAt("settings")?.let { settings = SnagRemoteSettings.from(it) }
        val changed = u != null && u != user
        if (u != null) user = u
        if (u != null) onApplied?.invoke(u, changed, res.int("unread_count"))
        return tok
    }

    @Suppress("unused") private fun JsonElement?.asObj() = this as? JsonObject
}
