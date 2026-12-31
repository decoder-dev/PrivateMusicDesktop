package com.dec.privatemusic.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.progressSemantics
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.dec.privatemusic.player.CatalogViewModel
import com.dec.privatemusic.player.PlayerState
import com.dec.privatemusic.player.QueueEvent
import com.dec.privatemusic.player.PlayerViewModel
import com.dec.privatemusic.player.SeekGate
import com.dec.privatemusic.player.Track
import com.dec.privatemusic.player.hasUsableOrder
import com.dec.privatemusic.player.supportsLongFormSkip
import com.dec.privatemusic.player.togglePauses
import kotlinx.coroutines.delay

private val PlayerShape = RoundedCornerShape(9.dp)

@Composable
internal fun MiniPlayer(
    state: PlayerState,
    roomForControls: Boolean,
    onOpen: () -> Unit,
    onToggle: () -> Unit,
    onNext: () -> Unit,
    onPrevious: () -> Unit,
    onQueue: () -> Unit,
    onVolume: (Float) -> Unit,
    onSeek: (Double) -> Unit,
    onShuffle: () -> Unit,
    onRepeat: () -> Unit,
) {
    val track = state.track ?: return
    val progress = if (state.duration.isFinite() && state.duration > 0.0 && state.position.isFinite())
        (state.position / state.duration).toFloat().coerceIn(0f, 1f) else 0f
    if (roomForControls) {
        Row(
            Modifier.fillMaxWidth().background(ShellBackground).padding(horizontal = 16.dp, vertical = 5.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            MiniTrackIdentity(track, onOpen, Modifier.weight(0.9f), coverSize = 56)
            Column(Modifier.weight(1.7f), horizontalAlignment = Alignment.CenterHorizontally) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(2.dp)) {
                    GlyphButton(MusicIcon.Shuffle, if (state.shuffle) "Выключить перемешивание" else "Перемешать",
                        onShuffle, active = state.shuffle)
                    GlyphButton(MusicIcon.Previous, "Предыдущий трек", onPrevious)
                    PlayButton(state, onToggle, compact = true, neutral = true)
                    GlyphButton(MusicIcon.Next, "Следующий трек", onNext, enabled = state.can_next)
                    GlyphButton(if (state.repeat == "one") MusicIcon.RepeatOne else MusicIcon.Repeat,
                        when (state.repeat) { "one" -> "Повтор трека"; "all" -> "Повтор очереди"; else -> "Повтор выключен" },
                        onRepeat, active = state.repeat != "off")
                }
                key(track.key, state.queue_index) { PositionControl(state, onSeek, inline = true) }
            }
            Row(Modifier.weight(0.75f), verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.End) {
                GlyphButton(MusicIcon.Queue, "Очередь", onQueue)
                Glyph(MusicIcon.Volume, Modifier.size(18.dp), TextMuted)
                VolumeControl(state.volume, onVolume, Modifier.widthIn(max = 112.dp).weight(1f)
                    .semantics { contentDescription = "Громкость" })
            }
        }
        return
    }
    Column(
        Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 4.dp)
            .clip(PlayerShape).background(RaisedPanel),
    ) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            MiniTrackIdentity(track, onOpen, Modifier.weight(1f), coverSize = 44)
            PlayButton(state, onToggle, compact = true, neutral = true)
            GlyphButton(MusicIcon.Next, "Следующий трек", onNext, enabled = state.can_next)
        }
        Box(Modifier.fillMaxWidth().height(2.dp).progressSemantics(progress).background(Border)) {
            Box(Modifier.fillMaxHeight().fillMaxWidth(progress).background(Highlight))
        }
    }
}

