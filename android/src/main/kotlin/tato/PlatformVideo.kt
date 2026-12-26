package tato

import android.content.Context
import android.media.MediaExtractor
import android.media.MediaCodecList
import android.media.MediaFormat
import android.net.Uri
import android.os.Build
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.DataReader
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.exoplayer.mediacodec.MediaCodecInfo
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.common.util.MediaFormatUtil
import androidx.media3.common.util.ParsableByteArray
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.BaseDataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.exoplayer.source.*
import androidx.media3.extractor.*
import java.io.IOException
import java.nio.ByteBuffer

// Some devices expose MPEG-2 to the system retriever but omit it from REGULAR_CODECS.
@OptIn(UnstableApi::class)
internal val playbackCodecs = MediaCodecSelector { mime, secure, tunneling ->
    val regular = MediaCodecSelector.DEFAULT.getDecoderInfos(mime, secure, tunneling)
    if (mime != MimeTypes.VIDEO_MPEG2 || secure || tunneling || regular.isNotEmpty()) {
        regular
    } else {
        val extra = MediaCodecList(MediaCodecList.ALL_CODECS).codecInfos.mapNotNull { codec ->
            if (codec.isEncoder || mime !in codec.supportedTypes || codec.name.endsWith(".secure")) return@mapNotNull null
            if (Build.VERSION.SDK_INT >= 29 && codec.isAlias) return@mapNotNull null
            val caps = codec.getCapabilitiesForType(mime)
            if (caps.isFeatureRequired("secure-playback") || caps.isFeatureRequired("tunneled-playback")) return@mapNotNull null
            val software = if (Build.VERSION.SDK_INT >= 29) codec.isSoftwareOnly else codec.name.startsWith("OMX.google.")
            MediaCodecInfo.newInstance(codec.name, mime, mime, caps, !software, software,
                Build.VERSION.SDK_INT >= 29 && codec.isVendor, false, false)
        }
        TatoDiagnostics.info("player", "MPEG-2 additional decoders=${extra.map { it.name }}")
        extra
    }
}

// The platform extractor can stop returning packets after a seek interrupts a range
// read. Reopen both periods at the same timestamp, keeping the lease and its cache.
@OptIn(UnstableApi::class)
internal class PlatformPlayback(
    private val context: Context,
    private val player: ExoPlayer,
    private val item: MediaItem,
    private val size: Long
) {
    private var rendered = -1
    private var lastFramePosition = 0L
    private var recoveryAttempts = 0
    private var recoveryPosition = 0L

    fun restart(position: Long) {
        rendered = -1
        lastFramePosition = position
        player.setMediaSource(platformVideoSource(context, item, size), position)
        player.prepare()
    }

    fun checkFrames() {
        val counters = player.videoDecoderCounters ?: return
        counters.ensureUpdated()
        val count = counters.renderedOutputBufferCount
        val position = player.currentPosition
        if (!player.isPlaying || count != rendered || position < lastFramePosition) {
            if (rendered < 0 && count > 0) {
                TatoDiagnostics.info("player", "video advancing posMs=$position frames=$count")
            }
            if (count != rendered && position - recoveryPosition > 10000) recoveryAttempts = 0
            rendered = count
            lastFramePosition = position
            return
        }
        if (position - lastFramePosition < 2500 || recoveryAttempts >= 2) return
        if (player.duration > 0 && player.duration - position < 2500) return
        recoveryAttempts++
        recoveryPosition = position
        TatoDiagnostics.info("player", "video stalled posMs=$position frames=$count " +
            "input=${counters.queuedInputBufferCount} dropped=${counters.droppedBufferCount} attempt=$recoveryAttempts")
        restart(position)
    }
}

// Keep the original audio and subtitle timestamps. Only the video packets come from
// Android's demuxer, which can recognize Matroska tracks Media3 skips.
@OptIn(UnstableApi::class)
internal fun platformVideoSource(context: Context, item: MediaItem, size: Long): MediaSource {
    val original = DefaultMediaSourceFactory(context).createMediaSource(item)
    val video = ProgressiveMediaSource.Factory(
        { PlatformInput() },
        ProgressiveMediaExtractor.Factory { PlatformVideoExtractor(context, size) }
    ).createMediaSource(item)
    return MergingMediaSource(
        FilteringMediaSource(original, setOf(C.TRACK_TYPE_AUDIO, C.TRACK_TYPE_TEXT)),
        video
    )
}

