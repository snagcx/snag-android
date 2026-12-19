package cx.snag.internal

import android.content.Context
import android.content.SharedPreferences
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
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
    var userHash: String?
        get() = kv.get("$ns.user_hash")
        set(v) = kv.put("$ns.user_hash", v)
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

    fun ensureAnonymousId(): String = anonymousId ?: ("anon_" + java.util.UUID.randomUUID().toString().replace("-", "").lowercase())
        .also { anonymousId = it }

    fun token(anon: String): String? = secrets.get("$ns.$anon")
    fun setToken(anon: String, token: String?) = secrets.put("$ns.$anon", token)

    /** Forget who this is (not the push token). */
    fun clear() {
        anonymousId?.let { setToken(it, null) }
        anonymousId = null; deviceId = null; userId = null; userHash = null
    }
}
