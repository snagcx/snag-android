package cx.snag.internal

import android.content.Context
import android.content.SharedPreferences
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import cx.snag.SnagJson
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.JsonObject
import java.security.KeyStore
import java.util.concurrent.ConcurrentHashMap
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** Plain key/value store for identifiers (not credentials). */
internal interface KeyValueStore {
    fun get(key: String): String?
    fun put(key: String, value: String?)
}

/** Store for credentials (the user token). Encrypted with an Android Keystore key on device. */
internal interface SecretStore {
    fun get(key: String): String?
    fun put(key: String, value: String?)
}

internal class MemoryStore : KeyValueStore, SecretStore {
    private val map = ConcurrentHashMap<String, String>()
    override fun get(key: String) = map[key]
    override fun put(key: String, value: String?) { if (value == null) map.remove(key) else map[key] = value }
}

internal class PrefsStore(context: Context, name: String = "cx.snag.sdk") : KeyValueStore {
    private val prefs: SharedPreferences = context.getSharedPreferences(name, Context.MODE_PRIVATE)
    override fun get(key: String): String? = prefs.getString(key, null)
    override fun put(key: String, value: String?) {
        prefs.edit().apply { if (value == null) remove(key) else putString(key, value) }.apply()
    }
}

/** AES-GCM with a non-exportable AndroidKeyStore key; ciphertext lives in its own prefs file (excluded from backup). */
internal class KeystoreSecretStore(context: Context) : SecretStore {
    private val prefs = context.getSharedPreferences("cx.snag.sdk.secure", Context.MODE_PRIVATE)
    private val alias = "cx.snag.sdk.token-key"

    private fun key(): SecretKey {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (ks.getEntry(alias, null) as? KeyStore.SecretKeyEntry)?.let { return it.secretKey }
        val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        gen.init(KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256).build())
        return gen.generateKey()
    }

    override fun get(key: String): String? {
        val blob = prefs.getString(key, null) ?: return null
        return try {
            val raw = Base64.decode(blob, Base64.NO_WRAP)
            val c = Cipher.getInstance("AES/GCM/NoPadding")
            c.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, raw, 0, 12))
            String(c.doFinal(raw, 12, raw.size - 12), Charsets.UTF_8)
        } catch (e: Exception) {
            Log.w { "Couldn't read the stored session; a new one will be opened (${e.javaClass.simpleName})" }
            prefs.edit().remove(key).apply()
            null
        }
    }

    override fun put(key: String, value: String?) {
        if (value == null) { prefs.edit().remove(key).apply(); return }
        try {
            val c = Cipher.getInstance("AES/GCM/NoPadding")
            c.init(Cipher.ENCRYPT_MODE, key())
            val out = c.iv + c.doFinal(value.toByteArray(Charsets.UTF_8))
            prefs.edit().putString(key, Base64.encodeToString(out, Base64.NO_WRAP)).apply()
        } catch (e: Exception) {
            Log.w { "Couldn't store the session securely (${e.javaClass.simpleName}); it will be reopened next launch" }
        }
    }
}

/** Identity keys, namespaced by the last 12 characters of the app key (same names as iOS). */
internal class Identity(private val kv: KeyValueStore, private val secrets: SecretStore, appKey: String) {
    /** Last 12 characters of the app key; also names the event queue file. */
    val suffix: String = appKey.takeLast(12)
    val ns = "snag.$suffix"

    var anonymousId: String?
        get() = kv.get("$ns.anonymous_id")
        set(v) = kv.put("$ns.anonymous_id", v)
    var deviceId: String?
        get() = kv.get("$ns.device_id")
        set(v) = kv.put("$ns.device_id", v)
    var userId: String?
        get() = kv.get("$ns.user_id")
        set(v) = kv.put("$ns.user_id", v)
    /** Kept with the credentials (encrypted on device). Older versions stored it in plain prefs: moved on read. */
    var userHash: String?
        get() {
            secrets.get("$ns.user_hash")?.let { return it }
            val legacy = kv.get("$ns.user_hash") ?: return null
            userHash = legacy
            return legacy
        }
        set(v) {
            secrets.put("$ns.user_hash", v)
            // If the encrypted store couldn't keep it, fall back to plain prefs rather than lose the login.
            kv.put("$ns.user_hash", if (v != null && secrets.get("$ns.user_hash") != v) v else null)
        }
    var pushToken: String?
        get() = kv.get("$ns.push_token")
        set(v) = kv.put("$ns.push_token", v)
    /** Cached remote config (`GET /v1/sdk/config`), as JSON. Not cleared on logout. */
    var sdkConfig: String?
        get() = kv.get("$ns.sdk_config")
        set(v) = kv.put("$ns.sdk_config", v)

