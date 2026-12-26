package tato

import androidx.media3.common.C
import androidx.media3.common.Player
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.Tracks
import java.util.Locale

internal data class SubtitleTrack(
    val title: String,
    val selection: TrackSelectionOverride,
    val selected: Boolean
)

internal fun subtitleTracks(tracks: Tracks): List<SubtitleTrack> = buildList {
    for (group in tracks.groups) {
        if (group.type != C.TRACK_TYPE_TEXT) continue
        for (index in 0 until group.length) {
            if (!group.isTrackSupported(index)) continue
            val format = group.getTrackFormat(index)
            val language = format.language?.takeUnless { it == "und" }
                ?.let { Locale.forLanguageTag(it).getDisplayName(Locale.SIMPLIFIED_CHINESE) }
            val label = listOfNotNull(format.label, language).filter { it.isNotBlank() }.distinct().joinToString(" · ")
            val title = if (label.isBlank()) "字幕 ${size + 1}" else "${size + 1} · $label"
            add(SubtitleTrack(title, TrackSelectionOverride(group.mediaTrackGroup, index), group.isTrackSelected(index)))
        }
    }
}

internal fun Player.selectSubtitle(track: SubtitleTrack?) {
    val parameters = trackSelectionParameters.buildUpon()
        .clearOverridesOfType(C.TRACK_TYPE_TEXT)
        .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, track == null)
    if (track != null) parameters.setOverrideForType(track.selection)
    trackSelectionParameters = parameters.build()
}
