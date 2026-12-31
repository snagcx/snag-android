package cx.snag.internal

import cx.snag.SnagError
import cx.snag.SnagJson
import cx.snag.str
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import okhttp3.Call
import okhttp3.Callback
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/** Supplies the user token and can reopen the session after a 401. */
internal interface TokenProvider {
    /** Bumped by logout and user switches; a request is only re-authenticated for the identity that sent it. */
    val generation: Int
    suspend fun ready(): String
    /** Throws [IdentityChanged] when the identity is no longer [generation]. */
    suspend fun reauthenticate(generation: Int, rejected: String?): String
}

/** The identity changed (logout, user switch) while a request for the previous one was in flight. */
internal class IdentityChanged : Exception("The Snag user changed while this request was in flight")

internal class ApiClient(baseUrl: String, private val appKey: String, private val sdkVersion: String,
                         val http: OkHttpClient = defaultHttp()) {
    val base: String = baseUrl.trimEnd('/')
    var tokens: TokenProvider? = null
    var clock: () -> Long = System::currentTimeMillis

    /** Kill switch: while true every request except [CONFIG_PATH] fails locally with 503 `sdk_disabled`. */
    @Volatile var dormant = false
    /** Set when the SDK instance that owns this client is shut down (a second `configure`): nothing more is sent. */
    @Volatile var retired = false
    /** Retry-After pause: until this time every request except [CONFIG_PATH] fails locally with `paused`. */
    @Volatile var pausedUntil = 0L; private set
    @Volatile private var pausedStatus = 503
    /** Called when a response says the SDK is disabled (503 `sdk_disabled`), with the Retry-After in seconds. */
    var onDisabled: ((retryAfterSeconds: Long) -> Unit)? = null

    fun pauseRemainingMs(): Long = maxOf(0L, pausedUntil - clock())

    companion object {
        private val JSON = "application/json".toMediaType()
        const val CONFIG_PATH = "sdk/config"
        const val MAX_RETRY_AFTER_SECONDS = 3600L

        /** Retry-After as seconds (integer or HTTP date), capped at an hour. Null if missing or unparseable. */
        fun parseRetryAfter(value: String?, now: Long): Long? {
            val v = value?.trim()?.takeIf { it.isNotEmpty() } ?: return null
            val secs = v.toLongOrNull() ?: try {
                val date = java.time.ZonedDateTime.parse(v, java.time.format.DateTimeFormatter.RFC_1123_DATE_TIME)
                Math.floorDiv(date.toInstant().toEpochMilli() - now + 999, 1000L)
            } catch (_: Exception) { return null }
            return secs.coerceIn(0L, MAX_RETRY_AFTER_SECONDS)
        }
        fun defaultHttp(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS).readTimeout(30, TimeUnit.SECONDS).writeTimeout(30, TimeUnit.SECONDS)
            .pingInterval(0, TimeUnit.SECONDS).build()
    }

    fun url(path: String) = "$base/v1/$path"

    /**
     * JSON request. Returns null for 204/empty bodies. With [generation] (the identity the body was made for) it is
     * only sent as that identity: after a logout or user switch it throws [IdentityChanged] instead of going out
     * with the next user's token.
     */
    suspend fun request(method: String, path: String, body: JsonElement? = null, auth: Boolean = true,
                        generation: Int? = null): JsonElement? {
        val payload = body?.let { SnagJson.encodeToString(JsonElement.serializer(), it).toRequestBody(JSON) }
            ?: if (method in setOf("POST", "PUT", "PATCH")) "{}".toRequestBody(JSON) else null
        return send(method, path, payload, auth, retryAuth = true, timeoutSeconds = 30, expect = generation)
    }

    /** JSON request sent with [token] (a signed-out identity's events); never re-authenticated. */
    suspend fun requestAs(token: String, method: String, path: String, body: JsonElement? = null): JsonElement? {
        val payload = body?.let { SnagJson.encodeToString(JsonElement.serializer(), it).toRequestBody(JSON) }
            ?: if (method in setOf("POST", "PUT", "PATCH")) "{}".toRequestBody(JSON) else null
        return send(method, path, payload, auth = true, retryAuth = false, timeoutSeconds = 30, token = token)
    }

    /** Multipart upload with a single `file` part. [generation]: as in [request]. */
    suspend fun upload(path: String, bytes: ByteArray, filename: String, mimeType: String, generation: Int? = null): JsonElement? {
        val part = bytes.toRequestBody(mimeType.toMediaType())
        val body = MultipartBody.Builder().setType(MultipartBody.FORM)
            .addFormDataPart("file", filename.replace("\"", ""), part).build()
        return send("POST", path, body, auth = true, retryAuth = true, timeoutSeconds = 120, expect = generation)
    }

    private suspend fun send(method: String, path: String, body: RequestBody?, auth: Boolean, retryAuth: Boolean,
                             timeoutSeconds: Long, token: String? = null, expect: Int? = null): JsonElement? {
        if (retired) throw SnagError.NotConfigured()
        if (path.substringBefore('?') != CONFIG_PATH) {
            if (dormant) throw SnagError.Api(503, "sdk_disabled", "Snag is disabled for this app")
            if (clock() < pausedUntil) throw SnagError.Api(pausedStatus, "paused", "Snag requests are paused (Retry-After)")
        }
        val generation = expect ?: tokens?.generation ?: 0
        val tok = if (auth) token ?: (tokens ?: throw SnagError.NotConfigured()).ready() else null
        // Checked after the token is in hand: generations only go up, so an unchanged one means the token is this
        // identity's. Otherwise the body was made for a user who has since signed out.
        if (expect != null && token == null && tokens?.generation != expect) throw IdentityChanged()
        val req = Request.Builder().url(url(path)).method(method, body)
            .header("X-Snag-App-Key", appKey).header("X-Snag-SDK", "snag-android/$sdkVersion")
            .header("Accept", "application/json")
            .apply { tok?.let { header("X-Snag-User-Token", it) } }.build()
        val client = if (timeoutSeconds == 30L) http else http.newBuilder()
            .readTimeout(timeoutSeconds, TimeUnit.SECONDS).writeTimeout(timeoutSeconds, TimeUnit.SECONDS).build()
        val (status, text, retryAfterHeader) = try { client.newCall(req).await() } catch (e: IOException) {
            throw SnagError.Network(e.message ?: "Network error")
        }
        if (status == 429 || status == 503) {
            val now = clock()
            val retryAfter = parseRetryAfter(retryAfterHeader, now)
            if (status == 503 && errorCode(text) == "sdk_disabled") {
                dormant = true
                onDisabled?.invoke(retryAfter ?: MAX_RETRY_AFTER_SECONDS)
            } else if (retryAfter != null && retryAfter > 0) {
                val until = now + retryAfter * 1000
                if (until > pausedUntil) { pausedUntil = until; pausedStatus = status }
            }
        }
        if (status == 401 && auth && retryAuth) {
            val code = errorCode(text)
            if (code != "identity_verification_failed") {
                val fresh = tokens!!.reauthenticate(generation, tok)
                return send(method, path, body, auth, retryAuth = false, timeoutSeconds = timeoutSeconds, token = fresh)
            }
        }
        if (status !in 200..299) {
            val err = try { (SnagJson.parseToJsonElement(text) as? JsonObject)?.get("error") as? JsonObject } catch (_: Exception) { null }
            throw SnagError.Api(status, err?.str("code") ?: "http_$status", err?.str("message") ?: "HTTP $status")
        }
        if (text.isBlank()) return null
        return try { SnagJson.parseToJsonElement(text) } catch (e: Exception) { throw SnagError.Decoding(e.message ?: "Bad JSON") }
    }

    private fun errorCode(text: String): String? = try {
        ((SnagJson.parseToJsonElement(text) as? JsonObject)?.get("error") as? JsonObject)?.str("code")
    } catch (_: Exception) { null }
}

internal data class HttpResult(val status: Int, val body: String, val retryAfter: String?)

internal suspend fun Call.await(): HttpResult = suspendCancellableCoroutine { cont ->
    cont.invokeOnCancellation { cancel() }
    enqueue(object : Callback {
        override fun onFailure(call: Call, e: IOException) { if (cont.isActive) cont.resumeWithException(e) }
        override fun onResponse(call: Call, response: Response) {
            response.use {
                val text = try { it.body?.string() ?: "" } catch (e: IOException) {
                    if (cont.isActive) cont.resumeWithException(e); return
                }
                if (cont.isActive) cont.resume(HttpResult(it.code, text, it.header("Retry-After")))
            }
        }
    })
}
