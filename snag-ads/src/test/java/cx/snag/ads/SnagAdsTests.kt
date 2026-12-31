package cx.snag.ads

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

class MemoryAdsStore : AdsStore {
    override var installId: String? = null
    override var trackingAllowed: Boolean = true
    override var lastBodyHash: String? = null
    override var lastSentAt: Long = 0
    override var installReferrer: String? = null
    override var referrerAttempts: Int = 0
    override var installedAt: Long = 0
}

private const val GAID = "38400000-8cf0-11bd-b23e-10b96e40000d"

private val pixel = DeviceDetails(
    bundleId = "com.example.app", appVersion = "2.4.0", appBuild = "311", installerPackage = "com.android.vending",
    osVersion = "15", deviceModel = "Pixel 8", locale = "en_US", tzAbbrev = "CST", deviceTz = "America/Chicago",
    screenW = 1080, screenH = 2400, screenScale = 2.625, cpuCores = 8,
)

private fun JsonObject.s(k: String) = this[k]?.jsonPrimitive?.contentOrNullSafe()
private fun JsonPrimitive.contentOrNullSafe(): String? = if (this is JsonNull) null else content

class AdContextBodyTests {
    @Test fun fullBodyWhenAllowed() {
        val body = AdContext.build(AdInputs("inst-1", true, AdvertisingId(GAID.uppercase(), false),
            "utm_source=google-play&utm_medium=organic", pixel))
        assertEquals(
            listOf("platform", "install_id", "gaid", "limit_ad_tracking", "tracking_allowed", "install_referrer",
                "installer_package", "bundle_id", "app_version", "app_build", "os_version", "device_model", "locale",
                "tz_abbrev", "device_tz", "screen_w", "screen_h", "screen_scale", "cpu_cores").sorted(),
            body.keys.sorted())
        assertEquals("android", body.s("platform"))
        assertEquals("inst-1", body.s("install_id"))
        assertEquals(GAID, body.s("gaid")) // lowercased
        assertFalse(body["limit_ad_tracking"]!!.jsonPrimitive.boolean)
        assertTrue(body["tracking_allowed"]!!.jsonPrimitive.boolean)
        assertEquals("utm_source=google-play&utm_medium=organic", body.s("install_referrer"))
        assertEquals("com.android.vending", body.s("installer_package"))
        assertEquals("311", body.s("app_build"))
        assertEquals("Pixel 8", body.s("device_model"))
        assertEquals("1080", body.s("screen_w"))
        assertEquals("2400", body.s("screen_h"))
        assertEquals("2.625", body.s("screen_scale"))
        assertEquals("8", body.s("cpu_cores"))
    }

    @Test fun statusOnlyWhenNotAllowed() {
        val body = AdContext.build(AdInputs("inst-1", false, AdvertisingId(GAID, true), "ref", pixel))
        assertEquals(setOf("platform", "install_id", "tracking_allowed", "limit_ad_tracking"), body.keys)
        assertFalse(body["tracking_allowed"]!!.jsonPrimitive.boolean)
        assertTrue(body["limit_ad_tracking"]!!.jsonPrimitive.boolean)
        assertFalse(body.toString().contains(GAID))
    }

    @Test fun zeroGaidIsNullAndLimited() {
        val body = AdContext.build(AdInputs("i", true, AdvertisingId(AdContext.ZERO_GAID, false), "", pixel))
        assertEquals(JsonNull, body["gaid"])
        assertTrue(body["limit_ad_tracking"]!!.jsonPrimitive.boolean)
    }

    @Test fun limitedAdTrackingSendsNoGaid() {
        val body = AdContext.build(AdInputs("i", true, AdvertisingId(GAID, true), "", pixel))
        assertEquals(JsonNull, body["gaid"])
        assertTrue(body["limit_ad_tracking"]!!.jsonPrimitive.boolean)
        assertTrue(body["tracking_allowed"]!!.jsonPrimitive.boolean)
    }

    @Test fun unavailableGaidIsNullNotLimited() {
        val body = AdContext.build(AdInputs("i", true, null, "", pixel))
        assertEquals(JsonNull, body["gaid"])
        assertFalse(body["limit_ad_tracking"]!!.jsonPrimitive.boolean)
        assertEquals(JsonNull, AdContext.build(AdInputs("i", true, AdvertisingId("  ", false), "", pixel))["gaid"])
    }