// MediaExtractor owns random access through RangeDataSource. The progressive
// loader only needs the URI and a logical byte counter for buffer backpressure.
@OptIn(UnstableApi::class)
private class PlatformInput : BaseDataSource(false) {
    private var address: Uri? = null
    override fun open(dataSpec: DataSpec): Long {
        address = dataSpec.uri
        return C.LENGTH_UNSET.toLong()
    }
    override fun getUri() = address
    override fun read(buffer: ByteArray, offset: Int, length: Int) = C.RESULT_END_OF_INPUT
    override fun close() { address = null }
}

@OptIn(UnstableApi::class)
internal class PlatformVideoExtractor(
    private val context: Context,
    private val size: Long
) : ProgressiveMediaExtractor {
    private var extractor: MediaExtractor? = null
    private var ranges: RangeDataSource? = null
    private lateinit var output: TrackOutput
    private lateinit var buffer: ByteBuffer
    private var bytes = 0L

    override fun init(
        reader: DataReader, uri: Uri, headers: Map<String, List<String>>,
        position: Long, length: Long, tracks: ExtractorOutput
    ) {
        if (extractor != null) return
        val media = MediaExtractor()
        extractor = media
        try {
            if (uri.scheme == "content") {
                media.setDataSource(context, uri, null)
            } else {
                val source = RangeDataSource(uri.toString(), size)
                ranges = source
                source.ensureLength()
                media.setDataSource(source)
            }
            val index = (0 until media.trackCount).firstOrNull {
                MediaFormatUtil.isVideoFormat(media.getTrackFormat(it))
            } ?: throw IOException("No platform video track")
            media.selectTrack(index)
            val format = media.getTrackFormat(index)
            val video = MediaFormatUtil.createFormatFromMediaFormat(format)
            TatoDiagnostics.info("player", "platform video=${video.sampleMimeType} ${video.width}x${video.height}")
            val duration = if (format.containsKey(MediaFormat.KEY_DURATION)) format.getLong(MediaFormat.KEY_DURATION) else C.TIME_UNSET
            buffer = ByteBuffer.allocate(if (Build.VERSION.SDK_INT >= 28) 0 else 8 * 1024 * 1024)
            output = tracks.track(index, C.TRACK_TYPE_VIDEO)
            output.format(video)
            tracks.endTracks()
            tracks.seekMap(object : SeekMap {
                override fun isSeekable() = true
                override fun getDurationUs() = duration
                override fun getSeekPoints(timeUs: Long) = SeekMap.SeekPoints(SeekPoint(timeUs, 0))
            })
        } catch (error: Exception) {
            release()
            throw IOException("Platform video track unavailable", error)
        }
    }

    override fun seek(position: Long, timeUs: Long) {
        bytes = 0
        extractor?.seekTo(timeUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
    }

    override fun read(position: PositionHolder): Int {
        val media = checkNotNull(extractor)
        val time = media.sampleTime
        if (time < 0) return Extractor.RESULT_END_OF_INPUT
        if (Build.VERSION.SDK_INT >= 28) {
            val size = media.sampleSize
            if (size !in 0L..32L * 1024 * 1024) throw IOException("Invalid video sample size: $size")
            if (size > buffer.capacity()) buffer = ByteBuffer.allocate(size.toInt())
        }
        buffer.clear()
        val count = media.readSampleData(buffer, 0)
        if (count < 0) return Extractor.RESULT_END_OF_INPUT
        val sync = media.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC != 0
        output.sampleData(ParsableByteArray(buffer.array(), count), count)
        output.sampleMetadata(time, if (sync) C.BUFFER_FLAG_KEY_FRAME else 0, count, 0, null)
        bytes += count
        media.advance()
        return Extractor.RESULT_CONTINUE
    }

    override fun getCurrentInputPosition() = bytes
    override fun disableSeekingOnMp3Streams() = Unit
    override fun release() {
        extractor?.release()
        extractor = null
        ranges?.close()
        ranges = null
    }
}
