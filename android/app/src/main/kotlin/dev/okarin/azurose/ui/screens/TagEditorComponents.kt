package dev.okarin.azurose.ui.screens

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import dev.okarin.azurose.ui.components.AppTextField
import dev.okarin.azurose.ui.components.digitsOnly
import uniffi.azurose_ffi.AlbumSummary
import uniffi.azurose_ffi.TagEditInfo
import uniffi.azurose_ffi.TrackInfo

/** Tracks to edit, the album they belong to (album mode only), cover and single-track lyrics. */
@Stable
class TagLoad(
    val tracks: List<TrackInfo>,
    val album: AlbumSummary?,
    val coverPath: String?,
    val lyrics: String = "",
)

/**
 * One editable tag value. [initial] is what the tracks agree on (empty when they differ or the
 * value is unknown); the field counts as changed once the trimmed text differs from it.
 */
@Stable
class TagField(val initial: String, val placeholder: String) {
    var text by mutableStateOf(initial)
    val changed: Boolean get() = text.trim() != initial
}

/** The editable fields of the tag editor, prefilled from the tracks being edited. */
@Stable
class TagForm(tracks: List<TrackInfo>, album: AlbumSummary?, existingLyrics: String = "") {
    val title = commonText(tracks.map { it.title })
    val artist = commonText(tracks.map { it.artist })
    val albumName = commonText(tracks.map { it.album })

    // The track list carries no year or album artist: in album mode they come from the album,
    // for a single track they are unknown and only sent when the user types something.
    val albumArtist = if (album != null) TagField(album.artist, "") else TagField("", UNKNOWN)
    val year = if (album != null) TagField(if (album.year > 0) album.year.toString() else "", "") else TagField("", UNKNOWN)
    val track = commonNumber(tracks.map { it.trackNumber })
    val disc = commonNumber(tracks.map { it.discNumber })
    val lyrics = TagField(existingLyrics.trim(), "No lyrics")

    /** Builds the edit from the changed fields only; everything else stays null (untouched). */
    fun toEdit(albumMode: Boolean, coverImagePath: String?, removeCover: Boolean): TagEditInfo = TagEditInfo(
        title = if (!albumMode && title.changed && title.text.isNotBlank()) title.text.trim() else null,
        artist = if (artist.changed) artist.text.trim() else null,
        album = if (albumName.changed) albumName.text.trim() else null,
        albumArtist = if (albumArtist.changed) albumArtist.text.trim() else null,
        year = number(year),
        track = if (albumMode) null else number(track),
        disc = number(disc),
        coverImagePath = coverImagePath,
        removeCover = removeCover && coverImagePath == null,
        lyrics = if (!albumMode && lyrics.changed) lyrics.text.trim() else null,
    )

    private fun number(field: TagField): UInt? =
        if (field.changed) field.text.trim().toUIntOrNull() ?: 0u else null

    private companion object {
        const val UNKNOWN = "Unchanged"

        fun commonText(values: List<String>): TagField {
            val first = values.firstOrNull().orEmpty()
            return if (values.any { it != first }) TagField("", "Mixed") else TagField(first, "")
        }

        fun commonNumber(values: List<Int>): TagField {
            val first = values.firstOrNull() ?: 0
            return when {
                values.any { it != first } -> TagField("", "Mixed")
                first > 0 -> TagField(first.toString(), "")
                else -> TagField("", "")
            }
        }
    }
}

/** True when [edit] changes at least one tag, lyrics or the cover. */
fun TagEditInfo.hasChanges(): Boolean =
    title != null || artist != null || album != null || albumArtist != null ||
        year != null || track != null || disc != null || coverImagePath != null || removeCover || lyrics != null

private val FourDigits = digitsOnly(4)

/** A Material 3 [AppTextField] with integrated floating [label] bound to [field]. */
@Composable
internal fun TagFieldRow(label: String, field: TagField, modifier: Modifier = Modifier, numeric: Boolean = false) {
    AppTextField(
        value = field.text,
        onValueChange = { field.text = it },
        inputTransformation = if (numeric) FourDigits else null,
        modifier = modifier.fillMaxWidth(),
        label = label,
        placeholder = field.placeholder,
        keyboardType = if (numeric) KeyboardType.Number else KeyboardType.Text,
    )
}
