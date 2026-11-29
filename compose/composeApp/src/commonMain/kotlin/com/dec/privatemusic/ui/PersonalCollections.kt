@file:OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)

package com.dec.privatemusic.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.dec.privatemusic.player.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.roundToInt
import kotlin.time.Clock

private val ruleTitles = mapOf(
    "forgotten" to "Давно не слушал",
    "recent" to "Недавно добавлено",
    "month" to "Любимые за месяц",
    "offline" to "Скачанное избранное",
)

private suspend fun loadSmartPlaylist(api: CatalogApi, rule: SmartRule): List<Track> {
    val library = LinkedHashMap<String, Track>()
    var offset: Int? = 0
    while (offset != null) {
        val requested = offset
        val page = withContext(Dispatchers.Default) { api.library(requested) }
        page.items.forEach { library.putIfAbsent(it.key, it) }
        if (rule.kind == "recent" && library.size >= rule.limit) break
        offset = page.next_offset?.takeIf { it > requested && page.items.isNotEmpty() }
    }
    return withContext(Dispatchers.Default) {
        val tracks = library.values.toList()
        when (rule.kind) {
            "offline" -> {
                val downloaded = api.downloads().mapTo(HashSet()) { it.track.key }
                tracks.filter { it.key in downloaded }
            }
            "month" -> {
                val plays = api.monthPlays()
                tracks.filter { (plays[it.key] ?: 0) > 0 }.sortedByDescending { plays[it.key] ?: 0 }
            }
            "forgotten" -> {
                val history = api.listeningHistory().associate { it.track.key to it.played_at }
                val since = Clock.System.now().epochSeconds - rule.days * 86_400L
                tracks.filter { (history[it.key] ?: 0) < since }.sortedBy { history[it.key] ?: 0 }
            }
            else -> tracks
        }.take(rule.limit)
    }
}

@Composable
internal fun SmartPlaylistsScreen(api: CatalogApi, player: PlayerViewModel, onBack: () -> Unit) {
    var rules by remember(api) { mutableStateOf<List<SmartRule>?>(null) }
    var selectedId by remember(api) { mutableStateOf<String?>(null) }
    var tracks by remember { mutableStateOf<List<Track>>(emptyList()) }
    var waiting by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var menu by remember { mutableStateOf(false) }
    var editor by remember { mutableStateOf(false) }
    var initial by remember { mutableStateOf<SmartRule?>(null) }
    var remove by remember { mutableStateOf(false) }
    var revision by remember { mutableIntStateOf(0) }
    val scope = rememberCoroutineScope()
    val active = rules?.firstOrNull { it.id == selectedId } ?: rules?.firstOrNull()
    LaunchedEffect(api) { error = catalogAction(api::smartRules) { rules = it } }
    LaunchedEffect(api, active, revision) {
        tracks = emptyList()
        if (active == null) return@LaunchedEffect
        waiting = true
        try {
            tracks = loadSmartPlaylist(api, active)
            error = null
        } catch (failure: kotlinx.coroutines.CancellationException) {
            throw failure
        } catch (failure: Exception) {
            error = failure.message ?: "Не удалось загрузить подборку."
        } finally {
            waiting = false
        }
    }
    if (editor) SmartRuleEditor(initial, { editor = false }) { rule, done ->
        val previous = rules.orEmpty()
        val next = if (initial == null) previous + rule else previous.map { if (it.id == rule.id) rule else it }
        scope.launch {
            val failure = catalogAction({ api.saveSmartRules(next) }) {
                rules = next
                selectedId = rule.id
                editor = false
            }
            done(failure)
        }
    }
    if (remove && active != null) {
        AlertDialog(onDismissRequest = { remove = false }, title = { Text("Удалить правило?") }, text = { Text(active.title) },
            confirmButton = { TextButton({
                remove = false
                val next = rules.orEmpty().filterNot { it.id == active.id }
                scope.launch { error = catalogAction({ api.saveSmartRules(next) }) { rules = next; selectedId = null } }
            }) { Text("Удалить") } },
            dismissButton = { TextButton({ remove = false }) { Text("Отмена") } })
    }
    CatalogColumn("Умные плейлисты", error, onBack) {
        if (rules == null && error == null) item { LinearProgressIndicator(Modifier.fillMaxWidth()) }
        item {
            FlowRow(horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                Box {
                    OutlinedButton({ menu = true }, enabled = active != null) { Text(active?.title ?: "Выбрать правило") }
                    DropdownMenu(menu, { menu = false }) {
                        rules.orEmpty().forEach { rule ->
                            DropdownMenuItem({ Text(rule.title) }, { selectedId = rule.id; menu = false })
                        }
                    }
                }
                TextButton({ initial = null; editor = true }, enabled = rules != null) { Text("Создать") }
                if (active != null) {
                    TextButton({ initial = active; editor = true }) { Text("Настроить") }
                    TextButton({ remove = true }) { Text("Удалить правило") }
                    TextButton({ revision++ }, enabled = !waiting) { Text("Обновить") }
                }
            }
        }
        if (waiting) item { LinearProgressIndicator(Modifier.fillMaxWidth()) }
        if (!waiting && active != null && error == null && tracks.isEmpty()) {
            item { EmptyState(MusicIcon.Note, "Нет треков по правилу", "Выберите другое правило или настройте это.") }
        }
        itemsIndexed(tracks, key = { _, track -> track.key }) { index, track ->
            TrackRow(track, false, { player.play(tracks, index) }) {
                TrackActions(track, player::playNext, player::playLast, "Скачать трек") {
                    scope.launch { error = catalogAction({ api.download(track) }) }
                }
            }
        }
    }
}

