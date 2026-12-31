@file:OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)

package com.dec.privatemusic.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.dec.privatemusic.player.*
import kotlinx.coroutines.launch

@Composable
internal fun ListeningHistoryScreen(api: CatalogApi, signedIn: Boolean, player: PlayerViewModel, onBack: () -> Unit) {
    var entries by remember(api, signedIn) { mutableStateOf<List<ListeningEntry>>(emptyList()) }
    var error by remember { mutableStateOf<String?>(null) }
    var initialized by remember(api, signedIn) { mutableStateOf(false) }
    var loading by remember(api, signedIn) { mutableStateOf(false) }
    var confirm by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val tracks = remember(entries) { entries.map(ListeningEntry::track) }
    suspend fun refresh() {
        if (!signedIn || loading) return
        loading = true
        try {
            error = catalogAction(api::listeningHistory) { history ->
                entries = history.distinctBy { it.track.key to it.played_at }
                initialized = true
            }
        } finally {
            loading = false
        }
    }
    fun mutate(action: () -> Unit, done: () -> Unit) {
        if (!signedIn || loading) return
        loading = true
        scope.launch {
            try {
                error = catalogAction(action) { done() }
            } finally { loading = false }
        }
    }
    LaunchedEffect(api, signedIn) { refresh() }
    if (confirm) ConfirmListeningAction("Очистить историю прослушиваний?", "Треки исчезнут из списка. Статистика сохранится.", { confirm = false }) {
        confirm = false
        mutate(api::clearListeningHistory) { entries = emptyList() }
    }
    CatalogColumn("История прослушиваний", error, onBack) {
        if (!signedIn) item { Text("Подключите VK, чтобы сохранять историю этого аккаунта.", color = TextMuted) }
        if (signedIn) item {
            Row {
                TextButton({ scope.launch { refresh() } }, enabled = !loading) { Text("Обновить") }
                TextButton({ confirm = true }, enabled = !loading && entries.isNotEmpty()) { Text("Очистить историю") }
            }
        }
        if (loading) item { LinearProgressIndicator(Modifier.fillMaxWidth()) }
        if (signedIn && initialized && !loading && error == null && entries.isEmpty()) item {
            EmptyState(MusicIcon.Queue, "История пока пуста", "Трек появится здесь после прослушивания части композиции.")
        }
        if (signedIn) itemsIndexed(entries, key = { _, item -> "${item.track.key}@${item.played_at}" }) { index, entry ->
            Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                Text(formatQueueHistoryDate(entry.played_at * 1_000L), color = TextMuted, style = MaterialTheme.typography.labelSmall)
                TrackRow(entry.track, false, { player.play(tracks, index) }) {
                    TrackActions(entry.track, player::playNext, player::playLast, "Убрать из истории") {
                        mutate({ api.removeListeningHistory(entry.track) }) {
                            entries = entries.filterNot { it.track.key == entry.track.key }
                        }
                    }
                }
            }
        }
    }
}

private enum class StatsPeriod(val key: String, val label: String) {
    Month("month", "Месяц"), Year("year", "Год"), All("all", "Всё время"),
}

