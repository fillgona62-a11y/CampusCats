package campus.cats

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class SiteOriginTest {
    @Test
    fun acceptsHttpsOriginsAndPreservesPort() {
        val site = originUrl("  https://campus.example:8443  ")
        assertEquals("campus.example", site.host)
        assertEquals(8443, site.port)
        assertEquals("https://campus.example:8443/", site.toString())
    }

    @Test
    fun rejectsNonOrigins() {
        listOf(
            "http://campus.example", "https://campus.example/draft", "https://campus.example/?a=1",
            "https://campus.example/#login", "https://user:password@campus.example"
        ).forEach { value ->
            assertThrows(IllegalArgumentException::class.java) { originUrl(value) }
        }
    }
}