    /** Play Install Referrer claim: "done", or the number of failed attempts so far. Not cleared on logout. */
    var installReferrer: String?
        get() = kv.get("$ns.install_referrer")
        set(v) = kv.put("$ns.install_referrer", v)

    /** Set by the first `app_opened` on this install (its `first_open`). Not cleared on logout. */
    var appOpenedBefore: Boolean
        get() = kv.get("$ns.app_opened") == "1"
        set(v) = kv.put("$ns.app_opened", if (v) "1" else null)

    /** The user's answer from `Snag.setAnalyticsEnabled`; null until the app has called it. Not cleared on logout. */
    var analyticsChoice: Boolean?
        get() = kv.get("$ns.analytics_choice")?.let { it == "1" }
        set(v) = kv.put("$ns.analytics_choice", v?.let { if (it) "1" else "0" })

    /** Synchronized: the session opening at launch and the first track() must agree on one id. */
    @Synchronized fun ensureAnonymousId(): String = anonymousId
        ?: ("anon_" + java.util.UUID.randomUUID().toString().replace("-", "").lowercase()).also { anonymousId = it }

    fun token(anon: String): String? = secrets.get("$ns.$anon")
    fun setToken(anon: String, token: String?) = secrets.put("$ns.$anon", token)

    /** An `identify` saved before it was sent (offline): completed when a session opens. Cleared once accepted. */
    var pendingIdentify: PendingIdentify?
        get() = kv.get("$ns.pending_identify")?.let {
            try { SnagJson.decodeFromString(PendingIdentify.serializer(), it) } catch (_: Exception) { null }
        }
        set(v) = kv.put("$ns.pending_identify", v?.let { SnagJson.encodeToString(PendingIdentify.serializer(), it) })

    /** Identities retired by logout or a user switch whose queued events haven't been sent yet. */
    var retiredIdentities: List<RetiredIdentity>
        get() = kv.get("$ns.retired")?.let {
            try { SnagJson.decodeFromString(ListSerializer(RetiredIdentity.serializer()), it) } catch (_: Exception) { null }
        } ?: emptyList()
        set(v) = kv.put("$ns.retired", v.takeIf { it.isNotEmpty() }?.let {
            SnagJson.encodeToString(ListSerializer(RetiredIdentity.serializer()), it)
        })

    /**
     * Logout or a user switch: forget who this is (not the push token). The old identity's token is kept, as a
     * retired identity, so the events it queued still go out as that user (docs/IDENTITY_LIFECYCLE.md).
     */
    @Synchronized fun retire(now: Long = System.currentTimeMillis()) {
        anonymousId?.let { a ->
            // Kept even without a token (never got a session): one is opened for its events when they're sent.
            retiredIdentities = retiredIdentities.filter { it.anonymousId != a } + RetiredIdentity(a, now, userId)
            userHash?.let { secrets.put("$ns.retired_hash.$a", it) }
        }
        anonymousId = null; deviceId = null; userId = null; userHash = null; pendingIdentify = null
    }

    /**
     * Push detaches that failed at logout (offline, paused), with the signed-out user's token, kept with the
     * credentials until they go through.
     */
    var pendingPushDetach: List<PendingPushDetach>
        get() = secrets.get("$ns.push_detach")?.let {
            try { SnagJson.decodeFromString(ListSerializer(PendingPushDetach.serializer()), it) } catch (_: Exception) { null }
        } ?: emptyList()
        set(v) = secrets.put("$ns.push_detach", v.takeIf { it.isNotEmpty() }?.let {
            SnagJson.encodeToString(ListSerializer(PendingPushDetach.serializer()), it)
        })

    fun retiredHash(anon: String): String? = secrets.get("$ns.retired_hash.$anon")

    /** A retired identity is done with (events sent or expired): delete its token and saved hash. */
    fun forgetRetired(anon: String) {
        setToken(anon, null)
        secrets.put("$ns.retired_hash.$anon", null)
    }

    /** Forget who this is and delete their token too (the user was erased). */
    fun clear() {
        anonymousId?.let { setToken(it, null) }
        anonymousId = null; deviceId = null; userId = null; userHash = null; pendingIdentify = null
    }
}

@Serializable
internal data class RetiredIdentity(
    @SerialName("anonymous_id") val anonymousId: String,
    @SerialName("retired_at") val retiredAt: Long,
    @SerialName("user_id") val userId: String? = null,
)

@Serializable
internal data class PendingIdentify(@SerialName("user_id") val userId: String, val traits: JsonObject? = null)

@Serializable
internal data class PendingPushDetach(val token: String, val at: Long)
