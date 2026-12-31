@file:OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)

package com.dec.privatemusic.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.dec.privatemusic.player.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal sealed interface LibrarySelection {
    data class Play(val playlist: Playlist, val editable: Boolean = true) : LibrarySelection
    data class Release(val album: Album) : LibrarySelection
    data class Performer(val artist: Artist) : LibrarySelection
    data class Friend(val profile: Profile) : LibrarySelection
}

private enum class LibraryTab(val label: String) {
    Playlists("Плейлисты"), Albums("Альбомы"), Artists("Исполнители"), Friends("Друзья"),
}

internal class CatalogList<T>(private val identity: (T) -> Any? = { it }) {
    private var snapshot by mutableStateOf(CatalogPageState<T>())
    val items get() = snapshot.items
    val next get() = snapshot.nextOffset
    val initialized get() = snapshot.initialized
    val loading get() = snapshot.loading
    val error get() = snapshot.error

    suspend fun load(fetch: (Int) -> CatalogPage<T>) {
        val current = snapshot
        val offset = current.nextOffset ?: return
        if (current.loading) return
        snapshot = current.copy(loading = true, error = null)
        try {
            val page = withContext(Dispatchers.Default) { fetch(offset) }
            snapshot = current.append(page, offset, identity)
        } catch (failure: CancellationException) {
            snapshot = current
            throw failure
        } catch (failure: Exception) {
            snapshot = current.failed(failure)
        }
    }
}

@Composable
private fun <T> rememberCatalogList(key: Any?, identity: (T) -> Any?, load: (Int) -> CatalogPage<T>): CatalogList<T> {
    val state = remember(key) { CatalogList(identity) }
    LaunchedEffect(state) { state.load(load) }
    return state
}

private fun <T> LazyListScope.loadFooter(page: CatalogList<T>, load: () -> Unit) {
    if (page.loading) item { LinearProgressIndicator(Modifier.fillMaxWidth()) }
    page.error?.let { error -> item { ErrorNotice(error) } }
    if (!page.loading && page.next != null) item { TextButton(load) { Text(if (page.error == null) "Загрузить ещё" else "Повторить") } }
}

@Composable
internal fun LibraryScreen(
    api: CatalogApi,
    selection: LibrarySelection?,
    ownerId: Long?,
    onSelect: (LibrarySelection) -> Unit,
    onBack: () -> Unit,
    player: PlayerViewModel,
) {
    when (selection) {
        null -> LibraryOverview(api, ownerId, onSelect, onBack)
        is LibrarySelection.Play -> PlaylistDetails(api, selection, onBack, player)
        is LibrarySelection.Release -> AlbumDetails(api, selection.album, onBack, player)
        is LibrarySelection.Performer -> ArtistDetails(api, selection.artist, onBack, onSelect, player)
        is LibrarySelection.Friend -> FriendDetails(api, selection.profile, onBack, onSelect, player)
    }
}

