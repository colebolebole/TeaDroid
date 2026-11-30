package app.teadroid.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Files

class UpdaterTest {
    @Test
    fun newerVersionsCompareHigher() {
        assertTrue(compareVersions("v0.1.3-alpha", "0.1.2-alpha") > 0)
        assertTrue(compareVersions("0.2.0", "0.1.9") > 0)
        assertTrue(compareVersions("v1.0.0", "0.9.9") > 0)
        assertTrue(compareVersions("0.1.10", "0.1.9") > 0)
    }

    @Test
    fun equalAndOlderVersions() {
        assertEquals(0, compareVersions("v0.1.2-alpha", "0.1.2-alpha"))
        assertEquals(0, compareVersions("0.1", "0.1.0"))
        assertTrue(compareVersions("0.1.1-alpha", "0.1.2-alpha") < 0)
    }

    @Test
    fun cacheRoundTripsAndClears() {
        val dir = Files.createTempDirectory("apicache").toFile()
        val cache = ApiCache(dir)
        assertNull(cache.get("k"))
        cache.put("k", "{\"a\":1}", 42)
        val hit = cache.get("k")!!
        assertEquals("{\"a\":1}", hit.body)
        assertEquals(42, hit.total)
        // Survives a fresh instance (disk), once the async write lands.
        Thread.sleep(300)
        val second = ApiCache(dir).get("k")!!
        assertEquals("{\"a\":1}", second.body)
        assertEquals(42, second.total)
        cache.clear()
        Thread.sleep(300)
        assertNull(ApiCache(dir).get("k"))
        dir.deleteRecursively()
    }
}
