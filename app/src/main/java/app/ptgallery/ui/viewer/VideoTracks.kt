package app.ptgallery.ui.viewer

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.media3.common.C
import androidx.media3.common.MimeTypes
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.TrackSelectionParameters
import androidx.media3.common.Tracks
import java.util.Locale

/**
 * One audio or subtitle track of the video.
 *
 * @param key identifies the track within its file, so a choice survives rotating the phone.
 */
data class TrackChoice(val key: String, val name: String, val selected: Boolean, val playable: Boolean)

/** Saved choices besides a track's own key. */
object TrackKeys {
    const val OFF = "off"

    /** The subtitle file the user added. */
    const val ADDED = "added"

    /** Marks the added subtitle file among the player's tracks. */
    const val ADDED_ID = "ptg-added-subtitle"
}

/** A readable name from whatever the file says about the track. */
fun trackName(
    label: String?,
    language: String?,
    number: Int,
    kind: String,
    channels: Int = 0,
    locale: Locale = Locale.getDefault(),
): String {
    val spoken = language?.takeIf { it.isNotBlank() && it != C.LANGUAGE_UNDETERMINED }
        ?.let { Locale.forLanguageTag(it).getDisplayLanguage(locale).ifBlank { it } }
    val title = label?.trim()?.takeIf { it.isNotEmpty() && !it.equals(spoken, ignoreCase = true) }
    val name = listOfNotNull(spoken, title).joinToString(" · ").ifEmpty { "$kind $number" }
    val sound = when {
        channels <= 0 -> null
        channels == 1 -> "mono"
        channels == 2 -> "stereo"
        channels == 6 -> "5.1"
        channels == 8 -> "7.1"
        else -> "$channels channels"
    }
    return if (sound == null) name else "$name ($sound)"
}

private fun Tracks.ofType(type: Int): List<Tracks.Group> = groups.filter { it.type == type }

fun trackChoices(tracks: Tracks, type: Int): List<TrackChoice> {
    val kind = if (type == C.TRACK_TYPE_AUDIO) "Audio" else "Subtitles"
    var number = 0
    return tracks.ofType(type).flatMapIndexed { g, group ->
        (0 until group.length).map { t ->
            val format = group.getTrackFormat(t)
            number++
            TrackChoice(
                key = "$g:$t",
                name = trackName(
                    format.label, format.language, number, kind,
                    if (type == C.TRACK_TYPE_AUDIO) format.channelCount else 0,
                ),
                selected = group.isTrackSelected(t),
                playable = group.isTrackSupported(t),
            )
        }
    }
}

/** The saved choice applied to the player's parameters. A null choice leaves the file's default. */
fun TrackSelectionParameters.choose(tracks: Tracks, type: Int, key: String?): TrackSelectionParameters {
    if (key == null) return this
    val builder = buildUpon()
    if (key == TrackKeys.OFF) {
        return builder.clearOverridesOfType(type).setTrackTypeDisabled(type, true).build()
    }
    val groups = tracks.ofType(type)
    val found = if (key == TrackKeys.ADDED) {
        groups.firstNotNullOfOrNull { group ->
            (0 until group.length).firstOrNull { group.getTrackFormat(it).id?.contains(TrackKeys.ADDED_ID) == true }
                ?.let { group to it }
        }
    } else {
        val (g, t) = key.split(':').map { it.toIntOrNull() ?: -1 }.let { it[0] to it.getOrElse(1) { -1 } }
        groups.getOrNull(g)?.takeIf { t in 0 until it.length }?.let { it to t }
    } ?: return this
    return builder.setTrackTypeDisabled(type, false)
        .setOverrideForType(TrackSelectionOverride(found.first.mediaTrackGroup, found.second))
        .build()
}

/** The subtitle formats a user can add, by file name. */
fun subtitleType(fileName: String): String? = when (fileName.substringAfterLast('.', "").lowercase(Locale.ROOT)) {
    "srt" -> MimeTypes.APPLICATION_SUBRIP
    "vtt" -> MimeTypes.TEXT_VTT
    "ass", "ssa" -> MimeTypes.TEXT_SSA
    "ttml", "dfxp", "xml" -> MimeTypes.APPLICATION_TTML
    else -> null
}

@Composable
fun TrackDialog(
    audio: List<TrackChoice>,
    subtitles: List<TrackChoice>,
    onAudio: (String) -> Unit,
    onSubtitles: (String) -> Unit,
    onAddFile: () -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Audio and subtitles") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()).testTag("track-dialog")) {
                Heading("Audio")
                if (audio.isEmpty()) Text("This video has no sound track.")
                audio.forEach { choice -> TrackRow(choice) { onAudio(choice.key) } }
                Heading("Subtitles")
                TrackRow(TrackChoice(TrackKeys.OFF, "Off", subtitles.none { it.selected }, true)) {
                    onSubtitles(TrackKeys.OFF)
                }
                subtitles.forEach { choice -> TrackRow(choice) { onSubtitles(choice.key) } }
                TextButton(onClick = onAddFile, Modifier.testTag("add-subtitles")) { Text("Add a subtitle file…") }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("Close") } },
    )
}

@Composable
private fun Heading(text: String) {
    Text(text, Modifier.padding(top = 8.dp, bottom = 4.dp), style = MaterialTheme.typography.titleSmall)
}

@Composable
private fun TrackRow(choice: TrackChoice, onClick: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().heightIn(min = 48.dp)
            .selectable(choice.selected, enabled = choice.playable, role = Role.RadioButton, onClick = onClick),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        RadioButton(choice.selected, onClick = null, enabled = choice.playable)
        Spacer(Modifier.width(12.dp))
        Column {
            Text(choice.name)
            if (!choice.playable) {
                Text(
                    "This phone can't play this format.", style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}