@Composable
private fun LibraryOverview(api: CatalogApi, ownerId: Long?, onSelect: (LibrarySelection) -> Unit, onBack: () -> Unit) {
    var tab by remember { mutableStateOf(LibraryTab.Playlists) }
    var query by remember(tab) { mutableStateOf("") }
    var submitted by remember(tab) { mutableStateOf("") }
    var revision by remember { mutableIntStateOf(0) }
    var create by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()

    if (create) CollectionForm("Новый плейлист", null, { create = false }, onSaved = { created ->
        create = false
        revision++
        onSelect(LibrarySelection.Play(created))
    }) { title, description, hidden -> api.createPlaylist(title, description, hidden) }
    val playlists = if (tab == LibraryTab.Playlists) rememberCatalogList(revision, Playlist::key) { api.playlists(it) } else null
    val albumSource: (Int) -> CatalogPage<Album> = { offset ->
        if (submitted.isEmpty()) api.followedAlbums(offset) else api.searchAlbums(submitted, offset)
    }
    val albums = if (tab == LibraryTab.Albums) rememberCatalogList(submitted, { it.owner_id to it.album_id }, albumSource) else null
    val artistSource: (Int) -> CatalogPage<Artist> = { offset ->
        val results = if (submitted.isEmpty()) emptyList() else api.searchArtists(submitted, offset)
        CatalogPage(results, next_offset = (offset + results.size).takeIf { results.size == 50 })
    }
    val artists = if (tab == LibraryTab.Artists) rememberCatalogList(submitted, Artist::id, artistSource) else null
    val friends = if (tab == LibraryTab.Friends) rememberCatalogList(api, Profile::id) { api.friends(it) } else null

    CatalogColumn("Медиатека", onBack = onBack) {
        item {
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                LibraryTab.entries.forEach { entry ->
                    FilterChip(selected = tab == entry, onClick = { tab = entry }, label = { Text(entry.label) })
                }
            }
        }
        when (tab) {
            LibraryTab.Playlists -> {
                val page = requireNotNull(playlists)
                item { TextButton({ create = true }) { Text("Создать плейлист") } }
                emptyCollection(page, "Плейлистов пока нет")
                items(page.items) { playlist ->
                    CollectionRow(playlist.title, "${playlist.count} треков", playlist.artwork_url, playlist.key) {
                        onSelect(LibrarySelection.Play(playlist, editable = playlist.owner_id == ownerId))
                    }
                }
                loadFooter(page) { scope.launch { page.load { api.playlists(it) } } }
            }
            LibraryTab.Albums -> {
                val page = requireNotNull(albums)
                item { CollectionSearch("Поиск альбомов", query, { query = it }, { submitted = query.trim() }) }
                emptyCollection(page, if (submitted.isEmpty()) "Сохранённых альбомов пока нет" else "Альбомы не найдены")
                items(page.items) { album ->
                    CollectionRow(album.title, album.artists.joinToString { it.name }, album.artwork_url, "${album.owner_id}_${album.album_id}") {
                        onSelect(LibrarySelection.Release(album))
                    }
                }
                loadFooter(page) { scope.launch { page.load(albumSource) } }
            }
            LibraryTab.Artists -> {
                val page = requireNotNull(artists)
                item { CollectionSearch("Поиск исполнителей", query, { query = it }, { submitted = query.trim() }) }
                if (submitted.isNotEmpty()) emptyCollection(page, "Исполнители не найдены")
                items(page.items) { artist ->
                    CollectionRow(artist.name, "", artist.photo_url, artist.id) { onSelect(LibrarySelection.Performer(artist)) }
                }
                loadFooter(page) { scope.launch { page.load(artistSource) } }
            }
            LibraryTab.Friends -> {
                val page = requireNotNull(friends)
                emptyCollection(page, "Нет доступных друзей")
                items(page.items.filter { it.id != null }) { friend ->
                    CollectionRow("${friend.first_name} ${friend.last_name}".trim(), "", friend.photo_url, friend.id.toString()) {
                        onSelect(LibrarySelection.Friend(friend))
                    }
                }
                loadFooter(page) { scope.launch { page.load { api.friends(it) } } }
            }
        }
    }
}

@Composable
private fun CollectionSearch(label: String, value: String, onChange: (String) -> Unit, onSearch: () -> Unit) {
    OutlinedTextField(value, onChange, Modifier.fillMaxWidth(), singleLine = true,
        label = { Text(label) }, trailingIcon = { TextButton(onSearch) { Text("Найти") } })
}

private fun <T> LazyListScope.emptyCollection(page: CatalogList<T>, title: String) {
    if (!page.loading && page.error == null && page.next == null && page.items.isEmpty()) {
        item { Text(title, color = TextMuted, style = MaterialTheme.typography.bodyLarge) }
    }
}

