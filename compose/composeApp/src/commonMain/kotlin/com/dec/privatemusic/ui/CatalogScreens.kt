package com.dec.privatemusic.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.ui.graphics.Brush
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import coil3.compose.AsyncImage
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.dec.privatemusic.player.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
fun ProfileScreen(
    session: SessionState,
    onLogin: (() -> Unit)?,
    onLogout: () -> Unit,
    onSessionChanged: () -> Unit,
    onOpenLibrary: (() -> Unit)? = null,
    onOpenHistory: (() -> Unit)? = null,
    onOpenStatistics: (() -> Unit)? = null,
    onOpenAudio: (() -> Unit)? = null,
    onOpenLocalAudio: (() -> Unit)? = null,
    onOpenSmart: (() -> Unit)? = null,
    onOpenTaste: (() -> Unit)? = null,
) {
    var manualLogin by remember { mutableStateOf(false) }
    CatalogColumn("Профиль") {
        item {
            Column(
                Modifier.widthIn(max = 620.dp).fillMaxWidth().clip(RoundedCornerShape(12.dp))
                    .background(Brush.verticalGradient(listOf(SelectedPanel, Panel))).padding(24.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp),
            ) {
                Box(
                    Modifier.size(72.dp).clip(CircleShape).background(RaisedPanel),
                    contentAlignment = Alignment.Center,
                ) {
                    val initials = listOf(session.profile?.first_name, session.profile?.last_name)
                        .mapNotNull { it?.trim()?.firstOrNull()?.uppercaseChar()?.toString() }.joinToString("")
                    if (session.signed_in && initials.isNotBlank()) {
                        Text(initials, style = MaterialTheme.typography.headlineMedium, color = Highlight)
                    } else Glyph(MusicIcon.Profile, Modifier.size(28.dp), Highlight)
                    val photo = session.profile?.photo_url
                    if (session.signed_in && photo?.startsWith("https://", ignoreCase = true) == true) {
                        AsyncImage(model = photo, contentDescription = null,
                            modifier = Modifier.matchParentSize(), contentScale = ContentScale.Crop)
                    }
                }
                val name = listOf(session.profile?.first_name, session.profile?.last_name)
                    .filterNotNull().filter { it.isNotBlank() }.joinToString(" ")
                val title = when {
                    !session.signed_in -> "Требуется вход"
                    name.isNotEmpty() -> name
                    else -> "Аккаунт VK подключён"
                }
                Text(title, style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
                if (session.signed_in) {
                    if (name.isNotEmpty()) Text("Аккаунт VK подключён", color = TextMuted)
                    OutlinedButton(onClick = onLogout) { Text("Выйти") }
                } else {
                    Text("Войди в VK, чтобы слушать медиатеку и персональные миксы.", color = TextMuted)
                    Button(onClick = { if (onLogin != null) onLogin() else manualLogin = true }) { Text("Войти через VK") }
                }
            }
        }
        if (session.signed_in && onOpenLibrary != null) item {
            CollectionRow("Медиатека", "Плейлисты, альбомы, исполнители и друзья", null, "library", onOpenLibrary)
        }
        if (session.signed_in && onOpenSmart != null) item {
            CollectionRow("Умные плейлисты", "", null, "smart", onOpenSmart)
        }
        if (session.signed_in && onOpenTaste != null) item {
            CollectionRow("Вкусы Selena", "", null, "taste", onOpenTaste)
        }
        if (onOpenLocalAudio != null) item {
            CollectionRow("Локальные файлы", "Музыка с устройства", null, "local-audio", onOpenLocalAudio)
        }
        if (onOpenHistory != null) item {
            CollectionRow("История прослушиваний", "", null, "listening-history", onOpenHistory)
        }
        if (onOpenStatistics != null) item {
            CollectionRow("Статистика", "", null, "listening-stats", onOpenStatistics)
        }
        if (onOpenAudio != null) item {
            CollectionRow("Настройки звука", "", null, "audio", onOpenAudio)
        }
    }
    if (manualLogin) SessionLoginDialog(onDismiss = { manualLogin = false }, onSessionChanged = onSessionChanged)
}

@Composable
internal fun SessionLoginDialog(onDismiss: () -> Unit, onSessionChanged: () -> Unit) {
    var token by remember { mutableStateOf("") }
    var cookie by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    AlertDialog(
        onDismissRequest = { if (!busy) onDismiss() },
        title = { Text("Импорт собственной сессии VK") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("Дополнительный способ для уже авторизованной собственной сессии. Для обычного входа используйте VK ID.", color = TextMuted)
                OutlinedTextField(
                    token, { token = it }, label = { Text("Токен доступа") },
                    singleLine = true, enabled = !busy, visualTransformation = PasswordVisualTransformation(),
                )
                OutlinedTextField(
                    cookie, { cookie = it }, label = { Text("Cookie сессии") },
                    singleLine = true, enabled = !busy, visualTransformation = PasswordVisualTransformation(),
                )
                Text("Профиль определяется по ответу VK, а не по введённому ID.", color = TextMuted, style = MaterialTheme.typography.bodySmall)
                if (error) ErrorNotice("Подключить сессию не удалось.")
            }
        },
        confirmButton = {
            Button(
                enabled = !busy && token.trim().length >= 16 && cookie.isNotBlank(),
                onClick = {
                    val session = Session(
                        access_token = token.trim(),
                        user_id = null,
                        api_user_agent = "KateMobileAndroid/56 lite-460 (Android 4.4.2; SDK 19; x86; unknown Android SDK built for x86; ru)",
                        refresh_cookie = cookie.trim(),
                        web_user_agent = "Mozilla/5.0",
                    )
                    busy = true
                    error = false
                    scope.launch {
                        val result = withContext(Dispatchers.Default) { runCatching { platformSignIn(session) } }
                        busy = false
                        if (result.isSuccess) {
                            onSessionChanged()
                            onDismiss()
                        } else error = true
                    }
                },
            ) { Text(if (busy) "Подключение…" else "Войти") }
        },
        dismissButton = { TextButton(onClick = onDismiss, enabled = !busy) { Text("Отмена") } },
    )
}