    @Test fun nullsAreExplicit() {
        val body = AdContext.build(AdInputs("i", true, null, "", pixel.copy(installerPackage = null, screenW = null, screenScale = null)))
        // The server takes text fields as strings: a sideloaded install has no installer, sent as "".
        assertEquals(JsonPrimitive(""), body["installer_package"])
        assertEquals(JsonNull, body["screen_w"])
        assertEquals(JsonNull, body["screen_scale"])
    }

    @Test fun localeAndTimeZone() {
        assertEquals("en_US", AdContext.localeId(Locale.US))
        assertEquals("fr", AdContext.localeId(Locale.FRENCH))
        val chicago = TimeZone.getTimeZone("America/Chicago")
        assertEquals("CST", AndroidDevice.tzAbbrev(chicago, java.util.Date(1_766_800_000_000L))) // Dec 27, 2025
        assertEquals("CDT", AndroidDevice.tzAbbrev(chicago, java.util.Date(1_751_000_000_000L))) // Jun 27, 2025
    }

    @Test fun dedupeKeyIgnoresKeyOrderAndIncludesDevice() {
        val a = JsonObject(mapOf("a" to JsonPrimitive(1), "b" to JsonPrimitive("x")))
        val b = JsonObject(mapOf("b" to JsonPrimitive("x"), "a" to JsonPrimitive(1)))
        assertEquals(AdContext.dedupeKey(a, "dev_1"), AdContext.dedupeKey(b, "dev_1"))
        assertNotEquals(AdContext.dedupeKey(a, "dev_1"), AdContext.dedupeKey(a, "dev_2"))
        assertNotEquals(AdContext.dedupeKey(a, "dev_1"), AdContext.dedupeKey(JsonObject(mapOf("a" to JsonPrimitive(2))), "dev_1"))
    }
}

class AdContextReporterTests {
    private val body = AdContext.build(AdInputs("i", true, AdvertisingId(GAID, false), "", pixel))

    @Test fun dedupesWithin24hAndResendsAfter() = runBlocking {
        val store = MemoryAdsStore()
        var now = 1_000_000L
        val sent = CopyOnWriteArrayList<JsonObject>()
        val r = AdContextReporter(store, { now }) { sent += it }
        assertTrue(r.report(body, "dev_1"))
        now += 3600_000
        assertFalse(r.report(body, "dev_1")) // same body, 1 h later
        now += 22 * 3600_000L
        assertFalse(r.report(body, "dev_1")) // 23 h
        now += 3600_000
        assertTrue(r.report(body, "dev_1")) // 24 h: resent
        assertEquals(2, sent.size)
    }

    @Test fun changedBodyOrDeviceIsSentAtOnce() = runBlocking {
        val store = MemoryAdsStore()
        val sent = AtomicInteger()
        val r = AdContextReporter(store, { 5_000L }) { sent.incrementAndGet() }
        assertTrue(r.report(body, "dev_1"))
        assertTrue(r.report(AdContext.build(AdInputs("i", false, null)), "dev_1")) // tracking turned off
        assertTrue(r.report(AdContext.build(AdInputs("i", false, null)), "dev_2")) // new device after logout
        assertEquals(3, sent.get())
    }

    @Test fun failureIsNotRecordedSoItRetries() = runBlocking {
        val store = MemoryAdsStore()
        var fail = true
        val r = AdContextReporter(store, { 5_000L }) { if (fail) throw RuntimeException("HTTP 500") }
        assertFalse(r.report(body, "dev_1"))
        assertNull(store.lastBodyHash)
        fail = false
        assertTrue(r.report(body, "dev_1"))
    }

    @Test fun clockGoingBackwardsResends() = runBlocking {
        val store = MemoryAdsStore()
        var now = 10_000_000L
        val r = AdContextReporter(store, { now }) { }
        assertTrue(r.report(body, "d"))
        now -= 1000
        assertTrue(r.report(body, "d"))
    }
}

class InstallReferrerCacheTests {
    @Test fun retriesOncePerLaunchAtMostThreeTimes() = runBlocking {
        val store = MemoryAdsStore()
        val reads = AtomicInteger()
        val failing = InstallReferrerSource { reads.incrementAndGet(); ReferrerResult.Unavailable }
        repeat(5) { // five launches
            val cache = InstallReferrerCache(store, failing)
            assertEquals("", cache.referrer())
            assertEquals("", cache.referrer()) // not again in the same launch
        }
        assertEquals(3, reads.get())
        assertEquals(3, store.referrerAttempts)
        assertNull(store.installReferrer)
    }

