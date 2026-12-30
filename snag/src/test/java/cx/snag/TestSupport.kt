package cx.snag

import cx.snag.internal.Log
import cx.snag.internal.MemoryStore
import cx.snag.internal.SnagCore
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList

/** A scripted Snag API. Routes are "METHOD /v1/path" (no query); responses can be queued per route. */
class FakeApi(port: Int = 0) {
    data class Req(val method: String, val path: String, val headers: okhttp3.Headers, val body: String) {
        val json: JsonObject? get() = runCatching { SnagJson.parseToJsonElement(body) as JsonObject }.getOrNull()
        val token: String? get() = headers["X-Snag-User-Token"]
    }

    val server = MockWebServer()
    val requests = CopyOnWriteArrayList<Req>()
    private val routes = mutableMapOf<String, ArrayDeque<MockResponse>>()
    private val sticky = mutableMapOf<String, MockResponse>()
    var tokenCounter = 0
    /** When set, every request gets this response (e.g. an outage). */
    @Volatile var all: MockResponse? = null
    /** When set and it answers, decides the response from the request (checked after [all]). */
    @Volatile var handler: ((Req) -> MockResponse?)? = null

    init {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path!!.substringBefore('?')
                val key = "${request.method} $path"
                val req = Req(request.method!!, request.path!!, request.headers, request.body.readUtf8())
                requests += req
                all?.let { return it }
                handler?.invoke(req)?.let { return it }
                synchronized(routes) { routes[key]?.removeFirstOrNull()?.let { return it } }
                sticky[key]?.let { return it }
                if (key == "POST /v1/sdk/session" || key == "POST /v1/sdk/identify") return session(key == "POST /v1/sdk/identify")
                return when (request.method) {
                    "GET" -> json(200, "{}")
                    else -> MockResponse().setResponseCode(204)
                }
            }
        }
        server.start(port)
    }

    val url: String get() = server.url("/").toString().trimEnd('/')

    fun session(identified: Boolean = false, userId: String? = null, euId: String = "eu_1", appAccountToken: String? = null): MockResponse {
        tokenCounter += 1
        val body = buildJsonObject {
            put("token", "tok_$tokenCounter"); put("device_id", "dev_1")
            put("user", buildJsonObject {
                put("id", euId); userId?.let { put("user_id", it) }; appAccountToken?.let { put("app_account_token", it) }; put("anonymous", !identified); put("email", if (identified) "u@x.co" else "")
            })
            put("settings", buildJsonObject { put("team_name", "Stillwater"); put("theme", buildJsonObject { put("primary_color", "#112233") }) })
            put("unread_count", 0)
        }
        return json(200, body.toString())
    }

    fun json(code: Int, body: String) = MockResponse().setResponseCode(code).setHeader("Content-Type", "application/json").setBody(body)
    fun error(code: Int, errCode: String) = json(code, """{"error":{"code":"$errCode","message":"$errCode"}}""")

    fun enqueue(route: String, vararg responses: MockResponse) = synchronized(routes) { routes.getOrPut(route) { ArrayDeque() }.addAll(responses) }
    fun always(route: String, response: MockResponse) { sticky[route] = response }

    fun calls(route: String): List<Req> {
        val (m, p) = route.split(" ", limit = 2)
        return requests.filter { it.method == m && it.path.substringBefore('?') == p }
    }

    fun close() = server.shutdown()
}

internal class TestEnv(val api: FakeApi = FakeApi(), options: SnagOptions = SnagOptions(), appKey: String = "pk_test_abcdefghijkl") {
    val kv = MemoryStore()
    val secrets = MemoryStore()
    val dir: File = Files.createTempDirectory("snagtest").toFile()
    val core = make(options, appKey)

    fun make(options: SnagOptions = SnagOptions(), appKey: String = "pk_test_abcdefghijkl", appUpdatedSinceInstall: Boolean = false): SnagCore {
        Log.sink = { _, _ -> }
        val c = SnagCore(appKey, options.copy(apiUrl = api.url), kv, secrets, dir,
            { deviceId -> buildJsonObject { put("platform", "android"); put("sdk_version", "test"); deviceId?.let { put("device_id", it) } } },
            { it.run() }, appVersion = "2.4.0", appUpdatedSinceInstall = appUpdatedSinceInstall)
        Snag.core = c
        return c
    }

    fun close() { core.shutdown(); api.close(); Snag.core = null }
}

/** Polls until [check] passes (async SDK work), failing after [timeoutMs]. */
fun eventually(timeoutMs: Long = 4000, check: () -> Unit) {
    val end = System.currentTimeMillis() + timeoutMs
    var last: Throwable? = null
    while (System.currentTimeMillis() < end) {
        try { check(); return } catch (e: Throwable) { last = e; Thread.sleep(25) }
    }
    throw last ?: AssertionError("timed out")
}

fun <T> block(f: suspend () -> T): T = runBlocking { f() }
