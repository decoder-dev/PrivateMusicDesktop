package com.dec.privatemusic.ui

import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import com.dec.privatemusic.player.CatalogApi
import com.dec.privatemusic.player.PlayerViewModel
import com.dec.privatemusic.player.Track
import kotlinx.coroutines.launch

typealias LocalAudioPicker = ((String?) -> Unit) -> Unit
typealias LrcPicker = ((Result<String?>) -> Unit) -> Unit

@Composable
internal fun LocalAudioScreen(api: CatalogApi, player: PlayerViewModel, pick: LocalAudioPicker?, onBack: () -> Unit) {
    var tracks by remember(api) { mutableStateOf<List<Track>>(emptyList()) }
    var error by remember { mutableStateOf<String?>(null) }
    var importing by remember { mutableStateOf(false) }
    var pendingRemoval by remember { mutableStateOf<Track?>(null) }
    val scope = rememberCoroutineScope()
    suspend fun load() = catalogAction(api::localAudio) { entries -> tracks = entries.map { it.track } }
    LaunchedEffect(api) { error = load() }

    pendingRemoval?.let { track ->
        AlertDialog(onDismissRequest = { pendingRemoval = null }, title = { Text("Удалить локальную копию?") },
            text = { Text(track.title) },
            confirmButton = { TextButton({
                pendingRemoval = null
                scope.launch { error = catalogAction({ api.removeDownload(track.key) }) { tracks = tracks.filterNot { it.key == track.key } } }
            }) { Text("Удалить") } },
            dismissButton = { TextButton({ pendingRemoval = null }) { Text("Отмена") } })
    }
    CatalogColumn("Локальные файлы", error, onBack) {
        if (pick != null) item {
            Button(enabled = !importing, onClick = {
                importing = true
                pick { importError ->
                    scope.launch {
                        importing = false
                        val loadError = load()
                        error = importError ?: loadError
                    }
                }
            }) { Text(if (importing) "Импортируем…" else "Импортировать файлы") }
        }
        if (tracks.isEmpty() && error == null) item {
            EmptyState(MusicIcon.Note, "Локальных треков пока нет", "Поддерживаются MP3, M4A, AAC, WAV и FLAC.")
        }
        itemsIndexed(tracks, key = { _, track -> track.key }) { index, track ->
            TrackRow(track, false, { player.play(tracks, index) }) {
                TrackActions(track, player::playNext, player::playLast, "Удалить локальную копию") { pendingRemoval = track }
            }
        }
    }
}
