package com.dec.privatemusic.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.dec.privatemusic.player.AudioPreferences
import com.dec.privatemusic.player.PlayerViewModel
import com.dec.privatemusic.player.SoundPreset
import com.dec.privatemusic.player.SoundPresetSettings
import kotlinx.coroutines.launch

private sealed interface PresetDialog {
    data class Name(val entry: SoundPreset? = null) : PresetDialog
    data class Delete(val entry: SoundPreset) : PresetDialog
    data object Import : PresetDialog
}

/** Local sound profiles are deliberately separate from route and stream settings. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun SoundPresetPanel(viewModel: PlayerViewModel, preferences: AudioPreferences) {
    val page by viewModel.soundPresetPage.collectAsState()
    val busy by viewModel.soundPresetBusy.collectAsState()
    val equalizer by viewModel.equalizer.collectAsState()
    val current = SoundPresetSettings(preferences.normalization, preferences.processing, equalizer)
    val clipboard = LocalClipboardManager.current
    val scope = rememberCoroutineScope()
    var dialog by remember { mutableStateOf<PresetDialog?>(null) }
    var notice by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(viewModel) { viewModel.refreshSoundPresets() }

    Column(
        Modifier.fillMaxWidth().background(Panel, RoundedCornerShape(14.dp)).padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text("Мои пресеты звука", style = MaterialTheme.typography.titleLarge)
        Text("Сохраняются эквалайзер, нормализация и обработка. Устройство вывода, качество потока и аккаунт не включаются.",
            color = TextMuted, style = MaterialTheme.typography.bodySmall)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Button(enabled = page.loaded && !busy && page.items.size < 50, onClick = { notice = null; dialog = PresetDialog.Name() }) { Text("Сохранить текущий") }
            OutlinedButton(enabled = page.loaded && !busy && page.items.size < 50, onClick = { notice = null; dialog = PresetDialog.Import }) { Text("Импорт JSON") }
            TextButton(enabled = !busy, onClick = { viewModel.refreshSoundPresets() }) { Text("Обновить") }
        }
        if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
        if (page.error != null && dialog == null) ErrorNotice(page.error!!)
        notice?.let { Text(it, color = Highlight, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }, style = MaterialTheme.typography.bodySmall) }
        if (page.loaded && page.items.isEmpty() && page.error == null) {
            Text("Своих пресетов пока нет. Сначала настройте звук, затем сохраните его здесь.", color = TextMuted)
        }
        if (!page.loaded && !busy && page.error == null) Text("Загрузка пресетов…", color = TextMuted)
        page.items.forEach { entry -> key(entry.id) {
            var menu by remember { mutableStateOf(false) }
            val matches = current == entry.settings
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text(entry.name, Modifier.weight(1f), fontWeight = FontWeight.SemiBold)
                    Box {
                        TextButton(enabled = !busy, onClick = { menu = true }) { Text("Ещё") }
                        DropdownMenu(menu, { menu = false }) {
                            DropdownMenuItem(text = { Text("Переименовать") }, onClick = { menu = false; notice = null; dialog = PresetDialog.Name(entry) })
                            DropdownMenuItem(text = { Text("Копировать JSON") }, onClick = {
                                menu = false; notice = null
                                viewModel.exportSoundPreset(entry.id) { raw -> scope.launch {
                                    clipboard.setText(AnnotatedString(raw)); notice = "JSON скопирован."
                                } }
                            })
                            DropdownMenuItem(text = { Text("Удалить") }, onClick = { menu = false; notice = null; dialog = PresetDialog.Delete(entry) })
                        }
                    }
                }
                val description = buildList {
                    add(if (entry.settings.equalizer == null) "Эквалайзер выкл." else "Эквалайзер · 10 полос")
                    if (entry.settings.normalization) add("Нормализация")
                    if (entry.settings.processing.compression) add("Сжатие")
                    if (entry.settings.processing.spatial) add("Стерео")
                }.joinToString(" · ")
                Text(description, color = TextMuted, style = MaterialTheme.typography.bodySmall)
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(enabled = !busy && !matches, onClick = { notice = null; viewModel.applySoundPreset(entry.id) }) {
                        Text(if (matches) "Уже применён" else "Применить")
                    }
                    if (matches) Text("Совпадает с текущим звуком", Modifier.weight(1f), color = Highlight, style = MaterialTheme.typography.bodySmall)
                }
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            }
        } }
    }

    dialog?.let { shown -> key(shown) {
        var attempted by remember { mutableStateOf(false) }
        fun close() { dialog = null }
        when (shown) {
            is PresetDialog.Name -> {
                var name by remember { mutableStateOf(shown.entry?.name.orEmpty()) }
                AlertDialog(onDismissRequest = { if (!busy) close() },
                    title = { Text(if (shown.entry == null) "Сохранить пресет" else "Переименовать пресет") },
                    text = { Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedTextField(name, { name = it }, label = { Text("Название") }, enabled = !busy, singleLine = true,
                            modifier = Modifier.fillMaxWidth(), supportingText = { Text("До 48 символов") })
                        if (attempted) page.error?.let { ErrorNotice(it) }
                    } },
                    confirmButton = { TextButton(enabled = !busy && name.trim().isNotEmpty() && name.trim().length <= 48, onClick = {
                        attempted = true
                        val saved = { scope.launch { close(); notice = "Пресет сохранён." }; Unit }
                        val entry = shown.entry
                        if (entry == null) viewModel.saveSoundPreset(name, saved) else viewModel.renameSoundPreset(entry.id, name, saved)
                    }) { Text("Сохранить") } },
                    dismissButton = { TextButton(enabled = !busy, onClick = { close() }) { Text("Отмена") } })
            }
            is PresetDialog.Import -> {
                var document by remember { mutableStateOf("") }
                AlertDialog(onDismissRequest = { if (!busy) close() }, title = { Text("Импорт пресета") },
                    text = { Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text("Вставьте JSON Private Music. Пресет сохранится, но не изменит звук без вашего действия.", color = TextMuted)
                        OutlinedTextField(document, { document = it }, label = { Text("JSON пресета") }, enabled = !busy,
                            minLines = 3, maxLines = 7, modifier = Modifier.fillMaxWidth())
                        if (attempted) page.error?.let { ErrorNotice(it) }
                    } },
                    confirmButton = { TextButton(enabled = !busy && document.isNotBlank() && document.encodeToByteArray().size <= 16 * 1024, onClick = {
                        attempted = true
                        viewModel.importSoundPreset(document) { scope.launch { close(); notice = "Пресет импортирован." } }
                    }) { Text("Сохранить") } },
                    dismissButton = { TextButton(enabled = !busy, onClick = { close() }) { Text("Отмена") } })
            }
            is PresetDialog.Delete -> AlertDialog(onDismissRequest = { if (!busy) close() }, title = { Text("Удалить пресет?") },
                text = { Column { Text("«${shown.entry.name}» исчезнет из списка. Текущие настройки звука не изменятся."); if (attempted) page.error?.let { ErrorNotice(it) } } },
                confirmButton = { TextButton(enabled = !busy, onClick = {
                    attempted = true
                    viewModel.deleteSoundPreset(shown.entry.id) { scope.launch { close(); notice = "Пресет удалён." } }
                }) { Text("Удалить") } },
                dismissButton = { TextButton(enabled = !busy, onClick = { close() }) { Text("Отмена") } })
        }
    } }
}
