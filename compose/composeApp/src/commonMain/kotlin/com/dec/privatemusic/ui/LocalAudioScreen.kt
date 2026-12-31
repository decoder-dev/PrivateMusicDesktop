package com.dec.privatemusic.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.dec.privatemusic.player.CatalogApi
import com.dec.privatemusic.player.DownloadDetails
import com.dec.privatemusic.player.LocalAudioLabels
import com.dec.privatemusic.player.PlayerViewModel
import com.dec.privatemusic.player.Track
import com.dec.privatemusic.player.isLocalTrackKey
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

typealias LocalAudioPicker = ((String?) -> Unit) -> Unit
typealias LrcPicker = ((Result<String?>) -> Unit) -> Unit

@Composable
internal fun LocalAudioScreen(api: CatalogApi, player: PlayerViewModel, pick: LocalAudioPicker?, onBack: () -> Unit) {
    key(api) { LocalAudioContent(api, player, pick, onBack) }
}

@Composable
private fun LocalAudioContent(api: CatalogApi, player: PlayerViewModel, pick: LocalAudioPicker?, onBack: () -> Unit) {
    var tracks by remember { mutableStateOf<List<Track>>(emptyList()) }
    var error by remember { mutableStateOf<String?>(null) }
    var loading by remember { mutableStateOf(true) }
    var importing by remember { mutableStateOf(false) }
    var editingKey by rememberSaveable { mutableStateOf<String?>(null) }
    var removingKey by rememberSaveable { mutableStateOf<String?>(null) }
    var notice by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()
    suspend fun reload(): String? {
        loading = true
        return try {
            catalogAction(api::localAudio) { rows -> tracks = rows.map { it.track }.filter { isLocalTrackKey(it.key) } }
        } finally {
            loading = false
        }
    }
    LaunchedEffect(Unit) { error = reload() }

    tracks.firstOrNull { it.key == editingKey }?.let { track ->
        LocalAudioEditor(api, track, onDismiss = { editingKey = null }, onSaved = { saved ->
            tracks = tracks.map { if (it.key == saved.key) saved else it }
            error = null
            notice = "Сведения сохранены."
            editingKey = null
        })
    }
    tracks.firstOrNull { it.key == removingKey }?.let { track ->
        LocalRemovalDialog(api, track, onDismiss = { removingKey = null }, onRemoved = { removed ->
            tracks = tracks.filterNot { it.key == track.key }
            error = null
            notice = if (removed) "Локальная копия удалена." else "Копия уже была удалена."
            removingKey = null
        })
    }

    val busy = loading || importing
    CatalogColumn("Локальные файлы", error, onBack) {
        if (pick != null && !api.isDemo) {
            item {
                Button(enabled = !busy, onClick = {
                    if (busy) return@Button
                    importing = true
                    error = null
                    notice = null
                    try {
                        pick { importError ->
                            scope.launch {
                                // Some files in a multi-select can succeed even when others failed.
                                try { val loadError = reload(); error = importError ?: loadError }
                                finally { importing = false }
                            }
                        }
                    } catch (cancelled: CancellationException) {
                        importing = false
                        throw cancelled
                    } catch (_: Exception) {
                        importing = false
                        error = "Не удалось открыть выбор файлов."
                    }
                }) { Text(if (importing) "Импортируем…" else "Импортировать файлы") }
            }
            item { Text("Копия сохранится в приложении. Исходный файл останется без изменений.", color = TextMuted) }
        } else {
            item { Text(if (api.isDemo) "Импорт недоступен в деморежиме." else "Выбор файлов недоступен в этой сборке.", color = TextMuted) }
        }
        notice?.let { message -> item {
            Text(message, Modifier.semantics { liveRegion = LiveRegionMode.Polite }, color = TextMuted)
        } }
        if (busy) item { LinearProgressIndicator(Modifier.fillMaxWidth()) }
        if (!busy && error != null) item {
            TextButton(onClick = { scope.launch { error = reload() } }) { Text("Обновить список") }
        }
        if (tracks.isEmpty() && !busy && error == null) item {
            EmptyState(MusicIcon.Note, "Локальных треков пока нет", "Поддерживаются MP3, M4A, AAC, WAV и FLAC.")
        }
        itemsIndexed(tracks, key = { _, track -> track.key }) { index, track ->
            TrackRow(track, false, { player.play(tracks, index) }) {
                var menu by remember(track.key) { mutableStateOf(false) }
                Box {
                    GlyphButton(MusicIcon.More, "Действия с треком ${track.title}", { menu = true }, enabled = !busy)
                    DropdownMenu(menu && !busy, { menu = false }) {
                        DropdownMenuItem({ Text("Изменить сведения") }, { menu = false; notice = null; editingKey = track.key })
                        DropdownMenuItem({ Text("Воспроизвести следующим") }, { menu = false; player.playNext(track) })
                        DropdownMenuItem({ Text("В конец очереди") }, { menu = false; player.playLast(track) })
                        DropdownMenuItem({ Text("Удалить локальную копию") }, { menu = false; notice = null; removingKey = track.key })
                    }
                }
            }
        }
    }
}

