package com.dec.privatemusic.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.dec.privatemusic.player.PlayerViewModel
import com.dec.privatemusic.player.QueueHistoryItem
import com.dec.privatemusic.player.playbackKey
import com.dec.privatemusic.player.SessionState
import com.dec.privatemusic.player.formatQueueHistoryDate

@Composable
internal fun QueueHistoryScreen(viewModel: PlayerViewModel, session: SessionState, onBack: () -> Unit) {
    val current by viewModel.historyPage.collectAsState()
    val key = session.playbackKey()
    val page = current.takeIf { it.scope == key }
    val entries = page?.entries.orEmpty()
    val error = page?.error
    val playbackError by viewModel.error.collectAsState()
    var selected by remember(key, page) { mutableStateOf<QueueHistoryItem?>(null) }
    LaunchedEffect(viewModel, key) { viewModel.refreshQueueHistory(session) }

    selected?.let { entry ->
        AlertDialog(
            onDismissRequest = { selected = null },
            title = { Text("Восстановить очередь?") },
            text = { Text("«${entry.title}» будет готов к воспроизведению с позиции ${formatTime(entry.position.toInt())}.") },
            confirmButton = {
                TextButton({ selected = null; page?.let { viewModel.restoreQueue(entry.id, it) } }) { Text("Восстановить") }
            },
            dismissButton = { TextButton({ selected = null }) { Text("Отмена") } },
        )
    }
    LazyColumn(
        Modifier.fillMaxSize(),
        contentPadding = PaddingValues(horizontal = 20.dp, vertical = 24.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        item {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                GlyphButton(MusicIcon.Back, "Назад к очереди", onBack)
                PageTitle("История очередей", Modifier.weight(1f))
            }
        }
        (error ?: playbackError)?.let { item { ErrorNotice(it) } }
        if (error != null) item { TextButton({ viewModel.refreshQueueHistory(session) }) { Text("Повторить") } }
        if (page == null || page.loading) {
            item { Text("Загрузка истории очередей…", color = TextMuted) }
        } else if (entries.isEmpty() && error == null) {
            item { EmptyState(MusicIcon.Queue, "История пока пуста", "Предыдущая очередь сохраняется при замене или редактировании.") }
        }
        items(entries, key = { it.id }) { entry ->
            Column(
                Modifier.fillMaxWidth().background(Panel, RoundedCornerShape(14.dp)).padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Text(entry.title, style = MaterialTheme.typography.titleLarge, maxLines = 2, overflow = TextOverflow.Ellipsis)
                Text(entry.artist, color = TextMuted, style = MaterialTheme.typography.bodyMedium)
                Text(
                    "${formatQueueHistoryDate(entry.saved_at)} · Треков: ${entry.count} · ${formatTime(entry.position.toInt())}",
                    color = TextMuted, style = MaterialTheme.typography.labelMedium,
                )
                TextButton({ selected = entry }, Modifier.align(Alignment.End)) { Text("Восстановить") }
            }
        }
    }
}