@Composable
private fun PlaylistDetails(api: CatalogApi, selection: LibrarySelection.Play, onBack: () -> Unit, player: PlayerViewModel) {
    var playlist by remember(selection) { mutableStateOf(selection.playlist) }
    var revision by remember(selection) { mutableIntStateOf(0) }
    var edit by remember { mutableStateOf(false) }
    var remove by remember { mutableStateOf<(() -> Unit)?>(null) }
    var addTrack by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()
    val source: (Int) -> CatalogPage<Track> = { api.playlistTracks(playlist, it).catalogPage() }
    val tracks = rememberCatalogList(playlist.key to revision, Track::key, source)
    val controls = remember(tracks) { CollectionControls(tracks) }
    fun action(run: () -> Unit, done: () -> Unit = { revision++ }) {
        scope.launch {
            error = catalogAction(run) { done() }
        }
    }

    if (edit) CollectionForm("Редактировать плейлист", playlist, { edit = false }, onSaved = {
        playlist = it
        edit = false
    }) { title, description, _ -> api.editPlaylist(playlist, title, description) }
    remove?.let { command ->
        AlertDialog(onDismissRequest = { remove = null }, title = { Text("Удалить плейлист?") },
            text = { Text(playlist.title) }, dismissButton = { TextButton({ remove = null }) { Text("Отмена") } },
            confirmButton = { TextButton({ remove = null; command() }) { Text("Удалить") } })
    }
    if (addTrack) AddTrackToPlaylist(api, playlist, { addTrack = false }) { revision++ }

    CatalogColumn(playlist.title, error, onBack) {
        playlist.description?.takeIf { it.isNotBlank() }?.let { text -> item { Text(text, color = TextMuted) } }
        if (selection.editable) item {
            FlowRow(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                TextButton({ addTrack = true }) { Text("Добавить трек") }
                TextButton({ edit = true }) { Text("Редактировать") }
                TextButton({ remove = { action({ api.deletePlaylist(playlist) }, onBack) } }) { Text("Удалить плейлист") }
            }
        }
        collectionTrackRows(controls, player, api, scope, loadOne = { tracks.load(source) },
            remove = if (selection.editable) { track -> action({ api.removeFromPlaylist(playlist, track) }) } else null)
    }
}

@Composable
private fun AlbumDetails(api: CatalogApi, album: Album, onBack: () -> Unit, player: PlayerViewModel) {
    val scope = rememberCoroutineScope()
    var loadedAlbum by remember(album) { mutableStateOf(album) }
    var error by remember { mutableStateOf<String?>(null) }
    var saving by remember { mutableStateOf(false) }
    val tracks = remember(album) { CatalogList(Track::key) }
    val controls = remember(tracks) { CollectionControls(tracks) }
    suspend fun loadPage() {
        val offset = tracks.next ?: return
        // The engine may return the complete access locator on the first page.
        var response: AlbumTracks? = null
        tracks.load { requested -> api.albumTracks(loadedAlbum, requested).also { response = it }.tracks.catalogPage() }
        if (offset == 0 && response != null) loadedAlbum = requireNotNull(response).album
    }
    LaunchedEffect(tracks) { loadPage() }
    CatalogColumn(loadedAlbum.title, error, onBack) {
        item {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                CoverArt(Modifier.size(66.dp), loadedAlbum.artwork_url, "${loadedAlbum.owner_id}_${loadedAlbum.album_id}")
                Column(Modifier.weight(1f)) {
                    Text(loadedAlbum.artists.joinToString { it.name }, style = MaterialTheme.typography.titleMedium)
                    loadedAlbum.description?.takeIf(String::isNotBlank)?.let { Text(it, color = TextMuted) }
                }
            }
        }
        item {
            TextButton(enabled = !saving, onClick = {
                val selected = loadedAlbum
                val follow = !selected.is_followed
                scope.launch {
                    saving = true
                    try {
                        error = catalogAction({ api.followAlbum(selected, follow) }) { loadedAlbum = selected.copy(is_followed = follow) }
                    } finally {
                        saving = false
                    }
                }
            }) { Text(if (loadedAlbum.is_followed) "Убрать из медиатеки" else "Сохранить альбом") }
        }
        collectionTrackRows(controls, player, api, scope, loadOne = { loadPage() })
    }
}