    @Test fun keepsTheValueOnceRead() = runBlocking {
        val store = MemoryAdsStore()
        val reads = AtomicInteger()
        var result: ReferrerResult = ReferrerResult.Unavailable
        val source = InstallReferrerSource { reads.incrementAndGet(); result }
        assertEquals("", InstallReferrerCache(store, source).referrer())
        result = ReferrerResult.Value("utm_source=google-play")
        assertEquals("utm_source=google-play", InstallReferrerCache(store, source).referrer())
        assertEquals("utm_source=google-play", InstallReferrerCache(store, source).referrer())
        assertEquals(2, reads.get())
    }

    @Test fun unsupportedStopsAndThrowingCountsAsFailure() = runBlocking {
        val store = MemoryAdsStore()
        val reads = AtomicInteger()
        assertEquals("", InstallReferrerCache(store, { reads.incrementAndGet(); throw IllegalStateException("x") }).referrer())
        assertEquals("", InstallReferrerCache(store, { reads.incrementAndGet(); ReferrerResult.Unsupported }).referrer())
        assertEquals("", InstallReferrerCache(store, { reads.incrementAndGet(); ReferrerResult.Value("late") }).referrer())
        assertEquals(2, reads.get())
    }
}

class AdsEngineTests {
    private fun engine(store: AdsStore, reader: AdvertisingIdReader, sent: MutableList<JsonObject>,
                       deviceReads: AtomicInteger = AtomicInteger(), referrerReads: AtomicInteger = AtomicInteger(),
                       timeoutMs: Long = 5_000) =
        AdsEngine(
            store = store,
            advertisingId = reader,
            referrer = InstallReferrerCache(store, { referrerReads.incrementAndGet(); ReferrerResult.Value("utm_source=x") }),
            device = { deviceReads.incrementAndGet(); pixel },
            deviceId = { "dev_1" },
            send = { sent += it },
            scope = CoroutineScope(Dispatchers.IO),
            now = { 1_000L },
            advertisingIdTimeoutMs = timeoutMs,
        )

    @Test fun nothingIsReadOrSentWhileAnalyticsIsOff() = runBlocking {
        val sent = CopyOnWriteArrayList<JsonObject>()
        val reads = AtomicInteger()
        val on = java.util.concurrent.atomic.AtomicBoolean(false)
        val store = MemoryAdsStore()
        val e = AdsEngine(
            store = store,
            advertisingId = { reads.incrementAndGet(); AdvertisingId(GAID, false) },
            referrer = InstallReferrerCache(store, { reads.incrementAndGet(); ReferrerResult.Value("utm_source=x") }),
            device = { reads.incrementAndGet(); pixel },
            deviceId = { "dev_1" },
            send = { sent += it },
            scope = CoroutineScope(Dispatchers.IO),
            analyticsEnabled = { on.get() },
        )
        assertFalse(e.report())
        assertEquals(0, reads.get())
        assertEquals(0, sent.size)
        on.set(true)
        assertTrue(e.report())
        assertEquals(1, sent.size)
    }

    @Test fun allowedSendsFullBodyOnceThenDedupes() = runBlocking {
        val store = MemoryAdsStore()
        val sent = CopyOnWriteArrayList<JsonObject>()
        val e = engine(store, { AdvertisingId(GAID, false) }, sent)
        assertTrue(e.report())
        assertFalse(e.report())
        assertEquals(1, sent.size)
        assertEquals(GAID, sent[0].s("gaid"))
        assertEquals("utm_source=x", sent[0].s("install_referrer"))
        assertEquals(store.installId, sent[0].s("install_id"))
    }

    @Test fun installIdIsStable() = runBlocking {
        val store = MemoryAdsStore()
        val e = engine(store, { null }, CopyOnWriteArrayList())
        val first = e.inputs().installId
        assertEquals(first, e.inputs().installId)
        assertEquals(first, store.installId)
    }