@Composable
private fun MiniTrackIdentity(track: Track, onOpen: () -> Unit, modifier: Modifier, coverSize: Int) {
    val open by rememberUpdatedState(onOpen)
    Row(
        modifier.clip(RoundedCornerShape(6.dp))
            .pointerInput(Unit) {
                val threshold = 32.dp.toPx()
                var dragged = 0f
                detectVerticalDragGestures(
                    onDragStart = { dragged = 0f },
                    onDragEnd = { if (dragged < -threshold) open() },
                    onVerticalDrag = { _, amount -> dragged += amount },
                )
            }
            .clickable(role = Role.Button, onClickLabel = "Открыть плеер", onClick = onOpen)
            .padding(vertical = 3.dp, horizontal = 3.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        CoverArt(Modifier.size(coverSize.dp), track.artwork_url, track.key, radius = 5)
        Column(Modifier.weight(1f)) {
            Text(track.title, style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(track.artist, color = TextMuted, style = MaterialTheme.typography.bodySmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
}

@Composable
internal fun FullPlayer(
    state: PlayerState,
    queue: QueueEvent,
    viewModel: PlayerViewModel,
    catalog: CatalogViewModel,
    signedIn: Boolean,
    onClose: () -> Unit,
    onQueue: () -> Unit,
    onLyrics: () -> Unit,
    onEqualizer: () -> Unit,
    onAudio: () -> Unit,
) {
    val playbackError by viewModel.error.collectAsState()
    val catalogError by catalog.error.collectAsState()
    val timer by viewModel.sleepTimer.collectAsState()
    var visualizer by remember { mutableStateOf(false) }
    var timerOpen by remember { mutableStateOf(false) }
    val showSpectrum = visualizer && LocalWindowInfo.current.isWindowFocused
    DisposableEffect(viewModel, showSpectrum) {
        if (showSpectrum) viewModel.setVisualizer(true)
        onDispose { if (showSpectrum) viewModel.setVisualizer(false) }
    }
    LaunchedEffect(viewModel, timer.remaining != null) {
        while (timer.remaining != null) {
            delay(1_000)
            viewModel.refreshSleepTimer()
        }
    }
    if (timerOpen) {
        SleepTimerDialog(timer, { timerOpen = false }, onExtend = { viewModel.extendSleepTimer(); timerOpen = false }) { seconds, endOfTrack ->
            viewModel.setSleepTimer(seconds, endOfTrack)
            timerOpen = false
        }
    }
    val onTimer: () -> Unit = { timerOpen = true }
    val details: @Composable (Modifier) -> Unit = { modifier ->
        PlayerDetails(modifier, state, queue, viewModel, catalog, signedIn, onQueue, onLyrics,
            onEqualizer, onAudio, onTimer, timer.active, visualizer, { visualizer = !visualizer }, playbackError ?: catalogError)
    }
    BoxWithConstraints(Modifier.fillMaxSize().background(Brush.verticalGradient(
        listOf(playerBackdrop(state.track?.key.orEmpty()), AppBackground, AppBackground)))) {
        val sideBySide = maxWidth >= 740.dp
        val short = maxHeight < 740.dp
        val coverSize = minOf(
            if (sideBySide) (maxWidth - 124.dp) * 0.45f else maxWidth - 48.dp,
            maxHeight * (if (sideBySide) 0.62f else if (short) 0.36f else 0.45f),
            if (sideBySide) 436.dp else 380.dp,
        ).coerceAtLeast(96.dp)
        val track = state.track
        Column(
            Modifier.align(Alignment.TopCenter).widthIn(max = 980.dp).fillMaxWidth()
                .verticalScroll(rememberScrollState()).padding(horizontal = if (sideBySide) 36.dp else 20.dp, vertical = 18.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                GlyphButton(MusicIcon.Back, "Закрыть плеер", onClose)
                Text("СЕЙЧАС ИГРАЕТ", Modifier.weight(1f), textAlign = TextAlign.Center,
                    color = TextStrong, style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.Bold)
                GlyphButton(MusicIcon.Timer, if (timer.active) "Таймер сна включён" else "Таймер сна",
                    onTimer, active = timer.active)
            }
            Spacer(Modifier.height(if (sideBySide) 44.dp else if (short) 8.dp else 16.dp))
            val cover: @Composable () -> Unit = {
                Box(Modifier.size(coverSize)) {
                    CoverArt(Modifier.fillMaxSize(), track?.artwork_url, track?.key.orEmpty(), radius = 9)
                    if (showSpectrum) {
                        val bands by viewModel.spectrum.collectAsState()
                        Spectrum(bands, Modifier.align(Alignment.BottomCenter).fillMaxWidth().height(72.dp).padding(10.dp))
                    }
                }
            }
            if (sideBySide) {
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(40.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    cover()
                    details(Modifier.weight(1f))
                }
            } else {
                cover()
                Spacer(Modifier.height(if (short) 10.dp else 20.dp))
                details(Modifier.fillMaxWidth())
            }
        }
    }
}

@Composable
private fun PlayerDetails(
    modifier: Modifier,
    state: PlayerState,
    queue: QueueEvent,
    viewModel: PlayerViewModel,
    catalog: CatalogViewModel,
    signedIn: Boolean,
    onQueue: () -> Unit,
    onLyrics: () -> Unit,
    onEqualizer: () -> Unit,
    onAudio: () -> Unit,
    onTimer: () -> Unit,
    timerActive: Boolean,
    visualizer: Boolean,
    onVisualizer: () -> Unit,
    error: String?,
) {
    val library by catalog.libraryState.collectAsState()
    val favoriteCopies by catalog.favoriteCopies.collectAsState()
    val canFavorite by catalog.canFavorite.collectAsState()
    val favorite = state.track?.let { track ->
        val copyKey = favoriteCopies[track.key]?.key
        library.items.firstOrNull { it.key == track.key || it.key == copyKey }
    }
    val needsCheck = favorite == null && !library.complete
    val track = state.track
    var showFavoriteCheck by remember(catalog, track?.key) { mutableStateOf(false) }
    Column(modifier, horizontalAlignment = Alignment.CenterHorizontally) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f), horizontalAlignment = Alignment.Start) {
                Text(track?.title ?: "Ничего не играет",
                    style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.Bold,
                    maxLines = 2, overflow = TextOverflow.Ellipsis)
                track?.let {
                    Text(it.artist, Modifier.padding(top = 4.dp), color = TextMuted,
                        style = MaterialTheme.typography.titleMedium,
                        maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
            if (signedIn) GlyphButton(
                if (favorite == null) MusicIcon.Heart else MusicIcon.HeartFilled,
                when {
                    favorite != null -> "Убрать из моей музыки"
                    library.loading -> "Проверка медиатеки"
                    needsCheck -> "Проверить, есть ли трек в моей музыке"
                    else -> "Добавить в мою музыку"
                },
                {
                    showFavoriteCheck = needsCheck
                    if (needsCheck) catalog.loadAllLibrary() else track?.let(catalog::toggleFavorite)
                },
                enabled = track != null && track.owner_id != 0L &&
                    (canFavorite || (needsCheck && !library.initialized && !library.loading)),
                active = favorite != null,
            )
        }
        if (signedIn && showFavoriteCheck && library.error == null) {
            val result = when {
                favorite != null -> "Трек уже в твоей музыке."
                library.loading -> "Проверяем медиатеку…"
                library.complete -> "Трека нет в твоей музыке. Нажми на сердечко, чтобы добавить."
                else -> "Пока проверена только часть медиатеки."
            }
            Text(result, Modifier.semantics { liveRegion = LiveRegionMode.Polite }, color = TextMuted,
                style = MaterialTheme.typography.bodySmall, textAlign = TextAlign.Center)
        }
        if (state.status == "loading" || state.status == "buffering") {
            Text(if (state.status == "loading") "Загрузка трека" else "Буферизация",
                color = Highlight, style = MaterialTheme.typography.labelMedium)
        }
        Spacer(Modifier.height(12.dp))
        key(track?.key, state.queue_index) {
            PositionControl(state, onSeek = { target -> viewModel.seek(target, track?.key, state.queue_index) })
        }
        if (state.supportsLongFormSkip) {
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                TextButton({ viewModel.skipLongForm(-30, state) }) { Text("Назад на 30 с") }
                TextButton({ viewModel.skipLongForm(30, state) }) { Text("Вперёд на 30 с") }
            }
        }
        Row(
            Modifier.fillMaxWidth().padding(top = 10.dp),
            horizontalArrangement = Arrangement.SpaceEvenly,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            GlyphButton(MusicIcon.Shuffle, if (state.shuffle) "Выключить перемешивание" else "Перемешать",
                viewModel::toggleShuffle, enabled = track != null, active = state.shuffle)
            GlyphButton(MusicIcon.Previous, "Предыдущий трек", viewModel::previous, enabled = track != null)
            PlayButton(state, viewModel::toggle)
            GlyphButton(MusicIcon.Next, "Следующий трек", viewModel::next, enabled = state.can_next)
            val repeatLabel = when (state.repeat) {
                "one" -> "Повтор трека"
                "all" -> "Повтор очереди"
                else -> "Повтор выключен"
            }
            GlyphButton(if (state.repeat == "one") MusicIcon.RepeatOne else MusicIcon.Repeat,
                "Режим повтора. $repeatLabel", viewModel::cycleRepeat, enabled = track != null, active = state.repeat != "off")
        }
        Row(Modifier.fillMaxWidth().padding(top = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            GlyphButton(if (state.volume == 0f) MusicIcon.Mute else MusicIcon.Volume,
                if (state.volume == 0f) "Включить звук" else "Выключить звук", viewModel::toggleMute)
            VolumeControl(state.volume, viewModel::setVolume,
                Modifier.weight(1f).semantics { contentDescription = "Громкость" })
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            PlayerShortcut("Текст", MusicIcon.Lyrics, onLyrics, Modifier.weight(1f), enabled = track != null)
            PlayerShortcut("Очередь", MusicIcon.Queue, onQueue, Modifier.weight(1f))
            PlayerShortcut("Эквалайзер", MusicIcon.Equalizer, onEqualizer, Modifier.weight(1.3f))
            Box(Modifier.weight(1f)) {
                var more by remember { mutableStateOf(false) }
                PlayerShortcut("Ещё", MusicIcon.More, { more = true }, Modifier.fillMaxWidth(), active = timerActive || visualizer)
                DropdownMenu(more, { more = false }) {
                    if (signedIn && track != null && track.owner_id != 0L) {
                        DropdownMenuItem({ Text("Скачать трек") }, { more = false; catalog.download(track) })
                        DropdownMenuItem({ Text("Меньше такого") }, { more = false; catalog.adjustTaste(track, "less") })
                        DropdownMenuItem({ Text("Не предлагать этот трек") }, { more = false; catalog.adjustTaste(track, "tracks") })
                        DropdownMenuItem({ Text("Не предлагать исполнителя") }, { more = false; catalog.adjustTaste(track, "artists") })
                    }
                    DropdownMenuItem({ Text(if (timerActive) "Таймер сна включён" else "Таймер сна") }, {
                        more = false
                        onTimer()
                    })
                    DropdownMenuItem({ Text("Настройки звука") }, {
                        more = false
                        onAudio()
                    })
                    DropdownMenuItem({ Text(if (visualizer) "Скрыть визуализатор" else "Визуализатор") }, {
                        more = false
                        onVisualizer()
                    })
                }
            }
        }
        val order = remember(queue) { if (queue.hasUsableOrder()) queue.playbackIndices else emptyList() }
        val nextIndex = order.getOrNull(queue.currentPosition + 1)
            ?: order.firstOrNull()?.takeIf { state.repeat == "all" }
        val next = nextIndex?.let(queue.tracks::getOrNull)
        if (queue.tracks.getOrNull(queue.current ?: -1)?.key == track?.key && queue.current != null && next != null && state.repeat != "one") {
            Text("Далее · ${next.title}", Modifier.padding(top = 10.dp), color = TextMuted,
                style = MaterialTheme.typography.bodySmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        if (error != null) ErrorNotice(error)
        else if (signedIn && needsCheck) library.error?.let { ErrorNotice(it) }
    }
}

@Composable
private fun PlayerShortcut(
    label: String,
    icon: MusicIcon,
    onClick: () -> Unit,
    modifier: Modifier,
    enabled: Boolean = true,
    active: Boolean = false,
) {
    val color = when {
        !enabled -> TextMuted.copy(alpha = 0.45f)
        active -> Highlight
        else -> TextStrong
    }
    Column(
        modifier.heightIn(min = 54.dp).clip(RoundedCornerShape(12.dp))
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .padding(horizontal = 2.dp, vertical = 6.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(4.dp, Alignment.CenterVertically),
    ) {
        Glyph(icon, Modifier.size(20.dp), color)
        Text(label, color = color, textAlign = TextAlign.Center, style = MaterialTheme.typography.labelMedium)
    }
}

@Composable
private fun Spectrum(bands: List<Float>, modifier: Modifier) {
    if (bands.isEmpty()) return
    Canvas(modifier.clip(RoundedCornerShape(10.dp)).background(AppBackground.copy(alpha = 0.72f))) {
        val slot = size.width / bands.size
        bands.forEachIndexed { index, level ->
            val height = (size.height - 10.dp.toPx()) * level.coerceIn(0f, 1f)
            drawRect(Highlight, Offset(slot * index + slot * 0.15f, size.height - 5.dp.toPx() - height),
                Size(slot * 0.70f, height))
        }
    }
}

@Composable
private fun PositionControl(state: PlayerState, onSeek: (Double) -> Unit, inline: Boolean = false) {
    val scope = rememberCoroutineScope()
    var settle by remember { mutableIntStateOf(0) }
    val gate = remember { SeekGate(scope, onSettle = { settle += 1 }) }
    var requested by remember { mutableFloatStateOf(0f) }
    val duration = state.duration.toFloat().takeIf { it.isFinite() && it > 0f } ?: 1f
    gate.track(state.track?.key)
    val position = if (settle >= 0 && gate.shouldRender(state.position)) {
        state.position.toFloat().takeIf { it.isFinite() } ?: 0f
    } else requested
    val currentTime = formatTime(position.coerceIn(0f, duration).toInt())
    val totalTime = formatTime(state.duration.takeIf { it.isFinite() && it >= 0 }?.toInt() ?: 0)
    val slider: @Composable (Modifier) -> Unit = { modifier ->
        MusicTransportSlider(
            value = position.coerceIn(0f, duration),
            onValueChange = { gate.preview(); requested = it },
            onValueChangeFinished = {
                val target = requested.toDouble()
                if (gate.commitPreviewed(target)) onSeek(target)
            },
            enabled = state.track != null && state.duration.isFinite() && state.duration > 0.0,
            valueRange = 0f..duration,
            modifier = modifier.semantics { contentDescription = "Позиция трека" },
            activeColor = if (inline) TextStrong else Highlight,
        )
    }
    if (inline) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(currentTime, color = TextMuted, style = MaterialTheme.typography.labelMedium)
            slider(Modifier.weight(1f))
            Text(totalTime, color = TextMuted, style = MaterialTheme.typography.labelMedium)
        }
    } else {
        Column(Modifier.fillMaxWidth()) {
            slider(Modifier.fillMaxWidth())
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Text(currentTime, color = TextMuted, style = MaterialTheme.typography.labelMedium)
                Text(totalTime, color = TextMuted, style = MaterialTheme.typography.labelMedium)
            }
        }
    }
}

/** Keep a drag local and commit once; fast sliders must not flood transport commands. */
@Composable
private fun VolumeControl(volume: Float, onCommit: (Float) -> Unit, modifier: Modifier) {
    var draft by remember { mutableStateOf<Float?>(null) }
    MusicTransportSlider(
        value = draft ?: volume.takeIf { it.isFinite() }?.coerceIn(0f, 1f) ?: 0f,
        onValueChange = { draft = it },
        onValueChangeFinished = { draft?.let(onCommit); draft = null },
        modifier = modifier,
    )
}

/** Use the platform slider for touch, focus, keyboard and accessibility. Only
 * its painted track and thumb are replaced; the gesture/commit contract is unchanged. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun MusicTransportSlider(
    value: Float,
    onValueChange: (Float) -> Unit,
    onValueChangeFinished: () -> Unit,
    modifier: Modifier,
    enabled: Boolean = true,
    valueRange: ClosedFloatingPointRange<Float> = 0f..1f,
    activeColor: Color = Highlight,
) {
    val paint = if (enabled) activeColor else TextMuted.copy(alpha = 0.48f)
    Slider(
        value = value,
        onValueChange = onValueChange,
        onValueChangeFinished = onValueChangeFinished,
        modifier = modifier,
        enabled = enabled,
        valueRange = valueRange,
        colors = SliderDefaults.colors(activeTrackColor = paint, inactiveTrackColor = Border, thumbColor = TextStrong),
        thumb = {
            Box(Modifier.size(12.dp).clip(CircleShape).background(if (enabled) TextStrong else TextMuted))
        },
        track = { slider ->
            val fraction = ((slider.value - valueRange.start) / (valueRange.endInclusive - valueRange.start))
                .takeIf { it.isFinite() }?.coerceIn(0f, 1f) ?: 0f
            Box(Modifier.fillMaxWidth().height(4.dp).clip(CircleShape).background(Border)) {
                Box(Modifier.fillMaxHeight().fillMaxWidth(fraction).background(paint, CircleShape))
            }
        },
    )
}

@Composable
private fun PlayButton(state: PlayerState, onClick: () -> Unit, compact: Boolean = false, neutral: Boolean = false) {
    val playing = state.togglePauses
    val label = if (playing) "Пауза" else "Воспроизвести"
    Button(
        onClick,
        Modifier.size(if (compact) 44.dp else 66.dp).semantics { contentDescription = label },
        enabled = state.track != null,
        shape = CircleShape,
        contentPadding = PaddingValues(0.dp),
        colors = ButtonDefaults.buttonColors(containerColor = if (neutral) TextStrong else Highlight,
            contentColor = if (neutral) AppBackground else MaterialTheme.colorScheme.onPrimary),
    ) {
        Glyph(if (playing) MusicIcon.Pause else MusicIcon.Play, Modifier.size(if (compact) 19.dp else 29.dp),
            if (neutral) AppBackground else MaterialTheme.colorScheme.onPrimary)
    }
}

@Composable
internal fun TrackActions(
    track: Track,
    onPlayNext: ((Track) -> Unit)?,
    onPlayLast: ((Track) -> Unit)?,
    extraLabel: String,
    onExtra: () -> Unit,
) {
    var expanded by remember(track.key) { mutableStateOf(false) }
    Box {
        GlyphButton(MusicIcon.More, "Действия с треком ${track.title}", { expanded = true })
        DropdownMenu(expanded, { expanded = false }) {
            if (onPlayNext != null) {
                DropdownMenuItem({ Text("Воспроизвести следующим") }, { expanded = false; onPlayNext(track) })
            }
            if (onPlayLast != null) {
                DropdownMenuItem({ Text("В конец очереди") }, { expanded = false; onPlayLast(track) })
            }
            DropdownMenuItem({ Text(extraLabel) }, { expanded = false; onExtra() })
        }
    }
}

@Composable
internal fun QueueScreen(
    queue: QueueEvent,
    onBack: () -> Unit,
    viewModel: PlayerViewModel,
    onHistory: (() -> Unit)? = null,
) {
    val (tracks, current) = queue
    val valid = remember(queue) { queue.hasUsableOrder() }
    // Never use an invalid engine slot as a list index or a destructive action target.
    val playbackOrder = remember(queue, valid) { if (valid) queue.playbackIndices else emptyList() }
    val firstUpcoming = if (valid) queue.currentPosition + 1 else 0
    val error by viewModel.error.collectAsState()
    var confirmClear by remember(queue) { mutableStateOf(false) }
    LaunchedEffect(viewModel) { viewModel.refreshQueue() }
    if (confirmClear) {
        AlertDialog(
            onDismissRequest = { confirmClear = false },
            title = { Text("Очистить следующие треки?") },
            text = { Text("Текущий трек продолжит играть. Если включён микс, очередь перестанет пополняться.") },
            confirmButton = { TextButton({ confirmClear = false; viewModel.clearUpcoming(queue) }) { Text("Очистить") } },
            dismissButton = { TextButton({ confirmClear = false }) { Text("Отмена") } },
        )
    }
    LazyColumn(
        Modifier.fillMaxSize(),
        contentPadding = PaddingValues(horizontal = 20.dp, vertical = 24.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        item {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                GlyphButton(MusicIcon.Back, "Назад", onBack)
                PageTitle("Очередь", Modifier.weight(1f))
            }
            Row(horizontalArrangement = Arrangement.spacedBy(4.dp), verticalAlignment = Alignment.CenterVertically) {
                if (onHistory != null) TextButton(onHistory) { Text("История") }
                if (valid && tracks.size > firstUpcoming) {
                    TextButton({ confirmClear = true }) { Text("Очистить следующие") }
                }
            }
            if (error != null) ErrorNotice(error.orEmpty())
        }
        if (!valid) {
            item {
                ErrorNotice("Не удалось прочитать порядок очереди.")
                TextButton(viewModel::refreshQueue) { Text("Обновить очередь") }
            }
        } else if (tracks.isNotEmpty() && queue.currentPosition >= 0) {
            item {
                val previous = queue.currentPosition
                Text("Трек ${previous + 1} из ${tracks.size} · Далее: ${tracks.size - previous - 1}",
                    color = TextMuted, style = MaterialTheme.typography.labelMedium)
            }
        } else if (tracks.isEmpty()) {
            item { EmptyState(MusicIcon.Queue, "Очередь пуста", "Воспроизведи трек или микс, чтобы заполнить очередь.") }
        }
        itemsIndexed(playbackOrder) { position, index ->
            val track = tracks[index]
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                val section = when {
                    index == current -> "Сейчас играет"
                    position == firstUpcoming -> "Далее"
                    position == 0 -> "Недавно играло"
                    else -> null
                }
                if (section != null) Text(section, color = TextMuted, style = MaterialTheme.typography.labelLarge)
                TrackRow(track, active = index == current, onClick = { viewModel.jump(index, queue) }) {
                    QueueTrackActions(
                        track.title,
                        onMoveUp = if (position > firstUpcoming) {
                            { viewModel.moveUpcoming(index, playbackOrder[position - 1], queue) }
                        } else null,
                        onMoveDown = if (position >= firstUpcoming && position < playbackOrder.lastIndex) {
                            { viewModel.moveUpcoming(index, playbackOrder[position + 1], queue) }
                        } else null,
                        onRemove = { viewModel.removeFromQueue(index, queue) },
                    )
                }
            }
        }
    }
}

@Composable
private fun QueueTrackActions(title: String, onMoveUp: (() -> Unit)?, onMoveDown: (() -> Unit)?, onRemove: () -> Unit) {
    var actions by remember(title) { mutableStateOf(false) }
    Box {
        GlyphButton(MusicIcon.More, "Действия с треком $title", { actions = true })
        DropdownMenu(actions, { actions = false }) {
            if (onMoveUp != null) DropdownMenuItem({ Text("Выше в очереди") }, { actions = false; onMoveUp() })
            if (onMoveDown != null) DropdownMenuItem({ Text("Ниже в очереди") }, { actions = false; onMoveDown() })
            DropdownMenuItem({ Text("Убрать из очереди") }, { actions = false; onRemove() })
        }
    }
}
