package com.dec.privatemusic.desktop

import com.dec.privatemusic.player.PlaybackSessionKey
import com.dec.privatemusic.player.PlayerState
import com.dec.privatemusic.player.SessionState
import com.dec.privatemusic.player.playbackKey
import com.dec.privatemusic.player.togglePauses
import java.io.File
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.file.Files
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

internal const val APP_TITLE = "Private Music"
internal data class DesktopPlayback(
    val title: String = APP_TITLE,
    val hasTrack: Boolean = false,
    val wantsGlobalKeys: Boolean = false,
    val canNext: Boolean = false,
)

internal fun PlayerState.desktopPlayback(): DesktopPlayback {
    val shown = track ?: return DesktopPlayback()
    // Never use URLs (may contain signed parameters), paths, keys or session data as a title fallback.
    fun label(value: String) = value.asSequence().filterNot {
        it.isISOControl() || it in '\u2028'..'\u202e' || it in '\u2066'..'\u2069'
    }.take(160).joinToString("").trim()
    val caption = listOf(label(shown.artist), label(shown.title)).filter(String::isNotBlank).joinToString(" · ")
    val statusText = if (status == "paused") " · Пауза" else ""
    return DesktopPlayback(
        title = if (caption.isEmpty()) APP_TITLE else "$caption$statusText | $APP_TITLE",
        hasTrack = true,
        wantsGlobalKeys = togglePauses || status == "paused",
        canNext = can_next,
    )
}

internal data class DesktopTrackTarget(val session: PlaybackSessionKey, val trackKey: String, val slot: Int?)
internal fun desktopTarget(state: PlayerState, session: SessionState): DesktopTrackTarget? =
    state.track?.let { DesktopTrackTarget(session.playbackKey(), it.key, state.queue_index) }

internal suspend fun importDesktopAudio(files: Iterable<File>, import: (File) -> Unit): String? {
    var failed = 0
    val paths = HashSet<java.nio.file.Path>()
    for (file in files) {
        currentCoroutineContext().ensureActive()
        try {
            if (paths.add(file.toPath().toAbsolutePath().normalize())) import(file)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            failed++
        }
    }
    return if (failed == 0) null else "Не удалось импортировать файлов: $failed."
}

private const val MAX_LRC_BYTES = 256 * 1024
internal fun readDesktopLrc(file: File): String {
    require(file.extension.equals("lrc", ignoreCase = true)) { "Выбери файл с расширением .lrc." }
    val path = file.toPath()
    require(Files.isRegularFile(path)) { "Выбери обычный LRC-файл." }
    val tooLarge = "LRC должен быть не больше 256 КБ."
    require(Files.size(path) <= MAX_LRC_BYTES) { tooLarge }
    val bytes = Files.newInputStream(path).use { it.readNBytes(MAX_LRC_BYTES + 1) }
    require(bytes.size <= MAX_LRC_BYTES) { tooLarge }
    val (charset, skip) = when {
        bytes.size >= 3 && bytes[0] == 0xef.toByte() && bytes[1] == 0xbb.toByte() && bytes[2] == 0xbf.toByte() -> Charsets.UTF_8 to 3
        bytes.size >= 2 && bytes[0] == 0xff.toByte() && bytes[1] == 0xfe.toByte() -> Charsets.UTF_16LE to 2
        bytes.size >= 2 && bytes[0] == 0xfe.toByte() && bytes[1] == 0xff.toByte() -> Charsets.UTF_16BE to 2
        else -> Charsets.UTF_8 to 0
    }
    val text = try {
        charset.newDecoder().decode(ByteBuffer.wrap(bytes, skip, bytes.size - skip)).toString()
    } catch (_: CharacterCodingException) {
        throw IllegalArgumentException("Сохрани LRC в UTF-8 или UTF-16 с BOM.")
    }
    require('\u0000' !in text) { "В файле нет корректного текста LRC." }
    require(text.toByteArray(Charsets.UTF_8).size <= MAX_LRC_BYTES) { tooLarge }
    return text
}

/** A file picker may have been open while playback or the account changed. Check a fresh native snapshot. */
internal suspend fun readCurrentDesktopLrc(
    file: File,
    shown: DesktopTrackTarget?,
    current: suspend () -> DesktopTrackTarget?,
): String {
    val changed = "Трек или аккаунт изменился. Открой текст нужного трека заново."
    require(shown != null && current() == shown) { changed }
    val result = readDesktopLrc(file)
    require(current() == shown) { changed }
    return result
}
