package com.dec.privatemusic.player

/** Offline catalog used by rendering tests and the opt-in desktop demo mode. */
class DemoCatalogApi : CatalogApi {
    override val isDemo: Boolean = true
    private val offline = mutableListOf<OfflineTrack>()
    private val library = demoTracks.toMutableList()
    private val collections = mutableListOf(Playlist(1, 1, "В дороге", count = 3))
    private val playlistContents = mutableMapOf("1_1" to demoTracks.take(3))
    private val savedAlbums = mutableSetOf<String>()
    private var nextPlaylistId = 2L
    private val demoArtist = Artist("demo", "Rammstein")
    private val demoFriend = Profile(2, "Demo", "Listener")
    private val listened = demoTracks.map { ListeningEntry(it, 1_790_000_000) }.toMutableList()

    override fun library(offset: Int, count: Int): TrackPage = trackPage(library, offset, count)
    override fun search(query: String, offset: Int, count: Int): TrackPage {
        val matches = demoTracks.filter { "${it.artist} ${it.title}".contains(query, ignoreCase = true) }
        return trackPage(matches, offset, count)
    }
    override fun catalogMixes(): List<MusicMix> = listOf(
        MusicMix("common", "Мой микс", "Демонстрационная подборка"),
        MusicMix("daily", "Микс дня", "Пять треков"),
    )
    override fun streamMix(id: String, options: String?, offset: Int): List<Track> = demoTracks.drop(offset)
    override fun recommendations(): List<Track> = demoTracks
    override fun newReleases(): List<Album> = listOf(Album(1, 1, "Private Music Selection", artists = listOf(ArtistRef("demo", "Private Music"))))
    override fun playlists(offset: Int, count: Int) = page(collections, offset, count)
    override fun playlistTracks(playlist: Playlist, offset: Int, count: Int): TrackPage =
        trackPage(playlistContents[playlist.key].orEmpty(), offset, count)
    override fun createPlaylist(title: String, description: String, hidden: Boolean): Playlist =
        Playlist(nextPlaylistId++, 1, title, description).also { collections += it }
    override fun editPlaylist(playlist: Playlist, title: String, description: String): Playlist =
        playlist.copy(title = title, description = description).also { edited ->
            val index = collections.indexOfFirst { it.key == playlist.key }
            if (index >= 0) collections[index] = edited
        }
    override fun deletePlaylist(playlist: Playlist) {
        collections.removeAll { it.key == playlist.key }
        playlistContents.remove(playlist.key)
    }
    override fun addToPlaylist(playlist: Playlist, track: Track) {
        updatePlaylistTracks(playlist, (playlistContents[playlist.key].orEmpty() + track).distinctBy { it.key })
    }
    override fun removeFromPlaylist(playlist: Playlist, track: Track) {
        updatePlaylistTracks(playlist, playlistContents[playlist.key].orEmpty().filterNot { it.key == track.key })
    }

    private fun updatePlaylistTracks(playlist: Playlist, tracks: List<Track>) {
        playlistContents[playlist.key] = tracks
        val index = collections.indexOfFirst { it.key == playlist.key }
        if (index >= 0) collections[index] = collections[index].copy(count = tracks.size)
    }
    override fun followedAlbums(offset: Int, count: Int) =
        page(newReleases().filter { "${it.owner_id}_${it.album_id}" in savedAlbums }, offset, count)
    override fun searchAlbums(query: String, offset: Int, count: Int) =
        page(newReleases().filter { it.title.contains(query, true) }, offset, count)
    override fun albumTracks(album: Album, offset: Int, count: Int) =
        AlbumTracks(album.copy(is_followed = "${album.owner_id}_${album.album_id}" in savedAlbums), trackPage(demoTracks, offset, count))
    override fun followAlbum(album: Album, follow: Boolean) {
        val key = "${album.owner_id}_${album.album_id}"
        if (follow) savedAlbums.add(key) else savedAlbums.remove(key)
    }
    override fun searchArtists(query: String, offset: Int, count: Int) =
        listOf(demoArtist).filter { it.name.contains(query, true) }.drop(offset).take(count)
    override fun artistTracks(id: String, offset: Int, count: Int) =
        trackPage(demoTracks.filter { it.artist == demoArtist.name }, offset, count)
    override fun artistAlbums(id: String, offset: Int, count: Int) = ArtistAlbums(page(newReleases(), offset, count))
    override fun friends(offset: Int, count: Int) = page(listOf(demoFriend), offset, count)
    override fun friendTracks(id: Long, offset: Int, count: Int) = trackPage(demoTracks, offset, count)
    override fun friendPlaylists(id: Long, offset: Int, count: Int) = page(emptyList<Playlist>(), offset, count)
    override fun listeningHistory() = listened.toList()
    override fun removeListeningHistory(track: Track) { listened.removeAll { it.track.key == track.key } }
    override fun clearListeningHistory() = listened.clear()
    override fun listeningStats(scope: String, choice: String?) = ListeningStats(ListeningSummary())
    override fun resetListeningStats() = Unit
    override fun setUtcOffset(minutes: Int) = Unit

