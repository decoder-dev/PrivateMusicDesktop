package com.dec.privatemusic.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.dec.privatemusic.player.PlayerViewModel
import com.dec.privatemusic.player.desktopOutputSelection
import kotlin.math.roundToInt

@Composable
internal fun AudioSettingsScreen(
    viewModel: PlayerViewModel,
    onBack: () -> Unit,
    onOpenSystemOutput: (() -> Boolean)? = null,
) {
    val preferences by viewModel.audioPreferences.collectAsState()
    val outputs by viewModel.outputDevices.collectAsState()
    val playbackError by viewModel.error.collectAsState()
    var routeError by remember { mutableStateOf(false) }
    var fade by remember(preferences.crossfade_seconds) {
        mutableFloatStateOf(preferences.crossfade_seconds.toFloat())
    }
    LaunchedEffect(viewModel) {
        if (desktopOutputSelection) viewModel.refreshOutputDevices()
    }

    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(20.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Column(
            Modifier.widthIn(max = 740.dp).fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                GlyphButton(MusicIcon.Back, "Назад к плееру", onBack)
                PageTitle("Настройки звука", Modifier.weight(1f))
            }
            playbackError?.let { ErrorNotice(it) }
            Column(
                Modifier.fillMaxWidth().background(Panel, RoundedCornerShape(14.dp)).padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Text("Переходы между треками", style = MaterialTheme.typography.titleLarge)
                AudioSwitch(
                    "Предзагрузка",
                    "Заранее готовит следующий трек. Использует дополнительный трафик и память.",
                    preferences.prefetch,
                ) { viewModel.setTransitions(prefetch = it) }
                AudioSwitch(
                    "Без пауз",
                    "Следующий трек начинается сразу после текущего.",
                    preferences.gapless,
                    enabled = preferences.prefetch,
                ) { viewModel.setTransitions(gapless = it) }
                val duration = if (fade == 0f) "Выключен" else "${fade.toString().removeSuffix(".0").replace('.', ',')} с"
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    Text("Плавный переход", style = MaterialTheme.typography.titleMedium)
                    Text(duration, color = if (preferences.prefetch) Highlight else TextMuted)
                }
                MusicSlider(
                    value = fade,
                    onValueChange = { fade = it },
                    onValueChangeFinished = { viewModel.setTransitions(crossfadeSeconds = fade.toDouble()) },
                    enabled = preferences.prefetch,
                    valueRange = 0f..10f,
                    steps = 19,
                    modifier = Modifier.fillMaxWidth().semantics { contentDescription = "Плавный переход" },
                )
                Text(
                    if (preferences.prefetch) "Смешивает конец текущего трека с началом следующего."
                    else "Включите предзагрузку, чтобы настроить переход.",
                    color = TextMuted, style = MaterialTheme.typography.bodySmall,
                )
            }
            Column(
                Modifier.fillMaxWidth().background(Panel, RoundedCornerShape(14.dp)).padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                AudioSwitch(
                    "Нормализация громкости",
                    "Сглаживает разницу громкости между треками. Применяется со следующего запуска трека.",
                    preferences.normalization,
                    onChange = viewModel::setNormalization,
                )
                Text("Устройство вывода", style = MaterialTheme.typography.titleMedium)
                when {
                    desktopOutputSelection -> OutputSelector(
                        selected = preferences.output_device,
                        outputs = outputs,
                        onSelect = viewModel::setOutputDevice,
                        onRefresh = viewModel::refreshOutputDevices,
                    )
                    onOpenSystemOutput != null -> {
                        OutlinedButton({ routeError = !runCatching(onOpenSystemOutput).getOrDefault(false) }) {
                            Text("Открыть системный переключатель")
                        }
                        if (routeError) Text("Переключатель пока недоступен. Откройте вывод медиа в панели Android.", color = TextMuted)
                    }
                    else -> Text("Выберите вывод медиа в системной панели Android.", color = TextMuted,
                        style = MaterialTheme.typography.bodyMedium)
                }
            }
            Column(
                Modifier.fillMaxWidth().background(Panel, RoundedCornerShape(14.dp)).padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Text("Обработка звука", style = MaterialTheme.typography.titleLarge)
                ProcessingSlider("Предусиление", preferences.processing.preamp, -12f..6f, steps = 35,
                    format = { "${it.toString().removeSuffix(".0").replace('.', ',')} дБ" }) { gain ->
                    viewModel.updateAudioProcessing { it.copy(preamp = gain) }
                }
                AudioSwitch("Сжатие динамического диапазона", "Делает громкие фрагменты тише.", preferences.processing.compression) { value ->
                    viewModel.updateAudioProcessing { it.copy(compression = value) }
                }
                AudioSwitch("Расширение стерео", "Расширяет стереокартину на стереовыходе. На моно не действует.", preferences.processing.spatial) { value ->
                    viewModel.updateAudioProcessing { it.copy(spatial = value) }
                }
                ProcessingSlider("Ширина стерео", preferences.processing.spatialIntensity, 0f..1f,
                    steps = 19, enabled = preferences.processing.spatial,
                    format = { "${(it * 100).roundToInt()}%" }) { width ->
                    viewModel.updateAudioProcessing { it.copy(spatialIntensity = width) }
                }
            }
            SoundPresetPanel(viewModel, preferences)
            Column(
                Modifier.fillMaxWidth().background(Panel, RoundedCornerShape(14.dp)).padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Text("Воспроизведение", style = MaterialTheme.typography.titleLarge)
                AudioSwitch("Высокое качество", "При наличии нескольких вариантов качество применяется со следующего трека.",
                    preferences.high_quality) { viewModel.setPlaybackPreferences(highQuality = it) }
                AudioSwitch("Пропускать недоступные треки", "Переходит дальше после исчерпания попыток восстановления трека.",
                    preferences.advance_on_error) { viewModel.setPlaybackPreferences(advanceOnError = it) }
            }
        }
    }
}

