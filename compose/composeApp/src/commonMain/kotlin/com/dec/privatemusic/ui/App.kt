package com.dec.privatemusic.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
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
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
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

private val MainScreens = listOf(Screen.Home, Screen.Search, Screen.Library, Screen.Downloads, Screen.Profile)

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
        if (destination == Screen.Library) libraryPath = emptyList()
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
        BoxWithConstraints(Modifier.fillMaxSize().background(ShellBackground)) {
            val wide = maxWidth >= 820.dp
            val showNowPlaying = maxWidth >= 1240.dp && state.track != null &&
                screen in listOf(Screen.Home, Screen.Search, Screen.Library, Screen.Mixes)
            Scaffold(
                modifier = Modifier.fillMaxSize(),
                containerColor = ShellBackground,
                contentColor = TextStrong,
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
                                onSeek = { target -> viewModel.seek(target, state.track?.key, state.queue_index) },
                                onShuffle = viewModel::toggleShuffle,
                                onRepeat = viewModel::cycleRepeat,
                            )
                        }
                        if (!wide && screen != Screen.Player) MobileNavigation(screen, ::navigate)
                    }
                },
            ) { padding ->
                Row(
                    Modifier.fillMaxSize().padding(padding)
                        .padding(if (wide) 8.dp else 0.dp),
                    horizontalArrangement = Arrangement.spacedBy(if (wide) 8.dp else 0.dp),
                ) {
                    if (wide && screen != Screen.Player) DesktopNavigation(screen, ::navigate)
                    Box(
                        Modifier.weight(1f).fillMaxHeight()
                            .clip(RoundedCornerShape(if (wide) 10.dp else 0.dp)).background(AppBackground),
                        contentAlignment = Alignment.TopCenter,
                    ) {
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
                                    onOpenQueue = ::openQueue,
                                    onOpenProfile = onLogin ?: { navigate(Screen.Profile) },
                                    onOpenLibrary = { openLibrary(null) },
                                    onOpenSearch = { navigate(Screen.Search) },
                                    onOpenMixes = { open(Screen.Mixes) },
                                    onOpenDownloads = { navigate(Screen.Downloads) },
                                    onOpenLocalAudio = { navigate(Screen.LocalAudio) },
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
                    if (showNowPlaying) NowPlayingRail(state, queue, ::openPlayer, ::openQueue, { open(Screen.Lyrics) })
                }
            }
        }
    }
}