@Composable
private fun ArtistDetails(api: CatalogApi, artist: Artist, onBack: () -> Unit, onSelect: (LibrarySelection) -> Unit, player: PlayerViewModel) {
    val scope = rememberCoroutineScope()
    val trackSource: (Int) -> CatalogPage<Track> = { api.artistTracks(artist.id, it).catalogPage() }
    val albumSource: (Int) -> CatalogPage<Album> = { api.artistAlbums(artist.id, it).albums }
    val tracks = rememberCatalogList(artist, Track::key, trackSource)
    val albums = rememberCatalogList(artist, { it.owner_id to it.album_id }, albumSource)
    CatalogColumn(artist.name, onBack = onBack) {
        item { Text("Треки", style = MaterialTheme.typography.titleLarge) }
        trackRows(tracks, player, api)
        loadFooter(tracks) { scope.launch { tracks.load(trackSource) } }
        item { Text("Альбомы", style = MaterialTheme.typography.titleLarge) }
        items(albums.items) { album ->
            CollectionRow(album.title, "", album.artwork_url, "${album.owner_id}_${album.album_id}") {
                onSelect(LibrarySelection.Release(album))
            }
        }
        loadFooter(albums) { scope.launch { albums.load(albumSource) } }
    }
}

@Composable
private fun FriendDetails(api: CatalogApi, friend: Profile, onBack: () -> Unit, onSelect: (LibrarySelection) -> Unit, player: PlayerViewModel) {
    val id = friend.id ?: return
    val scope = rememberCoroutineScope()
    val musicSource: (Int) -> CatalogPage<Track> = { api.friendTracks(id, it).catalogPage() }
    val playlistSource: (Int) -> CatalogPage<Playlist> = { api.friendPlaylists(id, it) }
    val tracks = rememberCatalogList(friend, Track::key, musicSource)
    val playlists = rememberCatalogList(friend, Playlist::key, playlistSource)
    CatalogColumn("${friend.first_name} ${friend.last_name}".trim(), onBack = onBack) {
        item { Text("Треки", style = MaterialTheme.typography.titleLarge) }
        trackRows(tracks, player, api)
        loadFooter(tracks) { scope.launch { tracks.load(musicSource) } }
        item { Text("Плейлисты", style = MaterialTheme.typography.titleLarge) }
        items(playlists.items) { playlist ->
            CollectionRow(playlist.title, "", playlist.artwork_url, playlist.key) {
                onSelect(LibrarySelection.Play(playlist, editable = false))
            }
        }
        loadFooter(playlists) { scope.launch { playlists.load(playlistSource) } }
    }
}