@Composable
private fun LocalAudioEditor(api: CatalogApi, track: Track, onDismiss: () -> Unit, onSaved: (Track) -> Unit) {
    var title by rememberSaveable(track.key) { mutableStateOf(track.title) }
    var artist by rememberSaveable(track.key) { mutableStateOf(track.artist) }
    var album by rememberSaveable(track.key) { mutableStateOf(track.album_title.orEmpty()) }
    var details by remember(track.key) { mutableStateOf<DownloadDetails?>(null) }
    var loading by remember(track.key) { mutableStateOf(true) }
    var saving by remember(track.key) { mutableStateOf(false) }
    var readError by remember(track.key) { mutableStateOf<String?>(null) }
    var saveError by remember(track.key) { mutableStateOf<String?>(null) }
    var attempt by remember(track.key) { mutableIntStateOf(0) }
    val scope = rememberCoroutineScope()
    LaunchedEffect(track.key, attempt) {
        loading = true
        readError = null
        try { readError = catalogAction({ api.downloadDetails(track.key) }) { details = it } }
        finally { loading = false }
    }
    val labels = LocalAudioLabels(title, artist, album)
    val available = !loading && readError == null && details?.available == true
    val enabled = available && !saving
    val validation = labels.validationError()
    val canSave = labels.canSave(track, available, saving)
    AlertDialog(
        onDismissRequest = { if (!saving) onDismiss() },
        title = { Text("Сведения о файле") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Изменения видны только в этом приложении. Теги исходного файла и библиотека VK не изменятся.",
                    style = MaterialTheme.typography.bodyMedium)
                val facts = details
                when {
                    loading -> LinearProgressIndicator(Modifier.fillMaxWidth())
                    readError != null -> readError?.let { ErrorNotice(it) }
                    !available -> ErrorNotice("Локальная копия недоступна. Закройте окно и импортируйте исходный файл ещё раз.")
                    facts != null -> Text("${facts.format} · ${facts.bytes} байт", color = TextMuted)
                }
                if (!loading && !available) TextButton(onClick = { attempt++ }) { Text("Проверить ещё раз") }
                OutlinedTextField(title, { title = it; saveError = null }, Modifier.fillMaxWidth(),
                    label = { Text("Название") }, enabled = enabled, singleLine = true)
                OutlinedTextField(artist, { artist = it; saveError = null }, Modifier.fillMaxWidth(),
                    label = { Text("Исполнитель (необязательно)") }, enabled = enabled, singleLine = true)
                OutlinedTextField(album, { album = it; saveError = null }, Modifier.fillMaxWidth(),
                    label = { Text("Альбом (необязательно)") }, enabled = enabled, singleLine = true)
                if (available && validation != null) ErrorNotice(validation)
                saveError?.let { ErrorNotice(it) }
            }
        },
        confirmButton = {
            TextButton(enabled = canSave, onClick = {
                if (saving || !canSave) return@TextButton
                saving = true
                saveError = null
                scope.launch {
                    try {
                        val failure = catalogAction({ api.editLocalAudioMetadata(track.key, labels) }) { saved -> onSaved(saved.track) }
                        if (failure != null) { saveError = failure; attempt++ }
                    } finally { saving = false }
                }
            }) { Text(if (saving) "Сохраняем…" else "Сохранить") }
        },
        dismissButton = { TextButton(onClick = onDismiss, enabled = !saving) { Text("Отмена") } },
    )
}

@Composable
private fun LocalRemovalDialog(api: CatalogApi, track: Track, onDismiss: () -> Unit, onRemoved: (Boolean) -> Unit) {
    var busy by remember(track.key) { mutableStateOf(false) }
    var error by remember(track.key) { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()
    AlertDialog(
        onDismissRequest = { if (!busy) onDismiss() },
        title = { Text("Удалить локальную копию?") },
        text = { Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("Копия «${track.title}» и её подписи будут удалены из локальной медиатеки. Исходный файл останется на устройстве.")
            error?.let { ErrorNotice(it) }
        } },
        confirmButton = {
            TextButton(enabled = !busy, onClick = {
                if (busy) return@TextButton
                busy = true
                error = null
                scope.launch {
                    // A false result means another view already removed this entry.
                    try { error = catalogAction({ api.removeDownload(track.key) }, onRemoved) }
                    finally { busy = false }
                }
            }) { Text(if (busy) "Удаляем…" else "Удалить копию") }
        },
        dismissButton = { TextButton(onClick = onDismiss, enabled = !busy) { Text("Отмена") } },
    )
}