@Composable
fun SearchScreen(
    catalog: CatalogViewModel,
    onPlayNext: ((Track) -> Unit)? = null,
    onPlayLast: ((Track) -> Unit)? = null,
    onPlay: (List<Track>, Int) -> Unit,
) {
    val page by catalog.searchState.collectAsState()
    var query by remember(catalog) { mutableStateOf(page.query) }
    val tracks = page.items
    val focus = LocalFocusManager.current
    fun submit() {
        focus.clearFocus()
        catalog.search(query)
    }

    LaunchedEffect(catalog) {
        if (!page.initialized && !page.loading && page.error == null) catalog.search("")
    }
    CatalogColumn("Поиск", page.error) {
        item {
            OutlinedTextField(
                value = query,
                onValueChange = { query = it },
                modifier = Modifier.fillMaxWidth(),
                singleLine = true,
                label = { Text("Трек или исполнитель") },
                shape = RoundedCornerShape(9.dp),
                leadingIcon = { Glyph(MusicIcon.Search, Modifier.size(22.dp), TextMuted) },
                trailingIcon = { TextButton(onClick = ::submit) { Text("Найти") } },
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                keyboardActions = KeyboardActions(onSearch = { submit() }),
            )
        }
        if (page.loading) item { LinearProgressIndicator(Modifier.fillMaxWidth()) }
        if (tracks.isNotEmpty()) item {
            Text(if (page.query.isBlank()) "Рекомендации" else "Результаты: ${page.query}",
                Modifier.padding(top = 10.dp), style = MaterialTheme.typography.titleLarge)
        } else if (page.complete && !page.loading) {
            item {
                if (page.query.isBlank()) EmptyState(MusicIcon.Note, "Пока нет рекомендаций", "Начни поиск по названию или исполнителю.")
                else EmptyState(MusicIcon.Search, "Совпадений нет", "Попробуй другой запрос.")
            }
        }
        itemsIndexed(tracks, key = { _, track -> track.key }) { index, track ->
            TrackRow(track, active = false, onClick = { onPlay(tracks, index) }) {
                TrackActions(track, onPlayNext, onPlayLast, "Скачать трек", { catalog.download(track) })
            }
        }
        if (!page.loading && page.nextOffset != null && (page.initialized || page.error != null)) item {
            TextButton(catalog::loadMoreSearch) { Text(if (page.error != null) "Повторить" else "Загрузить ещё") }
        }
    }
}

