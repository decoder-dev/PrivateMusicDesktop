package com.dec.privatemusic.player

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.updateAndGet
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.coroutines.coroutineContext

data class MixLaunch(val source: JsonObject, val tracks: List<Track>, val nextOffset: Int?)
data class TrackLyrics(val trackKey: String, val lyrics: Lyrics? = null, val error: String? = null, val offset: Double = 0.0)

class CatalogViewModel(
    private val api: CatalogApi,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
) {
    val isDemo: Boolean get() = api.isDemo

    private val mutableLibrary = MutableStateFlow(CatalogPageState<Track>())
    private val mutableFavoriteCopies = MutableStateFlow<Map<String, Track>>(emptyMap())
    private val mutableFavoriteBusy = MutableStateFlow(false)
    private val libraryOperation = Mutex()
    private val tasteOperation = Mutex()
    private val downloadOperation = Mutex()
    private val mutableRecommendations = MutableStateFlow(CatalogLoadState<List<Track>>(emptyList()))
    private val mutableSearch = MutableStateFlow(CatalogPageState<Track>())
    private val mutableMixes = MutableStateFlow(CatalogLoadState<List<MusicMix>>(emptyList()))
    private val mutableReleases = MutableStateFlow(CatalogLoadState<List<Album>>(emptyList()))
    private val mutableDownloads = MutableStateFlow(CatalogLoadState<List<OfflineTrack>>(emptyList()))
    private val mutableLyrics = MutableStateFlow<TrackLyrics?>(null)
    private val mutableLyricsGeneration = MutableStateFlow(0L)
    private val mutableMixLaunch = MutableStateFlow(CatalogLoadState<Unit>(Unit))
    // Compatibility for playback actions/older screens; section reads have independent error states.
    private val mutableError = MutableStateFlow<String?>(null)
    private val started = MutableStateFlow(false)
    private var searchJob: Job? = null
    private var lyricsJob: Job? = null
    private var mixJob: Job? = null

    val libraryState = mutableLibrary.asStateFlow()
    val searchState = mutableSearch.asStateFlow()
    val recommendationsState = mutableRecommendations.asStateFlow()
    val mixesState = mutableMixes.asStateFlow()
    val releasesState = mutableReleases.asStateFlow()
    val downloadsState = mutableDownloads.asStateFlow()
    val mixLaunchState = mutableMixLaunch.asStateFlow()
    val favoriteCopies = mutableFavoriteCopies.asStateFlow()
    val canFavorite = combine(mutableLibrary, mutableFavoriteBusy) { page, busy ->
        page.initialized && !page.loading && !busy
    }.stateIn(scope, SharingStarted.Eagerly, false)
    val library: StateFlow<List<Track>> = libraryState.map { it.items }.stateIn(scope, SharingStarted.Eagerly, emptyList())
    val recommendations = recommendationsState.map { it.value }.stateIn(scope, SharingStarted.Eagerly, emptyList())
    val searchResults = searchState.map { it.items }.stateIn(scope, SharingStarted.Eagerly, emptyList())
    val mixes = mixesState.map { it.value }.stateIn(scope, SharingStarted.Eagerly, emptyList())
    val releases = releasesState.map { it.value }.stateIn(scope, SharingStarted.Eagerly, emptyList())
    val downloads = downloadsState.map { it.value }.stateIn(scope, SharingStarted.Eagerly, emptyList())
    val lyrics = mutableLyrics.asStateFlow()
    val error = mutableError.asStateFlow()
    val loading = mixLaunchState.map { it.loading }.stateIn(scope, SharingStarted.Eagerly, false)
    val searching = searchState.map { it.loading }.stateIn(scope, SharingStarted.Eagerly, false)

    fun start() {
        if (!started.compareAndSet(false, true)) return
        scope.launch {
            try {
                api.setUtcOffset(platformUtcOffset())
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                // Optional session setup is independent from reading the library or playing a track.
            }
        }
        refreshLibrary()
        refreshRecommendations()
        refreshReleases()
        refreshMixes()
        refreshDownloads()
    }

    fun refreshRecommendations() = load(mutableRecommendations) { api.recommendations().distinctBy(Track::key) }
    fun refreshReleases() = load(mutableReleases) { api.newReleases().distinctBy { it.owner_id to it.album_id } }
    fun refreshMixes() = load(mutableMixes) { api.catalogMixes().distinctBy { it.id to it.options } }

    fun refreshLibrary() = libraryTask(refresh = true, all = false)
    fun loadMoreLibrary() = libraryTask(refresh = false, all = false)
    fun loadAllLibrary() = libraryTask(refresh = false, all = true)

    private fun libraryTask(refresh: Boolean, all: Boolean) {
        scope.launch {
            if (!libraryOperation.tryLock()) return@launch
            try {
                if (refresh || !mutableLibrary.value.initialized) {
                    // Initialization and recovery from an unconfirmed mutation replace (never append to) stale rows.
                    // Preserve existing items/state on a failed refresh, but retry the new first page.
                    mutableLibrary.update { it.copy(loading = true, error = null) }
                    val page = try {
                        api.library()
                    } catch (failure: CancellationException) {
                        throw failure
                    } catch (failure: Exception) {
                        ensureActive()
                        mutableLibrary.update { it.failed(failure) }
                        return@launch
                    }
                    ensureActive()
                    mutableLibrary.value = CatalogPageState<Track>().append(page.catalogPage(), 0, Track::key)
                    if (all && mutableLibrary.value.error == null) loadLibraryPages(all = true)
                } else {
                    if (mutableLibrary.value.nextOffset == null) return@launch
                    loadLibraryPages(all)
                }
                reconcileFavoriteCopies()
                refreshFamiliarTracks()
            } finally {
                mutableLibrary.update { it.copy(loading = false) }
                libraryOperation.unlock()
            }
        }
    }

    /** Caller holds libraryOperation. A finite budget avoids looping on a broken or enormous catalogue. */
    private suspend fun loadLibraryPages(all: Boolean) {
        val limit = if (all) 100 else 1
        repeat(limit) {
            coroutineContext.ensureActive()
            val current = mutableLibrary.value
            val offset = current.nextOffset ?: return
            mutableLibrary.value = current.copy(loading = true, error = null)
            try {
                val page = api.library(offset)
                coroutineContext.ensureActive()
                val next = current.append(page.catalogPage(), offset, Track::key)
                mutableLibrary.value = next.copy(loading = all && next.nextOffset != null && next.error == null)
                if (next.error != null || next.nextOffset == null) return
            } catch (failure: CancellationException) {
                throw failure
            } catch (failure: Exception) {
                coroutineContext.ensureActive()
                mutableLibrary.value = current.failed(failure)
                return
            }
        }
    }

    fun search(query: String) {
        val request = mutableSearch.updateAndGet {
            CatalogPageState(query = query.trim(), generation = it.generation + 1, loading = true)
        }
        searchJob?.cancel()
        launchSearch(request)
    }

    fun loadMoreSearch() {
        val current = mutableSearch.value
        if (current.loading || current.nextOffset == null) return
        val request = current.copy(loading = true, error = null)
        if (!mutableSearch.compareAndSet(current, request)) return
        launchSearch(request)
    }

    private fun launchSearch(request: CatalogPageState<Track>) {
        searchJob = scope.launch {
            val offset = request.nextOffset ?: return@launch
            val next = try {
                val page = if (request.query.isBlank()) {
                    val tracks = api.recommendations()
                    CatalogPage(tracks, tracks.size)
                } else api.search(request.query, offset).catalogPage()
                ensureActive()
                request.append(page, offset, Track::key)
            } catch (failure: CancellationException) {
                throw failure
            } catch (failure: Exception) {
                ensureActive()
                request.failed(failure)
            }
            // Cancellation doesn't interrupt synchronous FFI. Never let a superseded request publish.
            mutableSearch.compareAndSet(request, next)
        }
    }

    fun playMix(mix: MusicMix, onReady: (MixLaunch) -> Unit) {
        val request = mutableMixLaunch.updateAndGet { it.copy(loading = true, error = null, generation = it.generation + 1) }
        mutableError.value = null
        mixJob?.cancel()
        mixJob = scope.launch {
            try {
                val launch = loadMix(mix)
                ensureActive()
                if (mutableMixLaunch.value == request) onReady(launch)
                mutableMixLaunch.compareAndSet(request, request.copy(initialized = true, loading = false))
            } catch (failure: CancellationException) {
                throw failure
            } catch (failure: Exception) {
                ensureActive()
                val message = failure.message ?: "Не удалось запустить микс."
                if (mutableMixLaunch.compareAndSet(request, request.copy(loading = false, error = message))) {
                    mutableError.value = message
                }
            }
        }
    }

    fun cancelMixLaunch() {
        mixJob?.cancel()
        mutableMixLaunch.update { it.copy(loading = false, error = null, generation = it.generation + 1) }
    }

    private fun loadMix(mix: MusicMix): MixLaunch {
        var options = mix.options
        val tracks = try {
            api.streamMix(mix.id, options)
        } catch (error: PlayerException) {
            val message = error.message.orEmpty()
            val optionsRejected = message.equals("Invalid request.", ignoreCase = true) ||
                message.startsWith("VK error 8:", ignoreCase = true) ||
                message.equals("Bad request", ignoreCase = true)
            if (options == null || !optionsRejected) throw error
            options = null
            api.streamMix(mix.id, null)
        }
        if (tracks.isEmpty()) throw PlayerException("В этом миксе пока нет треков.")
        val source = buildJsonObject {
            if (mix.id == "common" && options == null) {
                put("kind", "personal")
            } else {
                put("kind", "catalog")
                put("mix_id", mix.id)
            }
            put("options", options)
        }
        return MixLaunch(source, tracks.distinctBy(Track::key), 400)
    }

    fun toggleFavorite(track: Track) {
        scope.launch {
            if (!mutableLibrary.value.initialized || !libraryOperation.tryLock()) return@launch
            mutableFavoriteBusy.value = true
            mutableError.value = null
            var writeStarted = false
            try {
                fun findFavorite(): Track? {
                    val current = mutableLibrary.value.items
                    val copyKey = mutableFavoriteCopies.value[track.key]?.key
                    return current.firstOrNull { it.key == track.key || it.key == copyKey }
                }
                var favorite = findFavorite()
                if (favorite == null && !mutableLibrary.value.complete) {
                    // An unvisited page may contain this track. Don't blindly add a duplicate.
                    loadLibraryPages(all = true)
                    reconcileFavoriteCopies()
                    favorite = findFavorite()
                    if (favorite == null && !mutableLibrary.value.complete) {
                        throw PlayerException(mutableLibrary.value.error ?: "Медиатека загружена не полностью. Загрузите ещё и повторите.")
                    }
                }
                if (favorite != null) {
                    val selected = favorite
                    writeStarted = true
                    api.removeFromLibrary(selected)
                    ensureActive()
                    mutableLibrary.update { state ->
                        state.copy(items = state.items.filterNot { it.key == selected.key }, total = (state.total - 1).coerceAtLeast(0))
                    }
                    mutableFavoriteCopies.update { copies -> copies.filterValues { it.key != selected.key } }
                } else {
                    writeStarted = true
                    val added = api.addToLibrary(track)
                    ensureActive()
                    mutableLibrary.update { state ->
                        state.copy(items = listOf(added) + state.items.filterNot { it.key == added.key },
                            total = if (state.items.any { it.key == added.key }) state.total else state.total + 1)
                    }
                    if (added.key != track.key) mutableFavoriteCopies.update { it + (track.key to added) }
                }
                // A server-side deletion changes the offsets of all subsequent pages; restart if incomplete.
                if (!mutableLibrary.value.complete) {
                    val page = api.library()
                    ensureActive()
                    mutableLibrary.value = CatalogPageState<Track>().append(page.catalogPage(), 0, Track::key)
                }
                refreshFamiliarTracks()
            } catch (failure: CancellationException) {
                throw failure
            } catch (failure: Exception) {
                ensureActive()
                mutableError.value = failure.message ?: "Не удалось изменить медиатеку."
                // A failed mutation may already have reached the service: don't treat stale membership as
                // authoritative and replay a write on the next tap. The user can explicitly refresh.
                if (writeStarted) mutableLibrary.update {
                    it.copy(initialized = false, nextOffset = 0, error = "Не удалось подтвердить результат. Обновите медиатеку.")
                }
            } finally {
                mutableLibrary.update { it.copy(loading = false) }
                mutableFavoriteBusy.value = false
                libraryOperation.unlock()
            }
        }
    }

    private fun reconcileFavoriteCopies() {
        val page = mutableLibrary.value
        if (!page.complete) return
        val present = page.items.mapTo(hashSetOf(), Track::key)
        mutableFavoriteCopies.update { copies -> copies.filterValues { it.key in present } }
    }

    private suspend fun refreshFamiliarTracks() {
        val current = mutableLibrary.value
        // Never overwrite saved familiarity data with a partial page of the user's library.
        if (!current.complete) return
        tasteOperation.withLock {
            try {
                val familiar = current.items.map(Track::key).take(20_000)
                val preferences = api.taste()
                coroutineContext.ensureActive()
                if (preferences.familiar != familiar) api.setTaste(preferences.copy(familiar = familiar))
            } catch (failure: CancellationException) {
                throw failure
            } catch (_: Exception) {
                // Optional recommendation personalization must not invalidate a successful library fetch.
            }
        }
    }

    fun adjustTaste(track: Track, kind: String) = run {
        tasteOperation.withLock {
            val current = api.taste()
            val preferences = when (kind) {
                "less" -> current.copy(less = (current.less + track.key).distinct().takeLast(5_000))
                "tracks" -> current.copy(tracks = (current.tracks + track.key).distinct().takeLast(5_000))
                "artists" -> current.copy(artists = (current.artists + track.artist.trim().lowercase()).filter(String::isNotBlank).distinct().takeLast(1000))
                else -> return@withLock
            }
            coroutineContext.ensureActive()
            api.setTaste(preferences)
        }
    }

    fun refreshDownloads() = downloadsTask()
    fun download(track: Track) = downloadsTask { api.download(track) }
    fun removeDownload(track: Track) = downloadsTask { api.removeDownload(track.key) }

    private fun downloadsTask(action: (() -> Unit)? = null) {
        scope.launch {
            downloadOperation.withLock {
                val request = mutableDownloads.updateAndGet { it.copy(loading = true, error = null) }
                try {
                    action?.invoke()
                    ensureActive()
                    val downloads = api.downloads().distinctBy { it.track.key }
                    ensureActive()
                    mutableDownloads.value = request.copy(value = downloads, initialized = true, loading = false)
                } catch (failure: CancellationException) {
                    throw failure
                } catch (failure: Exception) {
                    ensureActive()
                    val message = failure.message ?: "Не удалось обновить загрузки."
                    mutableDownloads.value = request.copy(loading = false, error = message)
                    if (action != null) mutableError.value = message
                }
            }
        }
    }

    fun lyrics(track: Track) {
        val generation = mutableLyricsGeneration.updateAndGet { it + 1 }
        lyricsJob?.cancel()
        mutableLyrics.value = null
        lyricsJob = scope.launch {
            val result = try {
                val personal = api.personalLyrics(track)
                ensureActive()
                TrackLyrics(track.key, personal.lyrics ?: api.lyrics(track), offset = personal.offset)
            } catch (failure: CancellationException) {
                throw failure
            } catch (failure: Exception) {
                TrackLyrics(track.key, error = failure.message ?: "Не удалось загрузить текст")
            }
            ensureActive()
            if (mutableLyricsGeneration.value == generation) mutableLyrics.value = result
        }
    }

    private fun <T> load(state: MutableStateFlow<CatalogLoadState<T>>, action: () -> T) {
        val existing = state.value
        if (existing.loading) return
        val request = existing.copy(loading = true, error = null, generation = existing.generation + 1)
        if (!state.compareAndSet(existing, request)) return
        scope.launch {
            val result = try {
                val value = action()
                ensureActive()
                request.copy(value = value, initialized = true, loading = false)
            } catch (failure: CancellationException) {
                throw failure
            } catch (failure: Exception) {
                ensureActive()
                request.copy(loading = false, error = failure.message ?: "Не удалось получить данные.")
            }
            state.compareAndSet(request, result)
        }
    }

    private fun run(action: suspend () -> Unit) {
        scope.launch {
            try {
                action()
            } catch (failure: CancellationException) {
                throw failure
            } catch (failure: Exception) {
                ensureActive()
                mutableError.value = failure.message ?: "Не удалось выполнить действие."
            }
        }
    }

    fun close() = scope.cancel()
}
