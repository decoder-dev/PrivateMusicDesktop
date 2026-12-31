package com.dec.privatemusic.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.dec.privatemusic.player.*
import kotlinx.coroutines.launch

private enum class Screen(val title: String, val icon: MusicIcon) {
    Home("Главная", MusicIcon.Home),
    Search("Поиск", MusicIcon.Search),
    Mixes("Миксы", MusicIcon.Mix),
    Downloads("Загрузки", MusicIcon.Download),
    Profile("Профиль", MusicIcon.Profile),
    Library("Медиатека", MusicIcon.Note),
    ListeningHistory("История прослушиваний", MusicIcon.Queue),
    LocalAudio("Локальные файлы", MusicIcon.Note),
    Statistics("Статистика", MusicIcon.Mix),
    Smart("Умные плейлисты", MusicIcon.Mix),
    Taste("Вкусы Selena", MusicIcon.Mix),
    Player("Плеер", MusicIcon.Note),
    Queue("Очередь", MusicIcon.Queue),
    QueueHistory("История очередей", MusicIcon.Queue),
    Audio("Настройки звука", MusicIcon.Equalizer),
    Lyrics("Текст песни", MusicIcon.Lyrics),
    Equalizer("Эквалайзер", MusicIcon.Equalizer),
}

private fun Screen.requiresSession() = this == Screen.Search || this == Screen.Mixes || this == Screen.Library || this == Screen.Smart || this == Screen.Taste

private val MainScreens = listOf(Screen.Home, Screen.Search, Screen.Mixes, Screen.Downloads, Screen.Profile)

