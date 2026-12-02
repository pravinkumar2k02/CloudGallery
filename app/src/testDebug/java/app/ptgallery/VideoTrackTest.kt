package app.ptgallery

import android.app.Application
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.TrackGroup
import androidx.media3.common.TrackSelectionParameters
import androidx.media3.common.Tracks
import app.ptgallery.ui.viewer.TrackKeys
import app.ptgallery.ui.viewer.choose
import app.ptgallery.ui.viewer.subtitleType
import app.ptgallery.ui.viewer.trackChoices
import app.ptgallery.ui.viewer.trackName
import java.util.Locale
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Naming and choosing a video's audio and subtitle tracks. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class VideoTrackTest {
    private fun group(id: String, mime: String, language: String?, selected: Boolean, label: String? = null): Tracks.Group {
        val format = Format.Builder().setId(id).setSampleMimeType(mime).setLanguage(language).setLabel(label).build()
        return Tracks.Group(TrackGroup(id, format), false, intArrayOf(C.FORMAT_HANDLED), booleanArrayOf(selected))
    }

    private val tracks = Tracks(
        listOf(
            group("1", MimeTypes.AUDIO_AAC, "en", true),
            group("2", MimeTypes.AUDIO_AAC, "en", false, "Commentary"),
            group("3", MimeTypes.APPLICATION_SUBRIP, "fr", true),
            group("1:" + TrackKeys.ADDED_ID, MimeTypes.APPLICATION_SUBRIP, null, false, "film.srt"),
        ),
    )

    @Test fun `tracks are named from their language and title`() {
        assertEquals("English", trackName(null, "en", 1, "Audio", locale = Locale.ENGLISH))
        assertEquals("English · Commentary (stereo)", trackName("Commentary", "en", 2, "Audio", 2, Locale.ENGLISH))
        assertEquals("French", trackName("French", "fr", 1, "Subtitles", locale = Locale.ENGLISH))
        assertEquals("Subtitles 3", trackName(null, C.LANGUAGE_UNDETERMINED, 3, "Subtitles"))
        assertEquals("Audio 1 (5.1)", trackName(null, null, 1, "Audio", 6))
    }

    @Test fun `choosing a track overrides only its own kind`() {
        val audio = trackChoices(tracks, C.TRACK_TYPE_AUDIO)
        assertEquals(listOf(true, false), audio.map { it.selected })
        val chosen = TrackSelectionParameters.DEFAULT.choose(tracks, C.TRACK_TYPE_AUDIO, audio[1].key)
        assertEquals(listOf(tracks.groups[1].mediaTrackGroup), chosen.overrides.keys.toList())

        val off = chosen.choose(tracks, C.TRACK_TYPE_TEXT, TrackKeys.OFF)
        assertTrue(C.TRACK_TYPE_TEXT in off.disabledTrackTypes)
        assertEquals("the audio choice stays", 1, off.overrides.size)

        val added = off.choose(tracks, C.TRACK_TYPE_TEXT, TrackKeys.ADDED)
        assertFalse(C.TRACK_TYPE_TEXT in added.disabledTrackTypes)
        assertTrue(tracks.groups[3].mediaTrackGroup in added.overrides)
    }

    @Test fun `no choice or a missing track leaves the file's default`() {
        val start = TrackSelectionParameters.DEFAULT
        assertEquals(start, start.choose(tracks, C.TRACK_TYPE_TEXT, null))
        assertEquals(start, start.choose(tracks, C.TRACK_TYPE_TEXT, "7:0"))
        assertEquals(start, start.choose(Tracks.EMPTY, C.TRACK_TYPE_TEXT, TrackKeys.ADDED))
    }

    @Test fun `only subtitle files are accepted`() {
        assertEquals(MimeTypes.APPLICATION_SUBRIP, subtitleType("Film.EN.SRT"))
        assertEquals(MimeTypes.TEXT_VTT, subtitleType("a.vtt"))
        assertEquals(MimeTypes.TEXT_SSA, subtitleType("a.ass"))
        assertNull(subtitleType("film.mp4"))
        assertNull(subtitleType("srt"))
    }
}
