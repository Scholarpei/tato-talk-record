package tato

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PreviewFailureCacheTest {
    @Test
    fun suppressesRepeatedFailureUntilExpiry() {
        var now = 1_000L
        val cache = PreviewFailureCache(ttlMillis = 60_000L, now = { now })

        cache.markUnavailable("video")

        assertTrue(cache.isUnavailable("video"))
        now += 59_999L
        assertTrue(cache.isUnavailable("video"))
        now += 1L
        assertFalse(cache.isUnavailable("video"))
    }

    @Test
    fun clearAllowsImmediateRetry() {
        val cache = PreviewFailureCache(ttlMillis = 60_000L, now = { 1_000L })

        cache.markUnavailable("video")
        cache.clear()

        assertFalse(cache.isUnavailable("video"))
    }
}