@Composable
fun PrivateMusicApp(
    viewModel: PlayerViewModel,
    sessionViewModel: SessionViewModel,
    onLogin: (() -> Unit)?,
    onLogout: () -> Unit,
    bindBackHandler: @Composable (Boolean, () -> Unit) -> Unit = { _, _ -> },
    onOpenSystemOutput: (() -> Boolean)? = null,
    onImportLocalAudio: LocalAudioPicker? = null,
    onPickLrc: LrcPicker? = null,
) {
    val observedState by viewModel.state.collectAsState()
    val observedQueue by viewModel.queue.collectAsState()
    val observedError by viewModel.error.collectAsState()
    val session by sessionViewModel.state.collectAsState()
    val playbackKey = session.playbackKey()
    var boundPlaybackKey by remember(viewModel) { mutableStateOf<PlaybackSessionKey?>(null) }
    val playerBound = boundPlaybackKey == playbackKey
    val currentPlayerState = viewModel.state.value
    val currentQueue = viewModel.queue.value
    val currentError = viewModel.error.value
    val state = if (!playerBound) PlayerState() else observedState.takeIf { it == currentPlayerState } ?: currentPlayerState
    val queue = if (!playerBound) QueueEvent() else observedQueue.takeIf { it == currentQueue } ?: currentQueue
    val playerError = if (!playerBound) null else observedError.takeIf { it == currentError } ?: currentError
    val catalogApi = remember(session.generation, session.signed_in) { platformCatalogApi() }
    // Platform API is often a shared singleton; account generation, not object
    // identity, owns the catalog and any in-flight results.
    val catalog = remember(catalogApi, session.generation, session.signed_in) { CatalogViewModel(catalogApi) }
    var libraryPath by remember(catalog) { mutableStateOf<List<LibrarySelection>>(emptyList()) }
    val (libraryState, recommendationsState, downloadsState) = key(catalog) {
        val library by catalog.libraryState.collectAsState()
        val recommendations by catalog.recommendationsState.collectAsState()
        val downloads by catalog.downloadsState.collectAsState()
        Triple(library, recommendations, downloads)
    }
    val library = libraryState.items
    val recommendations = recommendationsState.value
    val tracks = when {
        catalog.isDemo -> library.ifEmpty { recommendations.ifEmpty { demoTracks } }
        session.signed_in -> library.ifEmpty { recommendations }
        else -> emptyList()
    }
    var screen by remember(session.generation, session.signed_in) { mutableStateOf(Screen.Home) }
    var history by remember(session.generation, session.signed_in) { mutableStateOf<List<Screen>>(emptyList()) }

    LaunchedEffect(viewModel) { viewModel.start(sessionViewModel::refresh) }
    LaunchedEffect(sessionViewModel) { sessionViewModel.start() }
    LaunchedEffect(viewModel, playbackKey) {
        viewModel.bindSession(session)
        boundPlaybackKey = playbackKey
    }
    LaunchedEffect(catalog, session.signed_in) { if (session.signed_in) catalog.start() }
    LaunchedEffect(session.signed_in, screen) {
        if (!session.signed_in && !catalog.isDemo && screen.requiresSession()) {
            screen = Screen.Profile
        }
    }
    DisposableEffect(viewModel) { onDispose { viewModel.close() } }
    DisposableEffect(sessionViewModel) { onDispose { sessionViewModel.close() } }
    DisposableEffect(catalog) { onDispose { catalog.close() } }

    fun available(destination: Screen): Screen = when {
        destination.requiresSession() && !session.signed_in && !catalog.isDemo -> Screen.Profile
        else -> destination
    }

    fun navigate(destination: Screen) {
        history = emptyList()
        screen = available(destination)
    }

    fun open(destination: Screen) {
        if (screen == destination) return
        val index = history.indexOfLast { it == destination }
        history = if (index >= 0) history.take(index) else history + screen
        screen = destination
    }

    fun openPlayer() = open(Screen.Player)
    fun openQueue() = open(Screen.Queue)

    fun goBack() {
        if (screen == Screen.Library && libraryPath.isNotEmpty()) {
            libraryPath = libraryPath.dropLast(1)
            return
        }
        screen = available(history.lastOrNull() ?: Screen.Home)
        history = history.dropLast(1)
    }

    fun openLibrary(selection: LibrarySelection?) {
        if (screen != Screen.Library) {
            open(Screen.Library)
            libraryPath = emptyList()
        }
        if (selection != null && libraryPath.lastOrNull() != selection) libraryPath += selection
    }

    bindBackHandler(screen != Screen.Home, ::goBack)

    MusicTheme {
        BoxWithConstraints(Modifier.fillMaxSize().background(AppBackground)) {
            val wide = maxWidth >= 820.dp
            Row(Modifier.fillMaxSize()) {
                if (wide) DesktopNavigation(screen, ::navigate)
                Scaffold(
                    modifier = Modifier.weight(1f),
                    containerColor = AppBackground,
                    bottomBar = {
                        Column(Modifier.fillMaxWidth().navigationBarsPadding()) {
                            if (state.track != null && screen != Screen.Player) {
                                MiniPlayer(
                                    state = state,
                                    roomForControls = wide,
                                    onOpen = ::openPlayer,
                                    onToggle = viewModel::toggle,
                                    onNext = viewModel::next,
                                    onPrevious = viewModel::previous,
                                    onQueue = ::openQueue,
                                    onVolume = viewModel::setVolume,
                                )
                            }
                            if (!wide && screen != Screen.Player) MobileNavigation(screen, ::navigate)
                        }
                    },
                ) { padding ->
                    Box(Modifier.fillMaxSize().padding(padding), contentAlignment = Alignment.TopCenter) {
                        Box(Modifier.widthIn(max = 1180.dp).fillMaxSize()) {
                            key(session.generation, session.signed_in) { when (screen) {
                                Screen.Home -> HomeScreen(
                                    state = state,
                                    signedIn = session.signed_in || catalog.isDemo,
                                    tracks = tracks,
                                    libraryShown = library.isNotEmpty(),
                                    playerError = playerError,
                                    libraryState = libraryState,
                                    recommendationsState = recommendationsState,
                                    downloadsState = downloadsState,
                                    onLoadMore = catalog::loadMoreLibrary,
                                    onLoadAll = catalog::loadAllLibrary,
                                    onRefreshLibrary = catalog::refreshLibrary,
                                    onRefreshRecommendations = catalog::refreshRecommendations,
                                    onRefreshDownloads = catalog::refreshDownloads,
                                    onPlay = viewModel::play,
                                    onDownload = catalog::download,
                                    onPlayNext = viewModel::playNext,
                                    onPlayLast = viewModel::playLast,
                                    onOpenPlayer = ::openPlayer,
                                    onOpenQueue = ::openQueue,
                                    onOpenProfile = { navigate(Screen.Profile) },
                                    onOpenLibrary = { openLibrary(null) },
                                )
                                Screen.Player -> FullPlayer(
                                    state = state,
                                    queue = queue,
                                    viewModel = viewModel,
                                    catalog = catalog,
                                    signedIn = session.signed_in || catalog.isDemo,
                                    onClose = ::goBack,
                                    onQueue = ::openQueue,
                                    onLyrics = { open(Screen.Lyrics) },
                                    onEqualizer = { open(Screen.Equalizer) },
                                    onAudio = { open(Screen.Audio) },
                                )
                                Screen.Queue -> QueueScreen(queue, ::goBack, viewModel) { open(Screen.QueueHistory) }
                                Screen.QueueHistory -> QueueHistoryScreen(viewModel, session, ::goBack)
                                Screen.Audio -> AudioSettingsScreen(viewModel, ::goBack, onOpenSystemOutput)
                                Screen.Equalizer -> EqualizerScreen(viewModel, ::goBack)
                                Screen.Profile -> ProfileScreen(
                                    session, onLogin, onLogout, sessionViewModel::refresh,
                                    onOpenLibrary = { openLibrary(null) },
                                    onOpenHistory = { open(Screen.ListeningHistory) },
                                    onOpenStatistics = { open(Screen.Statistics) },
                                    onOpenAudio = { open(Screen.Audio) },
                                    onOpenLocalAudio = { open(Screen.LocalAudio) },
                                    onOpenSmart = { open(Screen.Smart) },
                                    onOpenTaste = { open(Screen.Taste) },
                                )
                                Screen.LocalAudio -> LocalAudioScreen(catalogApi, viewModel, onImportLocalAudio, ::goBack)
                                Screen.Library -> LibraryScreen(catalogApi, libraryPath.lastOrNull(), session.profile?.id, { openLibrary(it) }, ::goBack, viewModel)
                                Screen.ListeningHistory -> ListeningHistoryScreen(catalogApi, session.signed_in || catalog.isDemo, viewModel, ::goBack)
                                Screen.Smart -> SmartPlaylistsScreen(catalogApi, viewModel, ::goBack)
                                Screen.Taste -> TasteScreen(catalogApi, library.associate { it.key to it.title }, ::goBack)
                                Screen.Statistics -> ListeningStatsScreen(catalogApi, session.signed_in || catalog.isDemo, ::goBack)
                                Screen.Search -> SearchScreen(catalog, viewModel::playNext, viewModel::playLast, viewModel::play)
                                Screen.Mixes -> MixesScreen(catalog, { openLibrary(LibrarySelection.Release(it)) }) { mix ->
                                    viewModel.playRadio(mix.source, mix.tracks, 0, mix.nextOffset)
                                }
                                Screen.Downloads -> DownloadsScreen(catalog, viewModel::playNext, viewModel::playLast, viewModel::play)
                                Screen.Lyrics -> {
                                    val renderedTrack = state.track
                                    val renderedIndex = state.queue_index
                                    // A picker/line click belongs to its rendered track,
                                    // never the track that happens to be current later.
                                    key(renderedTrack?.key, renderedIndex) {
                                        LyricsScreen(renderedTrack, catalog, state.position, ::goBack,
                                            { seconds -> viewModel.seek(seconds, renderedTrack?.key, renderedIndex) },
                                            catalogApi, onPickLrc)
                                    }
                                }
                            } }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun DesktopNavigation(screen: Screen, navigate: (Screen) -> Unit) {
    Column(
        Modifier.width(210.dp).fillMaxHeight().background(Panel).statusBarsPadding().padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Row(
            Modifier.fillMaxWidth().padding(top = 12.dp, bottom = 26.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(
                Modifier.size(38.dp).clip(RoundedCornerShape(12.dp)).background(Highlight),
                contentAlignment = Alignment.Center,
            ) {
                Glyph(MusicIcon.Note, Modifier.size(22.dp), MaterialTheme.colorScheme.onPrimary)
            }
            Text("Private Music", color = TextStrong, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
        }
        for (destination in MainScreens) {
            val active = screen == destination
            Row(
                Modifier.fillMaxWidth().heightIn(min = 50.dp).clip(RoundedCornerShape(14.dp))
                    .background(if (active) SelectedPanel else Panel)
                    .selectable(active, role = Role.Tab) { navigate(destination) }.padding(horizontal = 14.dp),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                val color = if (active) Highlight else TextMuted
                Glyph(destination.icon, Modifier.size(20.dp), color)
                Text(destination.title, color = color, style = MaterialTheme.typography.labelLarge, maxLines = 1)
            }
        }
    }
}

@Composable
private fun MobileNavigation(screen: Screen, navigate: (Screen) -> Unit) {
    Row(
        Modifier.fillMaxWidth().background(Panel).padding(horizontal = 4.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        for (destination in MainScreens) {
            val active = screen == destination
            val color = if (active) Highlight else TextMuted
            Column(
                Modifier.weight(1f).heightIn(min = 58.dp).clip(RoundedCornerShape(12.dp))
                    .selectable(active, role = Role.Tab) { navigate(destination) }.padding(vertical = 5.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(3.dp, Alignment.CenterVertically),
            ) {
                Box(
                    Modifier.width(39.dp).height(26.dp).clip(RoundedCornerShape(9.dp))
                        .background(if (active) SelectedPanel else Panel),
                    contentAlignment = Alignment.Center,
                ) {
                    Glyph(destination.icon, Modifier.size(18.dp), color)
                }
                Text(destination.title, color = color, fontSize = 10.sp, maxLines = 1, softWrap = false)
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun HomeScreen(
    state: PlayerState,
    signedIn: Boolean,
    tracks: List<Track>,
    libraryShown: Boolean,
    playerError: String?,
    libraryState: CatalogPageState<Track>,
    recommendationsState: CatalogLoadState<List<Track>>,
    downloadsState: CatalogLoadState<List<OfflineTrack>>,
    onLoadMore: () -> Unit,
    onLoadAll: () -> Unit,
    onRefreshLibrary: () -> Unit,
    onRefreshRecommendations: () -> Unit,
    onRefreshDownloads: () -> Unit,
    onPlay: (List<Track>, Int) -> Unit,
    onDownload: (Track) -> Unit,
    onPlayNext: (Track) -> Unit,
    onPlayLast: (Track) -> Unit,
    onOpenPlayer: () -> Unit,
    onOpenQueue: () -> Unit,
    onOpenProfile: () -> Unit,
    onOpenLibrary: () -> Unit,
) {
    val libraryMode = signedIn && (libraryShown || libraryState.initialized && !libraryState.complete)
    var query by remember { mutableStateOf("") }
    var sort by remember { mutableStateOf(CollectionTrackSort.Original) }
    var offlineOnly by remember { mutableStateOf(false) }
    var sortMenu by remember { mutableStateOf(false) }
    val downloadedKeys = remember(downloadsState.value) { downloadsState.value.mapTo(hashSetOf()) { it.track.key } }
    val visible = remember(libraryMode, libraryState.items, tracks, query, sort, offlineOnly, downloadedKeys) {
        if (libraryMode) visibleLibraryTracks(libraryState.items, query, sort, if (offlineOnly) downloadedKeys else null)
        else tracks
    }
    val filtering = libraryMode && (query.isNotBlank() || offlineOnly)
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val roomy = maxWidth >= 620.dp
        val gutter = if (roomy) 34.dp else 20.dp
        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(start = gutter, end = gutter, top = if (roomy) 36.dp else 22.dp, bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(9.dp),
        ) {
            item {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    PageTitle("Главная", Modifier.weight(1f))
                    GlyphButton(MusicIcon.Queue, "Очередь", onOpenQueue)
                }
            }
            state.track?.let { track -> item { PlayingFeature(track, roomy, onOpenPlayer) } }
            if (!signedIn) {
                item {
                    Column(
                        Modifier.fillMaxWidth().clip(RoundedCornerShape(24.dp))
                            .background(Brush.horizontalGradient(listOf(SelectedPanel, Panel))).padding(24.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        Glyph(MusicIcon.Note, Modifier.size(31.dp), Highlight)
                        Text("Твоя музыка в VK", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
                        Text("Войди, чтобы открыть медиатеку, поиск и персональные миксы.", color = TextMuted)
                        Button(onClick = onOpenProfile) { Text("Подключить VK") }
                    }
                }
            }
            if (signedIn) item { TextButton(onOpenLibrary) { Text("Медиатека") } }
            if (playerError != null) item { ErrorNotice(playerError) }
            if (signedIn && libraryState.error != null) item {
                ErrorNotice(libraryState.error)
                TextButton(if (libraryState.initialized && libraryState.nextOffset != null) onLoadMore else onRefreshLibrary) { Text("Повторить загрузку медиатеки") }
            }
            if (signedIn && libraryState.loading) item { Text("Загружаем медиатеку…", color = TextMuted) }
            if (signedIn && !libraryMode && recommendationsState.error != null) item {
                ErrorNotice(recommendationsState.error)
                TextButton(onRefreshRecommendations) { Text("Повторить загрузку рекомендаций") }
            }
            if (signedIn && !libraryMode && recommendationsState.loading) item {
                Text("Загружаем рекомендации…", color = TextMuted)
            }
            if (libraryMode) item {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Моя музыка", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold)
                    OutlinedTextField(query, { query = it }, label = { Text("Поиск в медиатеке") }, singleLine = true,
                        modifier = Modifier.fillMaxWidth())
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Box {
                            OutlinedButton(onClick = { sortMenu = true }) { Text(sort.label) }
                            DropdownMenu(sortMenu, { sortMenu = false }) {
                                CollectionTrackSort.entries.forEach { option -> DropdownMenuItem(text = { Text(option.label) }, onClick = { sort = option; sortMenu = false }) }
                            }
                        }
                        FilterChip(selected = offlineOnly, onClick = {
                            offlineOnly = !offlineOnly
                            if (offlineOnly && (!downloadsState.initialized || downloadsState.error != null)) onRefreshDownloads()
                        }, label = { Text("Офлайн") })
                    }
                    if (offlineOnly && downloadsState.loading) Text("Проверяем локальные копии…", color = TextMuted)
                    if (offlineOnly && downloadsState.error != null) {
                        ErrorNotice(downloadsState.error)
                        TextButton(onRefreshDownloads, enabled = !downloadsState.loading) { Text("Перепроверить загрузки") }
                    }
                    if (libraryState.nextOffset != null) {
                        Text("${libraryState.items.size} из ${libraryState.total.coerceAtLeast(libraryState.items.size)} загружено. Поиск и сортировка пока по загруженной части.", color = TextMuted, style = MaterialTheme.typography.bodySmall)
                        TextButton(onLoadAll, enabled = !libraryState.loading) { Text("Проверить оставшиеся страницы") }
                    }
                    if (filtering) Text("Найдено: ${visible.size}", color = TextMuted, style = MaterialTheme.typography.bodySmall)
                }
            }
            if (visible.isNotEmpty()) {
                if (!libraryMode) {
                item {
                    Text(
                        "Рекомендации",
                        Modifier.padding(top = 14.dp, bottom = 4.dp),
                        style = MaterialTheme.typography.titleLarge,
                        fontWeight = FontWeight.SemiBold,
                    )
                }
                }
                itemsIndexed(visible, key = { _, track -> track.key }) { index, track ->
                    TrackRow(track, state.track?.key == track.key, { onPlay(visible, index) }) {
                        TrackActions(track, onPlayNext, onPlayLast, "Скачать трек", { onDownload(track) })
                    }
                }
            } else if (libraryMode && filtering && libraryState.complete && (!offlineOnly || downloadsState.initialized && downloadsState.error == null && !downloadsState.loading)) {
                item { EmptyState(MusicIcon.Note, "Нет подходящих треков", "Измените запрос или выключите фильтр офлайн.") }
            } else if (signedIn && !libraryMode && libraryState.complete && recommendationsState.initialized && recommendationsState.error == null && !recommendationsState.loading) {
                item { EmptyState(MusicIcon.Note, "Пока нет треков", "Открой поиск или выбери микс, чтобы начать слушать.") }
            }
            if (signedIn && libraryState.initialized && libraryState.nextOffset != null) item {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text("Медиатека: загружено ${libraryState.items.size}, всего ${libraryState.total}", Modifier.weight(1f), color = TextMuted)
                    TextButton(onClick = onLoadMore, enabled = !libraryState.loading) { Text("Ещё") }
                }
            }
        }
    }
}

@Composable
private fun PlayingFeature(track: Track, roomy: Boolean, onOpen: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(22.dp))
            .background(Brush.horizontalGradient(listOf(SelectedPanel, Panel))).clickable(onClick = onOpen)
            .padding(if (roomy) 24.dp else 14.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(15.dp),
    ) {
        val coverSize = if (roomy) 106.dp else 68.dp
        CoverArt(Modifier.size(coverSize), track.artwork_url, track.key)
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text("Сейчас играет", color = Highlight, style = MaterialTheme.typography.labelMedium)
            Text(track.title, style = if (roomy) MaterialTheme.typography.headlineSmall else MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(track.artist, color = TextMuted, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        Glyph(MusicIcon.Expand, Modifier.size(20.dp), Highlight)
    }
}

@Composable
internal fun TrackRow(
    track: Track,
    active: Boolean,
    onClick: () -> Unit,
    endAction: (@Composable () -> Unit)? = null,
) {
    Row(
        Modifier.fillMaxWidth().heightIn(min = 64.dp).clip(RoundedCornerShape(13.dp))
            .background(if (active) SelectedPanel else Panel).clickable(onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        CoverArt(Modifier.size(43.dp), track.artwork_url, track.key, radius = 9)
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(track.title, color = if (active) Highlight else TextStrong,
                style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(track.artist, color = TextMuted,
                style = MaterialTheme.typography.bodySmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        Text(formatTime(track.duration), color = TextMuted, style = MaterialTheme.typography.bodySmall)
        endAction?.invoke()
    }
}

internal fun formatTime(seconds: Int): String {
    val time = seconds.coerceAtLeast(0)
    return "${time / 60}:${(time % 60).toString().padStart(2, '0')}"
}
