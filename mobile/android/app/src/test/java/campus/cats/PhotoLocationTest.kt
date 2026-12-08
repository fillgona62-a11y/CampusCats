package campus.cats

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant

class PhotoLocationTest {
    @Test
    fun unsupportedNativeArchitectureCanUseTheSystemLocationFallback() {
        assertTrue(supportsAmapNativeLibraries("aarch64"))
        assertTrue(supportsAmapNativeLibraries("armv7l"))
        assertFalse(supportsAmapNativeLibraries("x86_64"))
        assertFalse(supportsAmapNativeLibraries("i686"))
        assertFalse(supportsAmapNativeLibraries(""))
    }

    @Test
    fun onlyRecentAccurateFixesBelongToTheShutter() {
        val shutter = Instant.parse("2026-12-07T03:00:00Z")
        val fix = PhotoLocation(41.72, 123.49, "GCJ02", "amap", 8.0, shutter.minusSeconds(4))
        assertTrue(fix.usableAt(shutter))
        assertFalse(fix.copy(measuredAt = shutter.minusSeconds(6)).usableAt(shutter))
        assertFalse(fix.copy(measuredAt = shutter.plusMillis(1)).usableAt(shutter))
        assertFalse(fix.copy(accuracy = 21.0).usableAt(shutter))
        assertFalse(fix.copy(accuracy = null).usableAt(shutter))
    }
}
