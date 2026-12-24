package cx.snag

import cx.snag.internal.DeviceInfo
import org.junit.Assert.assertEquals
import org.junit.Test

class BuildTypeTests {
    @Test fun buildType() {
        assertEquals("debug", DeviceInfo.buildType(true, "com.android.vending"))
        assertEquals("store", DeviceInfo.buildType(false, "com.android.vending"))
        assertEquals("store", DeviceInfo.buildType(false, "com.sec.android.app.samsungapps"))
        assertEquals("test", DeviceInfo.buildType(false, "dev.firebase.appdistribution"))
        assertEquals("test", DeviceInfo.buildType(false, null))
    }
}