@Composable
fun MixesScreen(catalog: CatalogViewModel, onOpenAlbum: ((Album) -> Unit)? = null, onPlayMix: (MixLaunch) -> Unit) {
    val mixState by catalog.mixesState.collectAsState()
    val releaseState by catalog.releasesState.collectAsState()
    val launchState by catalog.mixLaunchState.collectAsState()
    val mixes = mixState.value
    val releases = releaseState.value
    val loading = launchState.loading
    LaunchedEffect(catalog) {
        if (!mixState.initialized && !mixState.loading && mixState.error == null) catalog.refreshMixes()
        if (!releaseState.initialized && !releaseState.loading && releaseState.error == null) catalog.refreshReleases()
    }
    DisposableEffect(catalog) { onDispose { catalog.cancelMixLaunch() } }

    LazyVerticalGrid(
        columns = GridCells.Adaptive(156.dp),
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(20.dp, 24.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item(span = { GridItemSpan(maxLineSpan) }) { PageTitle("Миксы", Modifier.padding(bottom = 6.dp)) }
        launchState.error?.let { message -> item(span = { GridItemSpan(maxLineSpan) }) { ErrorNotice(message) } }
        if (mixState.loading || loading) item(span = { GridItemSpan(maxLineSpan) }) { LinearProgressIndicator(Modifier.fillMaxWidth()) }
        mixState.error?.let { message ->
            item(span = { GridItemSpan(maxLineSpan) }) {
                Column { ErrorNotice(message); TextButton(catalog::refreshMixes) { Text("Повторить загрузку миксов") } }
            }
        }
        if (mixState.initialized && !mixState.loading && mixState.error == null && mixes.isEmpty()) {
            item(span = { GridItemSpan(maxLineSpan) }) { Text("Доступных миксов пока нет", color = TextMuted) }
        }
        items(mixes) { mix ->
            CatalogTile(
                mix.title, mix.subtitle, mix.artwork_url, mix.id,
                onClick = if (loading) null else { { catalog.playMix(mix, onPlayMix) } },
            )
        }
        if (releaseState.loading) item(span = { GridItemSpan(maxLineSpan) }) { LinearProgressIndicator(Modifier.fillMaxWidth()) }
        releaseState.error?.let { message ->
            item(span = { GridItemSpan(maxLineSpan) }) {
                Column { ErrorNotice(message); TextButton(catalog::refreshReleases) { Text("Повторить загрузку релизов") } }
            }
        }
        if (releaseState.initialized && !releaseState.loading && releaseState.error == null && releases.isEmpty()) {
            item(span = { GridItemSpan(maxLineSpan) }) { Text("Новых релизов пока нет", color = TextMuted) }
        }
        if (releases.isNotEmpty()) {
            item(span = { GridItemSpan(maxLineSpan) }) {
                Text("Новые релизы", Modifier.padding(top = 14.dp), style = MaterialTheme.typography.titleLarge)
            }
        }
        items(releases) { album ->
            CatalogTile(album.title, album.artists.joinToString { it.name }, album.artwork_url, "${album.owner_id}_${album.album_id}",
                opensDetails = true, onClick = onOpenAlbum?.let { open -> { open(album) } })
        }
    }
}

@Composable
private fun CatalogTile(title: String, detail: String, artwork: String?, key: String, opensDetails: Boolean = false, onClick: (() -> Unit)? = null) {
    val shape = RoundedCornerShape(8.dp)
    Column(
        Modifier.fillMaxWidth().clip(shape).background(Panel)
            .then(if (onClick == null) Modifier else Modifier.clickable(onClickLabel = if (opensDetails) "Открыть альбом" else "Воспроизвести", onClick = onClick))
            .padding(10.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Box(Modifier.fillMaxWidth().aspectRatio(1f)) {
            CoverArt(Modifier.matchParentSize(), artwork, key, radius = 6)
            if (onClick != null) {
                Box(
                    Modifier.align(Alignment.BottomEnd).padding(8.dp).size(40.dp)
                        .clip(CircleShape).background(Highlight),
                    contentAlignment = Alignment.Center,
                ) {
                    Glyph(if (opensDetails) MusicIcon.Expand else MusicIcon.Play, Modifier.size(20.dp), MaterialTheme.colorScheme.onPrimary)
                }
            }
        }
        Text(title, style = MaterialTheme.typography.titleSmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
        if (detail.isNotBlank()) {
            Text(detail, color = TextMuted, style = MaterialTheme.typography.bodySmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
        }
    }
}

@Composable
fun DownloadsScreen(
    catalog: CatalogViewModel,
    onPlayNext: ((Track) -> Unit)? = null,
    onPlayLast: ((Track) -> Unit)? = null,
    onPlay: (List<Track>, Int) -> Unit,
) {
    val downloadsState by catalog.downloadsState.collectAsState()
    val downloads = downloadsState.value
    val error = downloadsState.error
    val tracks = remember(downloads) { downloads.map { it.track } }
    var pendingDelete by remember { mutableStateOf<Track?>(null) }
    LaunchedEffect(catalog) { catalog.refreshDownloads() }
    CatalogColumn("Загрузки", error) {
        if (downloadsState.loading) item { LinearProgressIndicator(Modifier.fillMaxWidth()) }
        if (error != null && !downloadsState.loading) item { TextButton(catalog::refreshDownloads) { Text("Обновить список") } }
        if (downloadsState.initialized && !downloadsState.loading && error == null && tracks.isEmpty()) {
            item { EmptyState(MusicIcon.Download, "Загрузок пока нет", "Сохрани трек, чтобы слушать его без интернета.") }
        }
        itemsIndexed(tracks) { index, track ->
            TrackRow(
                track, active = false, onClick = { onPlay(tracks, index) },
                endAction = {
                    TrackActions(track, onPlayNext, onPlayLast, "Удалить загрузку", { pendingDelete = track })
                },
            )
        }
    }
    pendingDelete?.let { track ->
        AlertDialog(
            onDismissRequest = { pendingDelete = null },
            title = { Text("Удалить загрузку?") },
            text = { Text(track.title) },
            confirmButton = {
                TextButton(onClick = {
                    catalog.removeDownload(track)
                    pendingDelete = null
                }) { Text("Удалить") }
            },
            dismissButton = { TextButton(onClick = { pendingDelete = null }) { Text("Отмена") } },
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun LyricsScreen(
    track: Track?,
    catalog: CatalogViewModel,
    position: Double = 0.0,
    onBack: (() -> Unit)? = null,
    onSeek: ((Double) -> Unit)? = null,
    api: CatalogApi? = null,
    pickLrc: LrcPicker? = null,
) {
    val result by catalog.lyrics.collectAsState()
    val currentResult = result?.takeIf { it.trackKey == track?.key }
    val lyrics = currentResult?.lyrics
    var actionError by remember(track?.key) { mutableStateOf<String?>(null) }
    var versions by remember(track?.key) { mutableStateOf<List<Lyrics>?>(null) }
    var busy by remember(track?.key) { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val clipboard = LocalClipboardManager.current
    val shift = currentResult?.offset ?: 0.0
    LaunchedEffect(catalog, track?.key) { if (track != null) catalog.lyrics(track) }
    fun modify(action: () -> Unit) {
        val target = track ?: return
        busy = true
        scope.launch {
            try {
                actionError = catalogAction(action) { catalog.lyrics(target) }
            } finally {
                busy = false
            }
        }
    }
    versions?.let { candidates ->
        AlertDialog(onDismissRequest = { versions = null }, title = { Text("Версия текста") }, text = {
            Column(Modifier.heightIn(max = 320.dp).verticalScroll(rememberScrollState())) {
                candidates.forEach { version ->
                    TextButton({
                        versions = null
                        if (track != null && api != null) modify { api.saveLyricsVersion(track, version) }
                    }) { Text("${version.source} · ${if (version.lines.isEmpty()) "без тайминга" else "${version.lines.size} строк"}") }
                }
            }
        }, confirmButton = { TextButton({ versions = null }) { Text("Закрыть") } })
    }
    val lines = lyrics?.lines.orEmpty()
    val currentLine = lines.indexOfLast { it.time + shift <= position }
    CatalogColumn("Текст песни", actionError ?: currentResult?.error, onBack) {
        if (track == null) {
            item { EmptyState(MusicIcon.Note, "Трек не выбран", "Открой плеер и выбери трек.") }
        } else {
            item {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                    CoverArt(Modifier.size(54.dp), track.artwork_url, track.key, radius = 11)
                    Column {
                        Text(track.title, style = MaterialTheme.typography.titleLarge)
                        Text(track.artist, color = TextMuted, style = MaterialTheme.typography.bodyMedium)
                    }
                }
            }
            if (api != null) item {
                FlowRow(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    if (pickLrc != null) TextButton(enabled = !busy, onClick = {
                        pickLrc { picked ->
                            picked.onSuccess { raw -> if (raw != null) modify { api.importLyrics(track, raw) } }
                                .onFailure { actionError = it.message ?: "Не удалось открыть LRC." }
                        }
                    }) { Text("Импортировать LRC") }
                    TextButton(enabled = !busy, onClick = {
                        busy = true
                        scope.launch {
                            try {
                                actionError = catalogAction({ api.lyricsVersions(track) }) { loaded ->
                                    val unique = (listOfNotNull(lyrics) + loaded).distinctBy { it.text }
                                    if (unique.isEmpty()) throw PlayerException("Другие версии текста не найдены.")
                                    versions = unique
                                }
                            } finally {
                                busy = false
                            }
                        }
                    }) { Text("Версии текста") }
                    TextButton(enabled = !busy, onClick = { modify { api.resetPersonalLyrics(track) } }) { Text("Сбросить правки") }
                    if (lyrics != null) TextButton({ clipboard.setText(AnnotatedString(lyrics.text)) }) { Text("Копировать") }
                }
            }
            if (api != null && lines.isNotEmpty()) item {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    TextButton({ modify { api.setLyricsOffset(track, (shift - 0.5).coerceAtLeast(-30.0)) } },
                        enabled = !busy && shift > -30.0) { Text("−0,5 с") }
                    Text("Сдвиг ${shift.toString().replace('.', ',')} с", color = TextMuted)
                    TextButton({ modify { api.setLyricsOffset(track, (shift + 0.5).coerceAtMost(30.0)) } },
                        enabled = !busy && shift < 30.0) { Text("+0,5 с") }
                }
            }
            if (currentResult == null) {
                item { LinearProgressIndicator(Modifier.fillMaxWidth()) }
            } else if (lyrics == null && currentResult.error == null) {
                item { Text("Текст пока недоступен", color = TextMuted) }
            }
            itemsIndexed(lines) { index, line ->
                Text(
                    line.text,
                    Modifier.fillMaxWidth().clip(RoundedCornerShape(8.dp))
                        .background(if (index == currentLine) SelectedPanel else AppBackground)
                        .then(if (onSeek == null) Modifier else Modifier.clickable(onClickLabel = "Перейти к строке") { onSeek((line.time + shift).coerceAtLeast(0.0)) })
                        .padding(horizontal = 14.dp, vertical = 13.dp),
                    color = if (index == currentLine) TextStrong else TextMuted,
                    style = if (index == currentLine) MaterialTheme.typography.headlineSmall else MaterialTheme.typography.titleLarge,
                )
            }
            if (lyrics != null && lines.isEmpty()) {
                item { Text(lyrics.text, color = TextStrong, style = MaterialTheme.typography.bodyLarge) }
            }
        }
    }
}

@Composable
internal fun CatalogColumn(
    title: String,
    error: String? = null,
    onBack: (() -> Unit)? = null,
    content: LazyListScope.() -> Unit,
) {
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val gutter = if (maxWidth >= 620.dp) 34.dp else 20.dp
        LazyColumn(
            Modifier.fillMaxSize(),
            contentPadding = PaddingValues(gutter, 24.dp),
            verticalArrangement = Arrangement.spacedBy(5.dp),
        ) {
            item {
                Row(Modifier.fillMaxWidth().padding(bottom = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                    if (onBack != null) GlyphButton(MusicIcon.Back, "Назад", onBack)
                    PageTitle(title)
                }
            }
            if (error != null) item { ErrorNotice(error) }
            content()
        }
    }
}