@Composable
private fun DesktopNavigation(screen: Screen, navigate: (Screen) -> Unit) {
    Column(
        Modifier.width(214.dp).fillMaxHeight().clip(RoundedCornerShape(10.dp)).background(Panel)
            .statusBarsPadding().verticalScroll(rememberScrollState()).padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(3.dp),
    ) {
        Row(
            Modifier.fillMaxWidth().padding(top = 8.dp, bottom = 22.dp),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(Modifier.size(36.dp).clip(CircleShape).background(Highlight), contentAlignment = Alignment.Center) {
                Glyph(MusicIcon.Note, Modifier.size(21.dp), MaterialTheme.colorScheme.onPrimary)
            }
            Text("Private Music", color = TextStrong, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
        }
        for (destination in listOf(Screen.Home, Screen.Search, Screen.Mixes)) DesktopNavItem(destination, screen, navigate)
        Text("ТВОЯ МЕДИАТЕКА", Modifier.padding(start = 11.dp, top = 26.dp, bottom = 7.dp),
            style = MaterialTheme.typography.labelSmall, color = TextMuted, fontWeight = FontWeight.Bold)
        for (destination in listOf(Screen.Library, Screen.Downloads, Screen.LocalAudio, Screen.ListeningHistory, Screen.Smart)) {
            DesktopNavItem(destination, screen, navigate)
        }
        Spacer(Modifier.height(18.dp))
        for (destination in listOf(Screen.Profile, Screen.Audio)) DesktopNavItem(destination, screen, navigate)
    }
}

@Composable
private fun DesktopNavItem(destination: Screen, screen: Screen, navigate: (Screen) -> Unit) {
    val active = screen == destination
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    val focused by interaction.collectIsFocusedAsState()
    val color = if (active || focused || hovered) TextStrong else TextMuted
    Row(
        Modifier.fillMaxWidth().heightIn(min = 45.dp).clip(RoundedCornerShape(7.dp))
            .background(if (active || focused || hovered) RaisedPanel else Color.Transparent)
            .selectable(selected = active, interactionSource = interaction, indication = LocalIndication.current,
                role = Role.Tab, onClick = { navigate(destination) }).padding(horizontal = 10.dp),
        horizontalArrangement = Arrangement.spacedBy(11.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Glyph(destination.icon, Modifier.size(21.dp), if (active) Highlight else color)
        Text(destination.title, color = color, style = MaterialTheme.typography.labelLarge,
            maxLines = 2, overflow = TextOverflow.Ellipsis)
    }
}

@Composable
private fun NowPlayingRail(
    state: PlayerState,
    queue: QueueEvent,
    onOpenPlayer: () -> Unit,
    onOpenQueue: () -> Unit,
    onOpenLyrics: () -> Unit,
) {
    val track = state.track ?: return
    val order = remember(queue) { if (queue.hasUsableOrder()) queue.playbackIndices else emptyList() }
    val next = order.getOrNull(queue.currentPosition + 1)?.let(queue.tracks::getOrNull)
        ?.takeIf { queue.current != null && queue.tracks.getOrNull(queue.current ?: -1)?.key == track.key && state.repeat != "one" }
    Column(
        Modifier.width(266.dp).fillMaxHeight().clip(RoundedCornerShape(10.dp)).background(Panel)
            .verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("Сейчас играет", Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
            GlyphButton(MusicIcon.Expand, "Открыть плеер", onOpenPlayer)
        }
        CoverArt(Modifier.fillMaxWidth().aspectRatio(1f).clickable(onClickLabel = "Открыть плеер", onClick = onOpenPlayer),
            track.artwork_url, track.key, radius = 8)
        Text(track.title, style = MaterialTheme.typography.headlineSmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
        Text(track.artist, color = TextMuted, style = MaterialTheme.typography.bodyMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
        track.album_title?.takeIf { it.isNotBlank() }?.let {
            Text(it, color = TextMuted, style = MaterialTheme.typography.bodySmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
        }
        FilledTonalButton(onClick = onOpenLyrics, modifier = Modifier.fillMaxWidth()) {
            Glyph(MusicIcon.Lyrics, Modifier.size(17.dp), Highlight)
            Spacer(Modifier.width(8.dp))
            Text("Текст песни")
        }
        next?.let {
            Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(8.dp)).background(RaisedPanel).padding(10.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Далее в очереди", style = MaterialTheme.typography.titleSmall)
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    CoverArt(Modifier.size(48.dp), it.artwork_url, it.key, radius = 5)
                    Column(Modifier.weight(1f)) {
                        Text(it.title, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.titleSmall)
                        Text(it.artist, maxLines = 1, overflow = TextOverflow.Ellipsis, color = TextMuted, style = MaterialTheme.typography.bodySmall)
                    }
                }
            }
        }
        TextButton(onClick = onOpenQueue, modifier = Modifier.fillMaxWidth()) { Text("Открыть очередь") }
    }
}

@Composable
private fun MobileNavigation(screen: Screen, navigate: (Screen) -> Unit) {
    Row(
        Modifier.fillMaxWidth().background(ShellBackground).padding(horizontal = 3.dp, vertical = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        for (destination in MainScreens) {
            val active = screen == destination || (destination == Screen.Home && screen == Screen.Mixes)
            val color = if (active) TextStrong else TextMuted
            Column(
                Modifier.weight(1f).heightIn(min = 58.dp).clip(RoundedCornerShape(12.dp))
                    .selectable(active, role = Role.Tab) { navigate(destination) }.padding(vertical = 5.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(3.dp, Alignment.CenterVertically),
            ) {
                Box(
                    Modifier.width(40.dp).height(27.dp).clip(RoundedCornerShape(10.dp))
                        .background(if (active) SelectedPanel else Color.Transparent),
                    contentAlignment = Alignment.Center,
                ) {
                    Glyph(destination.icon, Modifier.size(22.dp), if (active) Highlight else color)
                }
                Text(destination.title, color = color, fontSize = 11.sp, fontWeight = if (active) FontWeight.SemiBold else FontWeight.Normal, maxLines = 1, softWrap = false)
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
    onOpenQueue: () -> Unit,
    onOpenProfile: () -> Unit,
    onOpenLibrary: () -> Unit,
    onOpenSearch: () -> Unit,
    onOpenMixes: () -> Unit,
    onOpenDownloads: () -> Unit,
    onOpenLocalAudio: () -> Unit,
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
        val showAlbum = roomy && visible.any { !it.album_title.isNullOrBlank() }
        val gutter = if (roomy) 28.dp else if (maxWidth < 360.dp) 16.dp else 20.dp
        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(start = gutter, end = gutter, top = if (roomy) 36.dp else 22.dp, bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            item {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    PageTitle("Главная", Modifier.weight(1f))
                    GlyphButton(MusicIcon.Queue, "Очередь", onOpenQueue)
                }
            }
            if (signedIn) item {
                HomeQuickLinks(roomy, onOpenLibrary, onOpenSearch, onOpenMixes, onOpenDownloads)
            }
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
                item {
                    Column(Modifier.fillMaxWidth().padding(top = 18.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text("Без аккаунта", style = MaterialTheme.typography.titleLarge)
                        Text("Открывай локальные файлы и доступные загрузки, даже без интернета.",
                            color = TextMuted, style = MaterialTheme.typography.bodyMedium)
                        QuickLinkGrid(listOf(
                            QuickDestination("Мои файлы", MusicIcon.Note, Color(0xFF355D46), onOpenLocalAudio),
                            QuickDestination("Загрузки", MusicIcon.Download, Color(0xFF6A4D37), onOpenDownloads),
                        ), columns = 2)
                    }
                }
            }
            if (playerError != null) item { ErrorNotice(playerError) }
            if (signedIn && libraryState.error != null) item {
                ErrorNotice(libraryState.error)
                TextButton(if (libraryState.initialized && libraryState.nextOffset != null) onLoadMore else onRefreshLibrary) { Text("Повторить загрузку медиатеки") }
            }
            if (signedIn && libraryState.loading) item {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text("Загружаем медиатеку…", color = TextMuted, style = MaterialTheme.typography.bodySmall)
                    LinearProgressIndicator(Modifier.fillMaxWidth())
                }
            }
            if (signedIn && !libraryMode && recommendationsState.error != null) item {
                ErrorNotice(recommendationsState.error)
                TextButton(onRefreshRecommendations) { Text("Повторить загрузку рекомендаций") }
            }
            if (signedIn && !libraryMode && recommendationsState.loading) item {
                Text("Загружаем рекомендации…", color = TextMuted)
            }
            if (libraryMode) item {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Text("Моя музыка", Modifier.weight(1f), style = MaterialTheme.typography.titleLarge)
                        TextButton(onOpenLibrary) { Text("Коллекции") }
                    }
                    OutlinedTextField(query, { query = it }, label = { Text("Поиск в медиатеке") }, singleLine = true,
                        leadingIcon = { Glyph(MusicIcon.Search, Modifier.size(20.dp), TextMuted) },
                        shape = RoundedCornerShape(9.dp), modifier = Modifier.fillMaxWidth())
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
                    if (filtering && (!offlineOnly || downloadsState.initialized && !downloadsState.loading && downloadsState.error == null))
                        Text("Найдено: ${visible.size}", color = TextMuted, style = MaterialTheme.typography.bodySmall)
                }
            }
            if (visible.isNotEmpty()) {
                if (!libraryMode) item {
                    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Text("Рекомендации", Modifier.padding(top = 14.dp), style = MaterialTheme.typography.titleLarge)
                        RecommendedRail(visible, state.track?.key, roomy, onPlay)
                        Text("Все треки", style = MaterialTheme.typography.titleMedium, color = TextMuted)
                    }
                } else if (roomy) item { TrackListHeading(showAlbum) }
                itemsIndexed(visible, key = { _, track -> track.key }) { index, track ->
                    TrackRow(track, state.track?.key == track.key, { onPlay(visible, index) }, showAlbum = showAlbum) {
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

private data class QuickDestination(val title: String, val icon: MusicIcon, val color: Color, val action: () -> Unit)

@Composable
private fun HomeQuickLinks(roomy: Boolean, library: () -> Unit, search: () -> Unit, mixes: () -> Unit, downloads: () -> Unit) {
    val links = listOf(
        QuickDestination("Медиатека", MusicIcon.Note, Color(0xFF355D46), library),
        QuickDestination("Миксы", MusicIcon.Mix, Color(0xFF51456B), mixes),
        QuickDestination("Поиск", MusicIcon.Search, Color(0xFF39586A), search),
        QuickDestination("Загрузки", MusicIcon.Download, Color(0xFF6A4D37), downloads),
    )
    QuickLinkGrid(links, columns = if (roomy) 4 else 2)
}

@Composable
private fun QuickLinkGrid(links: List<QuickDestination>, columns: Int) {
    Column(Modifier.fillMaxWidth().padding(bottom = 12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        links.chunked(columns).forEach { row ->
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                row.forEach { link ->
                    Row(
                        Modifier.weight(1f).heightIn(min = 48.dp).clip(RoundedCornerShape(7.dp))
                            .background(RaisedPanel).clickable(role = Role.Button, onClickLabel = link.title, onClick = link.action),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Box(Modifier.width(40.dp).height(48.dp).background(link.color), contentAlignment = Alignment.Center) {
                            Glyph(link.icon, Modifier.size(20.dp), Color.White)
                        }
                        Text(link.title, Modifier.weight(1f).padding(horizontal = 6.dp),
                            style = MaterialTheme.typography.labelLarge, fontSize = 13.sp, fontWeight = FontWeight.SemiBold,
                            maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                }
            }
        }
    }
}

@Composable
internal fun RecommendedRail(tracks: List<Track>, activeKey: String?, roomy: Boolean, onPlay: (List<Track>, Int) -> Unit) {
    LazyRow(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        itemsIndexed(tracks.take(8), key = { _, track -> track.key }) { index, track ->
            Column(
                Modifier.width(if (roomy) 166.dp else 140.dp).clip(RoundedCornerShape(8.dp))
                    .background(Panel).clickable(role = Role.Button, onClickLabel = "Воспроизвести ${track.title}") { onPlay(tracks, index) }
                    .padding(9.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Box(Modifier.fillMaxWidth().aspectRatio(1f)) {
                    CoverArt(Modifier.matchParentSize(), track.artwork_url, track.key, radius = 6)
                    Box(Modifier.align(Alignment.BottomEnd).padding(7.dp).size(36.dp).clip(CircleShape).background(Highlight),
                        contentAlignment = Alignment.Center) {
                        Glyph(MusicIcon.Play, Modifier.size(18.dp), MaterialTheme.colorScheme.onPrimary)
                    }
                }
                Text(track.title, style = MaterialTheme.typography.titleSmall, color = if (activeKey == track.key) Highlight else TextStrong,
                    maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(track.artist, color = TextMuted, style = MaterialTheme.typography.bodySmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
    }
}

@Composable
private fun TrackListHeading(showAlbum: Boolean) {
    Row(Modifier.fillMaxWidth().padding(horizontal = 9.dp, vertical = 5.dp), verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        Spacer(Modifier.width(44.dp))
        Text("Название", Modifier.weight(1f), color = TextMuted, style = MaterialTheme.typography.labelMedium)
        if (showAlbum) Text("Альбом", Modifier.weight(0.65f), color = TextMuted, style = MaterialTheme.typography.labelMedium)
        Text("Время", Modifier.width(44.dp), color = TextMuted, style = MaterialTheme.typography.labelMedium,
            textAlign = androidx.compose.ui.text.style.TextAlign.End)
        Spacer(Modifier.width(48.dp))
    }
    Box(Modifier.fillMaxWidth().height(1.dp).background(Border.copy(alpha = 0.6f)))
}

@Composable
internal fun TrackRow(
    track: Track,
    active: Boolean,
    onClick: () -> Unit,
    showAlbum: Boolean = false,
    endAction: (@Composable () -> Unit)? = null,
) {
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    val focused by interaction.collectIsFocusedAsState()
    val background = when {
        active -> SelectedPanel
        hovered || focused -> RaisedPanel
        else -> Color.Transparent
    }
    Row(
        Modifier.fillMaxWidth().heightIn(min = 58.dp).clip(RoundedCornerShape(7.dp))
            .background(background).clickable(interactionSource = interaction, indication = LocalIndication.current,
                role = Role.Button, onClickLabel = "Воспроизвести ${track.title}", onClick = onClick)
            .padding(horizontal = 9.dp, vertical = 5.dp),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.size(44.dp)) {
            CoverArt(Modifier.matchParentSize(), track.artwork_url, track.key, radius = 5)
            if (hovered || focused) {
                Box(Modifier.matchParentSize().clip(RoundedCornerShape(5.dp)).background(Color.Black.copy(alpha = 0.48f)),
                    contentAlignment = Alignment.Center) {
                    Glyph(MusicIcon.Play, Modifier.size(21.dp), TextStrong)
                }
            }
        }
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(track.title, color = if (active) Highlight else TextStrong,
                style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(track.artist, color = TextMuted,
                style = MaterialTheme.typography.bodySmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        if (showAlbum) Text(track.album_title?.takeIf { it.isNotBlank() } ?: "—", Modifier.weight(0.65f),
            color = TextMuted, style = MaterialTheme.typography.bodySmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
        Text(formatTime(track.duration), modifier = if (showAlbum) Modifier.width(44.dp) else Modifier,
            color = TextMuted, style = MaterialTheme.typography.bodySmall, maxLines = 1,
            textAlign = if (showAlbum) androidx.compose.ui.text.style.TextAlign.End else androidx.compose.ui.text.style.TextAlign.Start)
        endAction?.invoke()
    }
}

internal fun formatTime(seconds: Int): String {
    val time = seconds.coerceAtLeast(0)
    return "${time / 60}:${(time % 60).toString().padStart(2, '0')}"
}
