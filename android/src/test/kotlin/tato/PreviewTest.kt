package tato

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class PreviewTest {
    @Test
    fun motionFramesUseACrispLongEdgeAndKeepTheVideoAspectRatio() {
        assertEquals(480 to 270, previewDimensions(16f / 9f))
        assertEquals(270 to 480, previewDimensions(9f / 16f))
        assertEquals(480 to 480, previewDimensions(1f))
        assertTrue(previewDimensions(9f / 16f).second > 300)
    }

    @Test
    fun invalidRatiosDoNotCollapseTheFilmstrip() {
        assertEquals(480 to 480, previewDimensions(Float.NaN))
        assertEquals(480 to 480, previewDimensions(0f))
    }
}
