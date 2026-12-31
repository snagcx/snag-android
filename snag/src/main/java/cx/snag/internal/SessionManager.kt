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
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * Owns the SDK session: opening, resuming from the stored token, identify, retire and re-auth.
 *
 * Every logout or user switch bumps [generation] (see [retire]). A response for an older generation is discarded,
 * so a late reply can never bring back the previous user or store their token under the new identity
 * (docs/IDENTITY_LIFECYCLE.md).
 */
internal class SessionManager(
    private val api: ApiClient,
    val identity: Identity,
    private val deviceInfo: (deviceId: String?) -> JsonObject,
) : TokenProvider {
    @Volatile var token: String? = null; private set
    @Volatile var user: SnagUser? = null; private set
    @Volatile var settings: SnagRemoteSettings = SnagRemoteSettings.EMPTY; private set
    @Volatile override var generation = 0; private set

    /** Called after every applied session/identify response. */
    var onApplied: ((user: SnagUser, userChanged: Boolean, unread: Int?) -> Unit)? = null
    /** Called after every applied session/identify response (a session opened or changed), with the device id. */
    var onOpened: ((deviceId: String?) -> Unit)? = null

    private val lock = Mutex()
    private companion object { const val READY_RETRIES = 2 }
    private class Opening(val generation: Int, val result: CompletableDeferred<String>)
    @Volatile private var inFlight: Opening? = null

    init { api.tokens = this }

    override suspend fun ready(): String {
        token?.let { return it }
        // The generation and the anonymous id are read together, and the saved token is installed only if both are
        // still current: retire() changes them under this same lock, so the previous user's saved token can't be
        // picked up for the next identity.
        val (g, anon) = synchronized(this) { generation to identity.anonymousId }
        if (anon != null) identity.token(anon)?.let { t ->
            val mine = synchronized(this) { (generation == g && identity.anonymousId == anon).also { if (it) token = t } }
            if (mine) return t
        }
        // A logout or user switch can land while the session is opening: that response was for the previous
        // identity, so open again for the current one instead of failing the caller.
        repeat(READY_RETRIES) {
            try { return open() } catch (_: IdentityChanged) { }
        }
        return open()
    }

    override suspend fun reauthenticate(generation: Int, rejected: String?): String {
        if (this.generation != generation) throw IdentityChanged()
        // Someone else already replaced the rejected token for this identity: use theirs.
        token?.let { if (it != rejected) return it }
        if (inFlight?.generation != generation) {
            synchronized(this) { if (this.generation == generation) token = null }
            identity.anonymousId?.let { a -> if (identity.token(a) == rejected) identity.setToken(a, null) }
        }
        val t = open()
        if (this.generation != generation) throw IdentityChanged()
        return t
    }

    /**
     * Logout or a user switch, synchronously: a new generation, no token and no cached user. The old identity
     * keeps its stored token as a retired identity, for the events it queued.
     */
    fun retire() = synchronized(this) {
        generation += 1
        token = null
        user = null
        identity.retire()
        inFlight = null
    }

    /**
     * A token for a retired identity that never got one (signed out before any session opened, e.g. offline): opens
     * a session as that identity, only to send the events it queued. Never touches the current session.
     */
    suspend fun tokenForRetired(r: RetiredIdentity): String {
        identity.token(r.anonymousId)?.let { return it }
        val body = buildJsonObject {
            put("anonymous_id", r.anonymousId)
            r.userId?.let { put("user_id", it) }
            identity.retiredHash(r.anonymousId)?.let { put("user_hash", it) }
            put("device", deviceInfo(null))
        }
        val res = api.request("POST", "sdk/session", body, auth = false) as? JsonObject
            ?: throw SnagError.Decoding("Empty session response")
        val tok = res.str("token") ?: throw SnagError.Decoding("Session response has no token")
        identity.setToken(r.anonymousId, tok)
        return tok
    }

    /** POST sdk/session for the current identity. Concurrent callers for the same identity share one request. */
    suspend fun open(): String {
        val g = generation
        val (opening, owner) = lock.withLock {
            inFlight?.takeIf { it.generation == g }?.let { it to false }
                ?: Opening(g, CompletableDeferred()).also { inFlight = it }.let { it to true }
        }
        if (!owner) return opening.result.await()
        try {
            val tok = openOnce(g)
            opening.result.complete(tok)
            return tok
        } catch (e: Throwable) {
            opening.result.completeExceptionally(e)
            throw e
        } finally {
            lock.withLock { if (inFlight === opening) inFlight = null }
        }
    }

    private suspend fun openOnce(g: Int): String {
        val anon = identity.ensureAnonymousId()
        val userId = identity.userId
        val pending = identity.pendingIdentify?.takeIf { it.userId == userId }
        val body = buildJsonObject {
            put("anonymous_id", anon)
            userId?.let { put("user_id", it) }
            identity.userHash?.let { put("user_hash", it) }
            pending?.traits?.takeIf { it.isNotEmpty() }?.let { put("traits", it) }
            put("device", deviceInfo(identity.deviceId))
        }
        val res = try {
            api.request("POST", "sdk/session", body, auth = false) as? JsonObject
                ?: throw SnagError.Decoding("Empty session response")
        } catch (e: SnagError.Api) {
            if (userId != null && (e.status == 401 || e.status == 403) && e.code == "identity_verification_failed") {
                // A saved login the server refuses (wrong user hash): continue anonymously rather than never opening.
                Log.e { "Snag rejected the saved user's hash; continuing anonymously. Call identify() with a valid hash." }
                if (generation == g && identity.userId == userId) {
                    identity.userId = null; identity.userHash = null; identity.pendingIdentify = null
                }
                return openOnce(g)
            }
            throw e
        }
        val tok = apply(res, g, anon)
        if (userId != null && identity.pendingIdentify?.userId == userId) identity.pendingIdentify = null
        return tok
    }

    /**
     * Identify on the current session. [SnagCore] has already stored the user id and hash (and retired the previous
     * identity on a switch), so if this fails offline the next session opens as this user anyway. [g] is the
     * identity when identify() was called: if another identity call came after it, this one gives up.
     */
    suspend fun identify(userId: String, userHash: String?, traits: JsonObject?, g: Int = generation): SnagUser {
        fun current() = generation == g && identity.userId == userId
        fun forget() { if (current()) { identity.userId = null; identity.userHash = null; identity.pendingIdentify = null } }
        if (!current()) throw IdentityChanged()
        val anon = identity.ensureAnonymousId()
        ready()
        if (!current()) throw IdentityChanged()
        val body = buildJsonObject {
            put("user_id", userId)
            userHash?.let { put("user_hash", it) }
            traits?.takeIf { it.isNotEmpty() }?.let { put("traits", it) }
        }
        val res = try {
            api.request("POST", "sdk/identify", body, generation = g) as? JsonObject ?: throw SnagError.Decoding("Empty identify response")
        } catch (e: SnagError.Api) {
            if (e.status == 401 && e.code == "identity_verification_failed") { forget(); throw e }
            if (e.status in 400..499 && e.status !in setOf(401, 408, 429)) {
                forget()
                throw SnagError.Api(e.status, "identify_rejected", "Snag rejected identify(userId): ${e.message}")
            }
            throw e
        }
        apply(res, g, anon)
        if (identity.pendingIdentify?.userId == userId) identity.pendingIdentify = null
        return user ?: throw SnagError.Decoding("Identify response has no user")
    }

    /** A login saved while offline whose session is already open: send it now (before a flush). */
    suspend fun resumePendingIdentify() {
        val p = identity.pendingIdentify ?: return
        if (p.userId != identity.userId || token == null) return
        runCatching { identify(p.userId, identity.userHash, p.traits) }
    }

    suspend fun setTraits(traits: SnagTraits, g: Int = generation): SnagUser {
        if (generation != g) throw IdentityChanged()
        val res = api.request("PATCH", "sdk/user", traits.toJson(), generation = g) as? JsonObject ?: throw SnagError.Decoding("Empty user")
        val changed: Boolean
        val u: SnagUser
        synchronized(this) {
            if (generation != g) throw IdentityChanged()
            u = SnagUser.from(res).let { if (it.appAccountToken == null) it.copy(appAccountToken = user?.appAccountToken) else it }
            changed = u != user
            user = u
        }
        if (changed) onApplied?.invoke(u, true, null)
        return u
    }

    /**
     * Store the token/user/settings from a session-shaped response for identity [g] / [anon]. Throws
     * [IdentityChanged] if the identity moved on meanwhile. Returns the token.
     */
    fun apply(res: JsonObject, g: Int = generation, anon: String? = identity.anonymousId): String {
        val tok = res.str("token") ?: throw SnagError.Decoding("Session response has no token")
        val u = res.objAt("user")?.let { SnagUser.from(it) }
        val changed: Boolean
        synchronized(this) {
            if (generation != g || identity.anonymousId != anon) throw IdentityChanged()
            token = tok
            anon?.let { identity.setToken(it, tok) }
            res.str("device_id")?.takeIf { it.isNotEmpty() }?.let { identity.deviceId = it }
            res.objAt("settings")?.let { settings = SnagRemoteSettings.from(it) }
            changed = u != null && u != user
            if (u != null) user = u
        }
        if (u != null) onApplied?.invoke(u, changed, res.int("unread_count"))
        onOpened?.invoke(identity.deviceId)
        return tok
    }
}