@Composable
private fun SmartRuleEditor(
    original: SmartRule?, onDismiss: () -> Unit,
    onSave: (SmartRule, (String?) -> Unit) -> Unit,
) {
    var title by remember { mutableStateOf(original?.title.orEmpty()) }
    var kind by remember { mutableStateOf(original?.kind ?: "recent") }
    var days by remember { mutableStateOf((original?.days ?: 30).toString()) }
    var limit by remember { mutableStateOf((original?.limit ?: 100).toString()) }
    var matching by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    val parsedDays = days.toIntOrNull()
    val parsedLimit = limit.toIntOrNull()
    AlertDialog(onDismissRequest = { if (!busy) onDismiss() }, title = { Text("Правило плейлиста") }, text = {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedTextField(title, { title = it.take(128) }, singleLine = true, label = { Text("Название") })
            Box {
                OutlinedButton({ matching = true }) { Text(ruleTitles.getValue(kind)) }
                DropdownMenu(matching, { matching = false }) {
                    ruleTitles.forEach { (key, label) -> DropdownMenuItem({ Text(label) }, { kind = key; matching = false }) }
                }
            }
            if (kind == "forgotten") OutlinedTextField(days, { days = it.filter(Char::isDigit).take(4) },
                label = { Text("За сколько дней не слушали") }, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number))
            OutlinedTextField(limit, { limit = it.filter(Char::isDigit).take(4) },
                label = { Text("Количество треков") }, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number))
            error?.let { ErrorNotice(it) }
        }
    }, confirmButton = {
        TextButton(enabled = !busy && title.isNotBlank() && (parsedLimit ?: 0) in 1..5000 && (kind != "forgotten" || (parsedDays ?: 0) in 1..3650),
            onClick = {
                busy = true
                val id = original?.id ?: "rule-${Clock.System.now().toEpochMilliseconds()}"
                val rule = SmartRule(id, title.trim(), kind, parsedDays ?: 30, requireNotNull(parsedLimit))
                onSave(rule) { failure -> error = failure; busy = false }
            }) { Text("Сохранить") }
    }, dismissButton = { TextButton(onDismiss, enabled = !busy) { Text("Отмена") } })
}

@Composable
internal fun TasteScreen(api: CatalogApi, titles: Map<String, String>, onBack: () -> Unit) {
    var preferences by remember { mutableStateOf<TastePreferences?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var saving by remember { mutableStateOf(false) }
    var confirmReset by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    LaunchedEffect(api) { error = catalogAction(api::taste) { preferences = it } }
    fun save(change: (TastePreferences) -> TastePreferences) {
        saving = true
        scope.launch {
            try {
                error = catalogAction({
                    change(api.taste()).also { api.setTaste(it) }
                }) { preferences = it }
            } finally {
                saving = false
            }
        }
    }
    if (confirmReset) AlertDialog(onDismissRequest = { confirmReset = false }, title = { Text("Сбросить вкусы Selena?") },
        confirmButton = { TextButton({ confirmReset = false; save { TastePreferences(familiar = it.familiar) } }) { Text("Сбросить") } },
        dismissButton = { TextButton({ confirmReset = false }) { Text("Отмена") } })
    CatalogColumn("Вкусы Selena", error, onBack) {
        if (preferences == null && error == null) item { LinearProgressIndicator(Modifier.fillMaxWidth()) }
        preferences?.let { value ->
            item {
                var novelty by remember(value.novelty) { mutableFloatStateOf(value.novelty.toFloat()) }
                Text("${novelty.roundToInt()}% новой музыки", style = MaterialTheme.typography.titleLarge)
                Slider(novelty, { novelty = it }, Modifier.fillMaxWidth().semantics { contentDescription = "Доля новой музыки" },
                    enabled = !saving, valueRange = 0f..100f, steps = 9, onValueChangeFinished = {
                        save { it.copy(novelty = novelty.roundToInt()) }
                    })
                Text("Предпочтения применяются к подборкам и радио.", color = TextMuted)
            }
            val list = listOf("Исключённые треки" to value.tracks, "Исключённые исполнители" to value.artists, "Реже в подборках" to value.less)
            list.forEachIndexed { category, (title, entries) ->
                if (entries.isNotEmpty()) item { Text(title, style = MaterialTheme.typography.titleLarge) }
                entries.forEach { key ->
                    item {
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                            Text(titles[key] ?: key, Modifier.weight(1f))
                            TextButton(enabled = !saving, onClick = {
                                save { current -> when (category) {
                                    0 -> current.copy(tracks = current.tracks - key)
                                    1 -> current.copy(artists = current.artists - key)
                                    else -> current.copy(less = current.less - key)
                                } }
                            }) { Text("Вернуть") }
                        }
                    }
                }
            }
            item { TextButton({ confirmReset = true }, enabled = !saving) { Text("Сбросить предпочтения") } }
        }
    }
}