    private var rules = standardSmartRules
    private var preferences = TastePreferences()
    override fun monthPlays() = demoTracks.associate { it.key to 3 }
    override fun smartRules() = rules
    override fun saveSmartRules(rules: List<SmartRule>) {
        this.rules = rules.toList()
    }
    override fun taste() = preferences
    override fun setTaste(preferences: TastePreferences) {
        this.preferences = preferences
    }

    private fun <T> page(items: List<T>, offset: Int, count: Int) =
        CatalogPage(items.drop(offset).take(count), items.size, (offset + count).takeIf { it < items.size })

    private fun trackPage(items: List<Track>, offset: Int, count: Int): TrackPage {
        val page = page(items, offset, count)
        return TrackPage(page.items, page.total, page.next_offset)
    }

    override fun downloads(): List<OfflineTrack> = offline.toList()
    override fun localAudio(): List<OfflineTrack> = emptyList()
    override fun importLocalAudio(path: String, displayName: String): OfflineTrack =
        throw PlayerException("Импорт доступен в обычном режиме.")
    override fun editLocalAudioMetadata(trackId: String, labels: LocalAudioLabels): OfflineTrack =
        throw PlayerException("В деморежиме нет импортированных файлов.", "unavailable")
    override fun downloadDetails(trackId: String): DownloadDetails? = null // Demo mode has no real file facts.
    override fun download(track: Track): OfflineTrack {
        val item = OfflineTrack(track, "demo://${track.key}", 0, 0)
        if (offline.none { it.track.key == track.key }) offline += item
        return item
    }
    override fun removeDownload(trackId: String): Boolean = offline.removeAll { it.track.key == trackId }
    override fun lyrics(track: Track): Lyrics = Lyrics(
        source = "demo",
        text = "${track.artist} — ${track.title}\nДемонстрационный текст песни",
        lines = listOf(LyricsLine(0.0, "Демонстрационный текст песни")),
    )
    private val personalTexts = mutableMapOf<String, PersonalLyrics>()
    override fun lyricsVersions(track: Track): List<Lyrics> = listOf(lyrics(track))
    override fun personalLyrics(track: Track) = personalTexts[track.key] ?: PersonalLyrics()
    override fun setLyricsOffset(track: Track, offset: Double) {
        personalTexts[track.key] = personalLyrics(track).copy(offset = offset)
    }
    override fun saveLyricsVersion(track: Track, lyrics: Lyrics) {
        personalTexts[track.key] = personalLyrics(track).copy(lyrics = lyrics)
    }
    override fun importLyrics(track: Track, raw: String) {
        throw PlayerException("Импорт LRC доступен в обычном режиме.")
    }
    override fun resetPersonalLyrics(track: Track) {
        personalTexts.remove(track.key)
    }

    override fun addToLibrary(track: Track): Track {
        if (library.none { it.key == track.key }) library.add(0, track)
        return track
    }
    override fun removeFromLibrary(track: Track) {
        library.removeAll { it.key == track.key }
    }
}
