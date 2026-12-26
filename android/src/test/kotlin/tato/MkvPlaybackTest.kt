package tato

import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import androidx.media3.common.*
import androidx.media3.common.util.ParsableByteArray
import androidx.media3.extractor.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadows.ShadowMediaExtractor
import org.robolectric.shadows.util.DataSource
import kotlin.test.*

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], shadows = [TimedExtractor::class])
class MkvPlaybackTest {
    @Test fun subtitleStyleRoundTripsAndInvalidPreferencesUseDefaults() {
        val style = SubtitleStyle(3, 2, 2, 0, 3)
        assertEquals(style, SubtitleStyle.from(style.encode()))
        assertEquals(SubtitleStyle(), SubtitleStyle.from("1,2,3,0,1"))
        assertEquals(SubtitleStyle(), SubtitleStyle.from("bad"))
    }

    @Test fun subtitleOptionsKeepOriginalIndexesAndSkipUnsupportedTracks() {
        val text = Format.Builder().setSampleMimeType(MimeTypes.APPLICATION_SUBRIP).build()
        val group = TrackGroup(text, text.buildUpon().setLabel("简体").build())
        val tracks = Tracks(listOf(Tracks.Group(group, false,
            intArrayOf(C.FORMAT_UNSUPPORTED_SUBTYPE, C.FORMAT_HANDLED), booleanArrayOf(false, true))))
        val option = subtitleTracks(tracks).single()
        assertTrue(option.selected)
        assertTrue(option.title.contains("简体"))
        assertEquals(TrackSelectionOverride(group, 1), option.selection)
        assertTrue(subtitleTracks(Tracks.EMPTY).isEmpty())
    }

    @Test fun platformExtractorForwardsOnlyVideoWithSyncTimeAndSeek() {
        val context = RuntimeEnvironment.getApplication()
        val uri = Uri.parse("content://test/clip.mkv")
        val source = DataSource.toDataSource(context, uri, null)
        ShadowMediaExtractor.addTrack(source, MediaFormat.createAudioFormat("audio/mpeg", 44100, 2), byteArrayOf(9))
        val format = MediaFormat.createVideoFormat("video/mp4v-es", 640, 480)
        format.setLong(MediaFormat.KEY_DURATION, 389320000)
        ShadowMediaExtractor.addTrack(source, format, byteArrayOf(1, 2, 3))
        val extractor = PlatformVideoExtractor(context, 0)
        val sink = VideoSink()
        try {
            extractor.init({ _, _, _ -> error("uses platform input") }, uri, emptyMap(), 0, -1, sink)
            assertEquals(640, sink.format.width)
            assertEquals(389320000L, sink.map.durationUs)
            extractor.seek(0, 12000000)
            assertEquals(Extractor.RESULT_CONTINUE, extractor.read(PositionHolder()))
            assertEquals(12000000L, sink.timestamp)
            assertEquals(3L, extractor.currentInputPosition)
            assertContentEquals(byteArrayOf(1, 2, 3), sink.packet)
        } finally {
            extractor.release()
        }
    }

    private class VideoSink : ExtractorOutput, TrackOutput by DummyTrackOutput() {
        lateinit var format: Format
        lateinit var map: SeekMap
        lateinit var packet: ByteArray
        var timestamp = -1L
        override fun track(id: Int, type: Int): TrackOutput {
            assertEquals(C.TRACK_TYPE_VIDEO, type)
            return this
        }
        override fun format(format: Format) { this.format = format }
        override fun endTracks() = Unit
        override fun seekMap(seekMap: SeekMap) { map = seekMap }
        override fun sampleData(data: ParsableByteArray, length: Int) {
            packet = data.data.copyOf(length)
        }
        override fun sampleMetadata(timeUs: Long, flags: Int, size: Int, offset: Int, crypto: TrackOutput.CryptoData?) {
            assertEquals(C.BUFFER_FLAG_KEY_FRAME, flags)
            timestamp = timeUs
        }
    }
}

@Implements(MediaExtractor::class)
class TimedExtractor : ShadowMediaExtractor() {
    private var time = 0L
    @Implementation fun getSampleSize() = 3L
    @Implementation fun getSampleTime() = time
    @Implementation fun getSampleFlags() = MediaExtractor.SAMPLE_FLAG_SYNC
    @Implementation fun seekTo(timeUs: Long, mode: Int) {
        assertEquals(MediaExtractor.SEEK_TO_PREVIOUS_SYNC, mode)
        time = timeUs
    }
}