    @Test fun notAllowedReadsNoDeviceDetailsOrReferrer() = runBlocking {
        val store = MemoryAdsStore().apply { trackingAllowed = false }
        val sent = CopyOnWriteArrayList<JsonObject>()
        val deviceReads = AtomicInteger()
        val referrerReads = AtomicInteger()
        val e = engine(store, { AdvertisingId(GAID, false) }, sent, deviceReads, referrerReads)
        assertTrue(e.report())
        assertEquals(setOf("platform", "install_id", "tracking_allowed", "limit_ad_tracking"), sent[0].keys)
        assertEquals(0, deviceReads.get())
        assertEquals(0, referrerReads.get())
    }

    // The readings take seconds (advertising ID, install referrer): an opt-out that lands meanwhile still counts.
    @Test fun optOutWhileReadingSendsOnlyTheStatus() = runBlocking {
        val store = MemoryAdsStore()
        val sent = CopyOnWriteArrayList<JsonObject>()
        val e = engine(store, { store.trackingAllowed = false; AdvertisingId(GAID, false) }, sent)
        assertTrue(e.report())
        assertEquals(setOf("platform", "install_id", "tracking_allowed", "limit_ad_tracking"), sent.single().keys)
        assertFalse(sent.single()["tracking_allowed"]!!.jsonPrimitive.boolean)
    }

    @Test fun optInWhileReadingLeavesTheFullBodyToTheNextReport() = runBlocking {
        val store = MemoryAdsStore().apply { trackingAllowed = false }
        val sent = CopyOnWriteArrayList<JsonObject>()
        val e = engine(store, { store.trackingAllowed = true; AdvertisingId(GAID, false) }, sent)
        assertFalse(e.report()) // read as opted out: a stale "not allowed" isn't sent
        assertEquals(0, sent.size)
        assertTrue(e.report())
        assertEquals(GAID, sent.single().s("gaid"))
    }

    @Test fun slowOrFailingAdvertisingIdIsNull() = runBlocking {
        val sent = CopyOnWriteArrayList<JsonObject>()
        val start = System.currentTimeMillis()
        val slow = engine(MemoryAdsStore(), { Thread.sleep(3_000); AdvertisingId(GAID, false) }, sent, timeoutMs = 200)
        assertNull(slow.inputs().advertisingId)
        assertTrue("gave up at the timeout", System.currentTimeMillis() - start < 2_000)
        val failing = engine(MemoryAdsStore(), { throw IllegalStateException("no Play services") }, sent)
        assertNull(failing.inputs().advertisingId)
    }
}

class AdsStoreInstallTests {
    private fun used() = MemoryAdsStore().apply {
        installId = "inst-old"; installReferrer = "utm_source=old"; referrerAttempts = 1
        lastBodyHash = "abc"; lastSentAt = 5; trackingAllowed = false
    }

    @Test fun stateRestoredFromAnotherInstallIsDropped() {
        val store = used().apply { installedAt = 1_000 }
        store.bindToInstall(firstInstallTime = 9_000, lastUpdateTime = 9_000)
        assertNull(store.installId)
        assertNull(store.installReferrer)
        assertEquals(0, store.referrerAttempts)
        assertNull(store.lastBodyHash)
        assertEquals(0, store.lastSentAt)
        assertFalse("the opt-out is the user's choice and is kept", store.trackingAllowed)
        assertEquals(9_000, store.installedAt)
    }

    @Test fun stateOfThisInstallIsKept() {
        val store = used().apply { installedAt = 1_000 }
        store.bindToInstall(firstInstallTime = 1_000, lastUpdateTime = 4_000)
        assertEquals("inst-old", store.installId)
        assertEquals("utm_source=old", store.installReferrer)
    }

    // State written before the install time was recorded.
    @Test fun olderStateIsKeptAfterAnAppUpdateAndDroppedOnAFreshInstall() {
        val updated = used()
        updated.bindToInstall(firstInstallTime = 1_000, lastUpdateTime = 4_000)
        assertEquals("inst-old", updated.installId)
        assertEquals(1_000, updated.installedAt)
        val fresh = used()
        fresh.bindToInstall(firstInstallTime = 9_000, lastUpdateTime = 9_000)
        assertNull(fresh.installId)
        assertEquals(9_000, fresh.installedAt)
    }

    @Test fun unknownInstallTimeChangesNothing() {
        val store = used()
        store.bindToInstall(firstInstallTime = 0, lastUpdateTime = 0)
        assertEquals("inst-old", store.installId)
        assertEquals(0, store.installedAt)
    }
}