@Composable
internal fun ListeningStatsScreen(api: CatalogApi, signedIn: Boolean, onBack: () -> Unit) {
    var period by remember { mutableStateOf(StatsPeriod.Month) }
    var selection by remember(period) { mutableStateOf<String?>(null) }
    var stats by remember { mutableStateOf<ListeningStats?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var revision by remember { mutableIntStateOf(0) }
    var periodsOpen by remember { mutableStateOf(false) }
    var reset by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    LaunchedEffect(api, signedIn, period, selection, revision) {
        stats = null
        error = null
        if (signedIn) error = catalogAction({ api.listeningStats(period.key, selection) }) { stats = it }
    }
    if (reset) ConfirmListeningAction("Сбросить статистику?", "Накопленные показатели этого аккаунта будут удалены.", { reset = false }) {
        reset = false
        scope.launch { error = catalogAction(api::resetListeningStats) { revision++ } }
    }
    CatalogColumn("Статистика", error, onBack) {
        if (!signedIn) item { Text("Подключите VK, чтобы видеть статистику этого аккаунта.", color = TextMuted) }
        if (signedIn) item {
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                StatsPeriod.entries.forEach { entry ->
                    FilterChip(period == entry, { period = entry }, { Text(entry.label) })
                }
            }
        }
        if (signedIn && error != null) item { TextButton({ revision++ }) { Text("Повторить загрузку") } }
        if (signedIn && stats == null && error == null) item { LinearProgressIndicator(Modifier.fillMaxWidth()) }
        stats?.let { view ->
            val choices = when (period) {
                StatsPeriod.Month -> view.months
                StatsPeriod.Year -> view.years.map(Int::toString)
                StatsPeriod.All -> emptyList()
            }
            if (choices.isNotEmpty()) item {
                Box {
                    OutlinedButton({ periodsOpen = true }) {
                        Text(selection ?: if (period == StatsPeriod.Month) "Текущий месяц" else "Текущий год")
                    }
                    DropdownMenu(periodsOpen, { periodsOpen = false }) {
                        DropdownMenuItem({ Text("Текущий период") }, { selection = null; periodsOpen = false })
                        choices.forEach { choice -> DropdownMenuItem({ Text(choice) }, { selection = choice; periodsOpen = false }) }
                    }
                }
            }
            val summary = view.summary
            if (summary.is_empty) {
                item { EmptyState(MusicIcon.Mix, "За этот период данных пока нет", "Статистика считает время фактического прослушивания.") }
            } else {
                item {
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                        Text("${durationLabel(summary.total_seconds)} музыки", color = Highlight)
                        Text("${summary.plays} прослушиваний", color = TextStrong)
                        Text("${summary.active_days} активных дней", color = TextMuted)
                    }
                }
                if (summary.hour_seconds.any { it > 0 }) item {
                    HourChart(summary.hour_seconds, summary.peak_hour)
                }
                summary.favourite_weekday?.let { day ->
                    val names = listOf("воскресенье", "понедельник", "вторник", "среда", "четверг", "пятница", "суббота")
                    names.getOrNull(day)?.let { name -> item { Text("Любимый день недели — $name", color = TextMuted) } }
                }
                summary.busiest_day?.let { day ->
                    item { Text("Самый активный день — ${day.key}, ${durationLabel(day.seconds)}", color = TextMuted) }
                }
                rankings("Чаще всего слушали", summary.top_tracks)
                rankings("Любимые исполнители", summary.top_artists)
            }
            item {
                Row {
                    TextButton({ revision++ }) { Text("Обновить") }
                    TextButton({ reset = true }, enabled = view.months.isNotEmpty()) { Text("Сбросить статистику") }
                }
            }
        }
    }
}

private fun androidx.compose.foundation.lazy.LazyListScope.rankings(title: String, ranks: List<ListeningRank>) {
    if (ranks.isEmpty()) return
    item { Text(title, style = MaterialTheme.typography.titleLarge, modifier = Modifier.padding(top = 6.dp)) }
    items(ranks) { rank ->
        Column(Modifier.fillMaxWidth().background(Panel, RoundedCornerShape(13.dp)).padding(12.dp)) {
            Text(rank.title, style = MaterialTheme.typography.titleMedium)
            val description = listOfNotNull(rank.subtitle, "${rank.plays} прослушиваний", durationLabel(rank.seconds))
            Text(description.joinToString(" · "), color = TextMuted, style = MaterialTheme.typography.bodySmall)
        }
    }
}

@Composable
private fun HourChart(hours: List<Double>, peakHour: Int?) {
    val maximum = hours.maxOrNull()?.takeIf { it > 0.0 } ?: return
    Column(Modifier.fillMaxWidth().background(Panel, RoundedCornerShape(13.dp)).padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text("По часам", style = MaterialTheme.typography.titleMedium)
        peakHour?.let { Text("Пик в ${it.toString().padStart(2, '0')}:00", color = TextMuted) }
        Canvas(Modifier.fillMaxWidth().height(72.dp).semantics { contentDescription = "Прослушивания по часам" }) {
            val slot = size.width / hours.size
            hours.forEachIndexed { hour, seconds ->
                val height = (seconds / maximum).toFloat() * size.height
                drawRect(Highlight, Offset(hour * slot + 1, size.height - height), Size((slot - 2).coerceAtLeast(1f), height))
            }
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Text("00:00", color = TextMuted, style = MaterialTheme.typography.labelSmall)
            Text("23:00", color = TextMuted, style = MaterialTheme.typography.labelSmall)
        }
    }
}

private fun durationLabel(seconds: Double): String {
    val minutes = (seconds / 60).toLong().coerceAtLeast(0)
    return if (minutes < 60) "$minutes мин" else "${minutes / 60} ч ${minutes % 60} мин"
}

@Composable
private fun ConfirmListeningAction(title: String, details: String, onDismiss: () -> Unit, onConfirm: () -> Unit) {
    AlertDialog(onDismissRequest = onDismiss, title = { Text(title) }, text = { Text(details) },
        confirmButton = { TextButton(onConfirm) { Text("Удалить") } },
        dismissButton = { TextButton(onDismiss) { Text("Отмена") } })
}