@Composable
internal fun CollectionRow(title: String, detail: String, artwork: String?, key: String, onOpen: () -> Unit) {
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    val focused by interaction.collectIsFocusedAsState()
    Row(Modifier.fillMaxWidth().heightIn(min = 60.dp).clip(RoundedCornerShape(8.dp))
        .background(if (hovered || focused) RaisedPanel else Color.Transparent)
        .clickable(interactionSource = interaction, indication = LocalIndication.current, role = Role.Button,
            onClickLabel = title, onClick = onOpen).padding(horizontal = 10.dp, vertical = 6.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
        CoverArt(Modifier.size(48.dp), artwork, key, radius = 6)
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.titleMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
            if (detail.isNotBlank()) Text(detail, color = TextMuted, style = MaterialTheme.typography.bodySmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
        }
        Glyph(MusicIcon.Expand, Modifier.size(18.dp), Highlight)
    }
}

private class CollectionControls(val page: CatalogList<Track>) {
    var query by mutableStateOf("")
    var sort by mutableStateOf(CollectionTrackSort.Original)
    var selecting by mutableStateOf(false)
    var selected by mutableStateOf(emptySet<String>())
    val visible by derivedStateOf { visibleCollectionTracks(page.items, query, sort) }
    val chosen by derivedStateOf { selectedCollectionTracks(visible, selected) }

    fun stopSelection() { selecting = false; selected = emptySet() }
    fun toggle(track: Track) {
        selected = if (track.key in selected) selected - track.key else selected + track.key
    }
}

private fun LazyListScope.collectionTrackRows(
    controls: CollectionControls, player: PlayerViewModel, api: CatalogApi, scope: kotlinx.coroutines.CoroutineScope,
    loadOne: suspend () -> Unit, remove: ((Track) -> Unit)? = null,
) {
    val page = controls.page
    item {
        var sortMenu by remember(controls) { mutableStateOf(false) }
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            OutlinedTextField(controls.query, { controls.query = it; controls.stopSelection() },
                Modifier.fillMaxWidth(), singleLine = true, label = { Text("Поиск по трекам") })
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Box {
                    TextButton({ sortMenu = true }) { Text(controls.sort.label) }
                    DropdownMenu(sortMenu, { sortMenu = false }) {
                        CollectionTrackSort.entries.forEach { sort ->
                            DropdownMenuItem(text = { Text(sort.label) }, onClick = {
                                controls.sort = sort; controls.stopSelection(); sortMenu = false
                            })
                        }
                    }
                }
                if (controls.selecting) {
                    TextButton({ player.play(controls.chosen, 0); controls.stopSelection() }, enabled = controls.chosen.isNotEmpty()) {
                        Text("Играть выбранные (${controls.chosen.size})")
                    }
                    TextButton(controls::stopSelection) { Text("Отмена") }
                } else {
                    TextButton({ controls.selecting = true }, enabled = controls.visible.isNotEmpty()) { Text("Выбрать треки") }
                }
            }
            if (page.next != null && page.initialized) {
                Text("Поиск и сортировка только по загруженным трекам: ${page.items.size}.",
                    style = MaterialTheme.typography.bodySmall, color = TextMuted)
                TextButton(enabled = !page.loading, onClick = {
                    scope.launch {
                        // Bounded per explicit tap. A bad cursor, request failure or disposal stops the scan.
                        repeat(100) {
                            if (page.loading || page.next == null) return@launch
                            loadOne()
                            if (page.error != null) return@launch
                        }
                    }
                }) { Text("Загрузить для поиска по всему списку") }
            }
        }
    }
    val visible = controls.visible
    if (page.initialized && page.items.isNotEmpty() && visible.isEmpty()) item {
        Text(if (page.next == null) "Треки не найдены" else "В загруженной части совпадений нет", color = TextMuted)
    }
    emptyCollection(page, "Треков пока нет")
    itemsIndexed(visible, key = { _, track -> track.key }) { index, track ->
        val scope = rememberCoroutineScope()
        var error by remember(track.key) { mutableStateOf<String?>(null) }
        Column {
            TrackRow(track, controls.selecting && track.key in controls.selected, {
                if (controls.selecting) controls.toggle(track) else player.play(visible, index)
            }) {
                if (controls.selecting) {
                    Checkbox(track.key in controls.selected, onCheckedChange = { controls.toggle(track) })
                } else {
                    TrackActions(track, player::playNext, player::playLast,
                        if (remove == null) "Скачать трек" else "Убрать из плейлиста") {
                        if (remove != null) remove(track)
                        else scope.launch { error = catalogAction({ api.download(track) }) }
                    }
                }
            }
            error?.let { ErrorNotice(it) }
        }
    }
    if (page.loading) item { LinearProgressIndicator(Modifier.fillMaxWidth()) }
    page.error?.let { message -> item { ErrorNotice(message) } }
    if (!page.loading && page.next != null) item {
        // The footer disappears during its own load. Keep the job in the screen scope, not the item.
        TextButton({ scope.launch { loadOne() } }) { Text(if (page.error == null) "Загрузить ещё" else "Повторить") }
    }
}

