package tato

import androidx.compose.ui.graphics.Color
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.test.Test
import kotlin.test.assertTrue

/** Guards the dark palette against text/background pairs that fall below WCAG AA. */
class PaletteContrastTest {
    private fun channel(value: Float): Double {
        val component = value.toDouble()
        return if (component <= 0.03928) component / 12.92 else ((component + 0.055) / 1.055).pow(2.4)
    }

    private fun luminance(color: Color): Double =
        0.2126 * channel(color.red) + 0.7152 * channel(color.green) + 0.0722 * channel(color.blue)

    private fun contrast(first: Color, second: Color): Double {
        val a = luminance(first) + 0.05
        val b = luminance(second) + 0.05
        return max(a, b) / min(a, b)
    }

    private fun overWhite(scrim: Color): Color = Color(
        red = scrim.red * scrim.alpha + 1f * (1f - scrim.alpha),
        green = scrim.green * scrim.alpha + 1f * (1f - scrim.alpha),
        blue = scrim.blue * scrim.alpha + 1f * (1f - scrim.alpha),
        alpha = 1f
    )

    private fun assertAtLeast(ratio: Double, minimum: Double, label: String) {
        assertTrue(ratio >= minimum, "$label contrast $ratio is below $minimum")
    }

    @Test
    fun textOnAppSurfacesMeetsAaOrAaa() {
        assertAtLeast(contrast(Ink, Base), 7.0, "Ink on Base")
        assertAtLeast(contrast(Ink, Layer), 7.0, "Ink on Layer")
        assertAtLeast(contrast(Hint, Base), 4.5, "Hint on Base")
        assertAtLeast(contrast(Hint, Layer), 4.5, "Hint on Layer")
        assertAtLeast(contrast(Aqua, Base), 4.5, "Aqua on Base")
        assertAtLeast(contrast(Aqua, Layer), 4.5, "Aqua on Layer")
        assertAtLeast(contrast(Aqua, LayerRaised), 4.5, "Aqua on LayerRaised")
        assertAtLeast(contrast(Night.outline, Base), 3.0, "control outline on Base")
        assertAtLeast(contrast(Night.outline, Layer), 3.0, "control outline on Layer")
    }

    @Test
    fun filledAndTonalButtonsKeepReadableLabels() {
        assertAtLeast(contrast(Base, Aqua), 4.5, "onPrimary on primary")
        assertAtLeast(contrast(Aqua, LayerRaised), 4.5, "tonal button label")
    }

    @Test
    fun mediaOverlayTextSurvivesABrightVideoFrame() {
        // The player scrims are drawn over the video, so check them over the worst case: white.
        assertAtLeast(contrast(Ink, overWhite(Color.Black.copy(alpha = 0.74f))), 4.5, "Ink on 74% scrim")
        assertAtLeast(contrast(Hint, overWhite(Color.Black.copy(alpha = 0.74f))), 4.5, "Hint on 74% scrim")
        assertAtLeast(contrast(Aqua, overWhite(Color.Black.copy(alpha = 0.72f))), 4.5, "Aqua on 72% pill")
        assertAtLeast(contrast(Aqua, overWhite(Color.Black.copy(alpha = 0.74f))), 4.5, "Aqua on 74% controls")
        assertAtLeast(contrast(Ink, overWhite(Color.Black.copy(alpha = 0.95f))), 7.0, "Ink on 95% scrim")
        assertAtLeast(contrast(Color.White, overWhite(Color.Black.copy(alpha = 0.62f))), 4.5, "badge on 62% scrim")
        assertAtLeast(contrast(Aqua, overWhite(Color.Black.copy(alpha = 0.62f))), 3.0, "Aqua icon on 62% scrim")
        assertAtLeast(contrast(Hint, overWhite(Color.Black.copy(alpha = 0.62f))), 3.0, "Hint spinner on 62% scrim")
        assertAtLeast(contrast(Ink, overWhite(Color.Black.copy(alpha = 0.72f))), 7.0, "Ink on help scrim")
    }
}