@Composable
private fun ProcessingSlider(
    label: String,
    value: Float,
    range: ClosedFloatingPointRange<Float>,
    steps: Int,
    enabled: Boolean = true,
    format: (Float) -> String,
    onCommit: (Float) -> Unit,
) {
    var draft by remember(value) { mutableFloatStateOf(value) }
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
        Text(label, style = MaterialTheme.typography.titleMedium)
        Text(format(draft), color = if (enabled) Highlight else TextMuted)
    }
    MusicSlider(draft, { draft = it }, Modifier.fillMaxWidth().semantics { contentDescription = label },
        enabled = enabled, valueRange = range, steps = steps, neutralValue = if (range.start < 0f && range.endInclusive > 0f) 0f else null, onValueChangeFinished = { onCommit(draft) })
}

@Composable
private fun AudioSwitch(
    title: String,
    detail: String,
    checked: Boolean,
    enabled: Boolean = true,
    onChange: (Boolean) -> Unit,
) {
    Row(
        Modifier.fillMaxWidth()
            .toggleable(value = checked, enabled = enabled, role = Role.Switch, onValueChange = onChange)
            .semantics { contentDescription = title },
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.titleMedium, color = if (enabled) TextStrong else TextMuted)
            Text(detail, color = TextMuted, style = MaterialTheme.typography.bodySmall)
        }
        Switch(checked, onCheckedChange = null, enabled = enabled)
    }
}

@Composable
private fun OutputSelector(
    selected: String?,
    outputs: List<String>,
    onSelect: (String?) -> Unit,
    onRefresh: () -> Unit,
) {
    var expanded by remember { mutableStateOf(false) }
    val defaultLabel = "Системное устройство"
    Box(Modifier.fillMaxWidth()) {
        OutlinedButton({ expanded = true }, Modifier.fillMaxWidth()) {
            Text(selected ?: defaultLabel, maxLines = 2, overflow = TextOverflow.Ellipsis)
        }
        DropdownMenu(expanded, { expanded = false }, Modifier.widthIn(min = 180.dp, max = 420.dp)) {
            DropdownMenuItem({ Text(defaultLabel) }, { expanded = false; onSelect(null) })
            outputs.forEach { name ->
                DropdownMenuItem({ Text(name) }, { expanded = false; onSelect(name) })
            }
        }
    }
    if (selected != null && selected !in outputs) {
        Text("Устройство недоступно. Используется системный выход.", color = TextMuted,
            style = MaterialTheme.typography.bodySmall)
    }
    TextButton(onRefresh) { Text("Обновить список устройств") }
}