private fun LazyListScope.trackRows(
    page: CatalogList<Track>, player: PlayerViewModel, api: CatalogApi, remove: ((Track) -> Unit)? = null,
) {
    emptyCollection(page, "Треков пока нет")
    itemsIndexed(page.items, key = { _, track -> track.key }) { index, track ->
        val scope = rememberCoroutineScope()
        var error by remember(track.key) { mutableStateOf<String?>(null) }
        Column {
            TrackRow(track, false, { player.play(page.items, index) }) {
                TrackActions(track, player::playNext, player::playLast,
                    if (remove == null) "Скачать трек" else "Убрать из плейлиста") {
                    if (remove != null) remove(track)
                    else scope.launch { error = catalogAction({ api.download(track) }) }
                }
            }
            error?.let { ErrorNotice(it) }
        }
    }
}

@Composable
private fun CollectionForm(
    title: String,
    initial: Playlist?,
    onDismiss: () -> Unit,
    onSaved: (Playlist) -> Unit,
    save: (String, String, Boolean) -> Playlist,
) {
    var name by remember { mutableStateOf(initial?.title.orEmpty()) }
    var description by remember { mutableStateOf(initial?.description.orEmpty()) }
    var hidden by remember { mutableStateOf(false) }
    var waiting by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()
    AlertDialog(onDismissRequest = { if (!waiting) onDismiss() }, title = { Text(title) }, text = {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedTextField(name, { name = it }, label = { Text("Название") }, singleLine = true, enabled = !waiting)
            OutlinedTextField(description, { description = it }, label = { Text("Описание") }, enabled = !waiting, maxLines = 3)
            if (initial == null) Row(verticalAlignment = Alignment.CenterVertically) {
                Checkbox(hidden, { hidden = it }, enabled = !waiting)
                Text("Скрытый плейлист")
            }
            error?.let { ErrorNotice(it) }
        }
    }, confirmButton = {
        TextButton(enabled = name.isNotBlank() && !waiting, onClick = {
            waiting = true
            scope.launch {
                try {
                    error = catalogAction({ save(name.trim(), description.trim(), hidden) }, onSaved)
                } finally {
                    waiting = false
                }
            }
        }) { Text("Сохранить") }
    }, dismissButton = { TextButton(onDismiss, enabled = !waiting) { Text("Отмена") } })
}

@Composable
private fun AddTrackToPlaylist(api: CatalogApi, playlist: Playlist, onDismiss: () -> Unit, onAdded: () -> Unit) {
    var query by remember { mutableStateOf("") }
    var search by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()
    val source: (Int) -> CatalogPage<Track> = { offset ->
        if (search.isEmpty()) CatalogPage() else api.search(search, offset, 30).catalogPage()
    }
    val results = rememberCatalogList(search, Track::key, source)
    AlertDialog(onDismissRequest = { if (!busy) onDismiss() }, title = { Text("Добавить трек") }, text = {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            CollectionSearch("Название или исполнитель", query, { query = it }, { search = query.trim() })
            error?.let { ErrorNotice(it) }
            androidx.compose.foundation.lazy.LazyColumn(Modifier.heightIn(max = 310.dp)) {
                emptyCollection(results, if (search.isEmpty()) "Введите название или исполнителя" else "Треки не найдены")
                items(results.items, key = Track::key) { track ->
                    TextButton(enabled = !busy, onClick = {
                        busy = true
                        scope.launch {
                            try {
                                error = catalogAction({ api.addToPlaylist(playlist, track) }) { onAdded(); onDismiss() }
                            } finally {
                                busy = false
                            }
                        }
                    }) { Text("${track.artist} — ${track.title}", maxLines = 2, overflow = TextOverflow.Ellipsis) }
                }
                loadFooter(results) { scope.launch { results.load(source) } }
            }
        }
    }, confirmButton = { TextButton(onDismiss, enabled = !busy) { Text("Закрыть") } })
}

internal suspend fun <T> catalogAction(run: () -> T, done: (T) -> Unit = {}): String? = try {
    done(withContext(Dispatchers.Default) { run() })
    null
} catch (failure: CancellationException) {
    throw failure
} catch (failure: Exception) {
    failure.message ?: "Не удалось выполнить действие."
}
