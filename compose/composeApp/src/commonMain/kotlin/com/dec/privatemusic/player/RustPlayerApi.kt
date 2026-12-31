package com.dec.privatemusic.player

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.shareIn
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray

interface RustTransport {
    fun command(raw: String): String
    fun poll(): String?
    fun free()
}

class RustPlayerApi(
    private val transport: RustTransport,
    private val json: Json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    },
) : PlayerApi, CatalogApi {
    private val playerStateRequest = buildJsonObject { put("command", "player_state") }

    override suspend fun state(): PlayerState = decode(playerStateRequest)

    override suspend fun playTracks(tracks: List<Track>, index: Int) = unitCommand(buildJsonObject {
        put("command", "play_tracks")
        putJsonArray("tracks") { tracks.forEach { add(json.encodeToJsonElement(Track.serializer(), it)) } }
        put("index", index)
    })

    override suspend fun toggle() = unitCommand(buildJsonObject { put("command", "toggle") })
    internal fun pausePlayback() = unitCommand(buildJsonObject { put("command", "pause") })
    internal fun resumePlayback() = unitCommand(buildJsonObject { put("command", "resume") })
    override suspend fun next() = unitCommand(buildJsonObject { put("command", "next") })
    override suspend fun previous() = unitCommand(buildJsonObject { put("command", "previous") })
    override suspend fun seek(seconds: Double) = unitCommand(buildJsonObject {
        put("command", "seek")
        put("seconds", seconds)
    })
    override suspend fun setVolume(volume: Float) = unitCommand(buildJsonObject {
        put("command", "set_volume")
        put("volume", volume)
    })
    override suspend fun jump(index: Int) = unitCommand(buildJsonObject {
        put("command", "jump")
        put("index", index)
    })

    override suspend fun queueSnapshot(): QueueEvent = decode(buildJsonObject { put("command", "queue_snapshot") })
    override fun queueHistory(): List<QueueHistoryItem> = decode(buildJsonObject { put("command", "queue_history") })
    override fun restoreQueue(id: String) = unitCommand(buildJsonObject {
        put("command", "restore_queue")
        put("id", id)
    })
    override suspend fun playNext(track: Track) = queueTrack("play_next", track)
    override suspend fun playLast(track: Track) = queueTrack("play_last", track)
    override suspend fun moveUpcoming(from: Int, to: Int) = unitCommand(buildJsonObject {
        put("command", "move_upcoming")
        put("from", from)
        put("to", to)
    })
    override suspend fun removeFromQueue(index: Int) = unitCommand(buildJsonObject {
        put("command", "remove_from_queue")
        put("index", index)
    })
    override suspend fun clearUpcoming() = unitCommand(buildJsonObject { put("command", "clear_upcoming") })

    private fun queueTrack(command: String, track: Track) = unitCommand(buildJsonObject {
        put("command", command)
        put("track", json.encodeToJsonElement(track))
    })

    private fun unitCommand(command: JsonObject) {
        command(command)
    }

    private fun command(command: JsonObject): JsonElement {
        if (closed.value) throw PlayerException("Engine is closed", "closed")
        val raw = transport.command(command.toString())
        if (closed.value) throw PlayerException("Engine is closed", "closed")
        val response = json.parseToJsonElement(raw)
        if (response is JsonObject && "error" in response) {
            fun field(key: String) = response[key] as? JsonPrimitive
            throw PlayerException(
                field("error")?.contentOrNull ?: "Invalid native response",
                field("kind")?.contentOrNull,
                field("retry_after_seconds")?.longOrNull,
                field("vk_code")?.longOrNull,
            )
        }
        return response
    }

    private inline fun <reified T> decode(command: JsonObject): T = json.decodeFromJsonElement(command(command))

    fun signIn(session: Session) = unitCommand(buildJsonObject { put("command", "sign_in"); put("session", json.encodeToJsonElement(session)) })
    fun signOut() = unitCommand(buildJsonObject { put("command", "sign_out") })
    fun sessionState(): SessionState = decode(buildJsonObject { put("command", "session_state") })
    override fun library(offset: Int, count: Int): TrackPage = decode(buildJsonObject { put("command", "library"); put("offset", offset); put("count", count) })
    override fun search(query: String, offset: Int, count: Int): TrackPage = decode(buildJsonObject { put("command", "search"); put("query", query); put("offset", offset); put("count", count) })
    override fun catalogMixes(): List<MusicMix> = decode(buildJsonObject { put("command", "catalog_mixes") })
    override fun streamMix(id: String, options: String?, offset: Int): List<Track> = decode(buildJsonObject { put("command", "stream_mix"); put("mix_id", id); put("options", options); put("offset", offset) })
    override suspend fun playRadio(source: JsonObject, tracks: List<Track>, index: Int, nextOffset: Int?) = unitCommand(buildJsonObject { put("command", "play_radio"); put("source", source); putJsonArray("tracks") { tracks.forEach { add(json.encodeToJsonElement(Track.serializer(), it)) } }; put("index", index); put("next_offset", nextOffset) })
    override fun recommendations(): List<Track> = decode(buildJsonObject { put("command", "recommendations") })
    override fun newReleases(): List<Album> = decode(buildJsonObject { put("command", "new_releases") })
    override fun playlists(offset: Int, count: Int): CatalogPage<Playlist> =
        decode(paged("playlists", offset, count))
    override fun playlistTracks(playlist: Playlist, offset: Int, count: Int): TrackPage =
        decode(paged("playlist_tracks", offset, count) { put("playlist", json.encodeToJsonElement(Playlist.serializer(), playlist)) })
    override fun followedAlbums(offset: Int, count: Int): CatalogPage<Album> =
        decode(paged("followed_albums", offset, count))
    override fun searchAlbums(query: String, offset: Int, count: Int): CatalogPage<Album> =
        decode(paged("search_albums", offset, count) { put("query", query) })
    override fun albumTracks(album: Album, offset: Int, count: Int): AlbumTracks =
        decode(paged("album_tracks", offset, count) { put("album", json.encodeToJsonElement(Album.serializer(), album)) })
    override fun searchArtists(query: String, offset: Int, count: Int): List<Artist> =
        decode(paged("search_artists", offset, count) { put("query", query) })
    override fun artistTracks(id: String, offset: Int, count: Int): TrackPage =
        decode(paged("artist_tracks", offset, count) { put("id", id) })
    override fun artistAlbums(id: String, offset: Int, count: Int): ArtistAlbums =
        decode(paged("artist_albums", offset, count) { put("id", id) })
    override fun friends(offset: Int, count: Int): CatalogPage<Profile> =
        decode(paged("friends", offset, count))
    override fun friendTracks(id: Long, offset: Int, count: Int): TrackPage =
        decode(paged("friend_tracks", offset, count) { put("id", id) })
    override fun friendPlaylists(id: Long, offset: Int, count: Int): CatalogPage<Playlist> =
        decode(paged("friend_playlists", offset, count) { put("id", id) })
    override fun createPlaylist(title: String, description: String, hidden: Boolean): Playlist = decode(buildJsonObject {
        put("command", "create_playlist")
        put("title", title)
        put("description", description)
        put("hidden", hidden)
    })
    override fun editPlaylist(playlist: Playlist, title: String, description: String): Playlist = decode(buildJsonObject {
        put("command", "edit_playlist")
        put("playlist", json.encodeToJsonElement(Playlist.serializer(), playlist))
        put("title", title)
        put("description", description)
    })
    override fun deletePlaylist(playlist: Playlist) = unitCommand(buildJsonObject {
        put("command", "delete_playlist")
        put("playlist", json.encodeToJsonElement(Playlist.serializer(), playlist))
    })
    override fun addToPlaylist(playlist: Playlist, track: Track) = unitCommand(buildJsonObject {
        put("command", "add_to_playlist")
        put("playlist", json.encodeToJsonElement(Playlist.serializer(), playlist))
        put("track", json.encodeToJsonElement(Track.serializer(), track))
    })
    override fun removeFromPlaylist(playlist: Playlist, track: Track) = unitCommand(buildJsonObject {
        put("command", "remove_from_playlist")
        put("playlist", json.encodeToJsonElement(Playlist.serializer(), playlist))
        put("track", json.encodeToJsonElement(Track.serializer(), track))
    })
    override fun followAlbum(album: Album, follow: Boolean) = unitCommand(buildJsonObject {
        put("command", "follow_album")
        put("album", json.encodeToJsonElement(Album.serializer(), album))
        put("follow", follow)
    })
    override fun listeningHistory(): List<ListeningEntry> = decode(buildJsonObject {
        put("command", "listening_history")
    })
    override fun clearListeningHistory() = unitCommand(buildJsonObject {
        put("command", "clear_listening_history")
    })
    override fun listeningStats(scope: String, choice: String?): ListeningStats = decode(buildJsonObject {
        put("command", "listening_stats")
        put("scope", scope)
        put("choice", choice)
    })
    override fun resetListeningStats() = unitCommand(buildJsonObject {
        put("command", "reset_listening_stats")
    })
    override fun setUtcOffset(minutes: Int) = unitCommand(buildJsonObject {
        put("command", "set_utc_offset")
        put("minutes", minutes)
    })
    override fun removeListeningHistory(track: Track) = unitCommand(buildJsonObject {
        put("command", "remove_listening_history")
        put("track_id", track.key)
    })

    override fun monthPlays(): Map<String, Int> = decode(buildJsonObject { put("command", "month_plays") })
    override fun smartRules(): List<SmartRule> = decode(buildJsonObject { put("command", "smart_rules") })
    override fun saveSmartRules(rules: List<SmartRule>) = unitCommand(buildJsonObject {
        put("command", "save_smart_rules")
        putJsonArray("rules") { rules.forEach { add(json.encodeToJsonElement(SmartRule.serializer(), it)) } }
    })
    override fun taste(): TastePreferences = decode(buildJsonObject { put("command", "taste_preferences") })
    override fun setTaste(preferences: TastePreferences) = unitCommand(buildJsonObject {
        put("command", "set_taste")
        put("preferences", json.encodeToJsonElement(TastePreferences.serializer(), preferences))
    })

    private fun paged(command: String, offset: Int, count: Int, payload: JsonObjectBuilder.() -> Unit = {}) =
        buildJsonObject {
            put("command", command)
            put("offset", offset)
            put("count", count)
            payload()
        }

    override fun downloads(): List<OfflineTrack> = decode(buildJsonObject { put("command", "downloads") })
    override fun localAudio(): List<OfflineTrack> = decode(buildJsonObject { put("command", "local_audio") })
    override fun importLocalAudio(path: String, displayName: String): OfflineTrack = decode(buildJsonObject {
        put("command", "import_local_audio")
        put("path", path)
        put("name", displayName)
    })
    override fun editLocalAudioMetadata(trackId: String, labels: LocalAudioLabels): OfflineTrack {
        if (!isLocalTrackKey(trackId)) throw PlayerException("Можно изменить только локальный трек.", "invalid")
        labels.validationError()?.let { throw PlayerException(it, "invalid") }
        val clean = labels.trimmed()
        return decode<OfflineTrack>(buildJsonObject {
            put("command", "edit_local_audio_metadata")
            put("track_id", trackId)
            put("title", clean.title)
            put("artist", clean.artist)
            put("album", clean.album.ifEmpty { null })
        }).also {
            if (it.track.key != trackId) throw PlayerException("Ответ не соответствует выбранному треку.", "format")
        }
    }
    override fun downloadDetails(trackId: String): DownloadDetails? = decode(buildJsonObject {
        put("command", "download_details")
        put("track_id", trackId)
    })
    override fun download(track: Track): OfflineTrack = decode(buildJsonObject { put("command", "download"); put("track", json.encodeToJsonElement(track)) })
    override fun removeDownload(trackId: String): Boolean = decode(buildJsonObject { put("command", "remove_download"); put("track_id", trackId) })
    override fun lyrics(track: Track): Lyrics? = decode(buildJsonObject { put("command", "lyrics"); put("track", json.encodeToJsonElement(track)) })
    override fun lyricsVersions(track: Track): List<Lyrics> = decode(lyricsCommand("lyrics_versions", track))
    override fun personalLyrics(track: Track): PersonalLyrics = decode(lyricsCommand("personal_lyrics", track))
    override fun setLyricsOffset(track: Track, offset: Double) =
        unitCommand(lyricsCommand("set_lyrics_offset", track) { put("offset", offset) })
    override fun saveLyricsVersion(track: Track, lyrics: Lyrics) = unitCommand(lyricsCommand("save_lyrics_version", track) {
        put("lyrics", json.encodeToJsonElement(Lyrics.serializer(), lyrics))
    })
    override fun importLyrics(track: Track, raw: String) = unitCommand(lyricsCommand("import_lyrics", track) { put("raw", raw) })
    override fun resetPersonalLyrics(track: Track) = unitCommand(lyricsCommand("reset_personal_lyrics", track))

    private fun lyricsCommand(command: String, track: Track, payload: JsonObjectBuilder.() -> Unit = {}) = buildJsonObject {
        put("command", command)
        put("track", json.encodeToJsonElement(Track.serializer(), track))
        payload()
    }

    override fun addToLibrary(track: Track): Track = decode(buildJsonObject { put("command", "add_to_library"); put("track", json.encodeToJsonElement(track)) })
    override fun removeFromLibrary(track: Track) = unitCommand(buildJsonObject { put("command", "remove_from_library"); put("track", json.encodeToJsonElement(track)) })
    override fun setShuffle(on: Boolean) = unitCommand(buildJsonObject { put("command", "set_shuffle"); put("on", on) })
    override fun setRepeat(repeat: String) = unitCommand(buildJsonObject { put("command", "set_repeat"); put("repeat", repeat) })
    override fun equalizer(): List<Float>? = decode(buildJsonObject { put("command", "equalizer") })
    override fun setEqualizer(gains: List<Float>?) = unitCommand(buildJsonObject {
        put("command", "set_equalizer")
        if (gains != null) putJsonArray("gains") { gains.forEach { add(JsonPrimitive(it)) } }
    })
    override fun sleepTimer(): SleepTimer = decode(buildJsonObject { put("command", "sleep_timer") })
    override fun setSleepTimer(seconds: Long?, endOfTrack: Boolean) = unitCommand(buildJsonObject {
        put("command", "set_sleep_timer")
        put("seconds", seconds)
        put("end_of_track", endOfTrack)
    })
    override fun setVisualizer(on: Boolean) = unitCommand(buildJsonObject {
        put("command", "set_visualizer")
        put("on", on)
    })
    override fun audioPreferences(): AudioPreferences = decode(buildJsonObject { put("command", "audio_preferences") })
    override fun soundPresets(): List<SoundPreset> = decode(buildJsonObject { put("command", "sound_presets") })
    override fun saveSoundPreset(name: String) = unitCommand(buildJsonObject { put("command", "save_sound_preset"); put("name", name) })
    override fun applySoundPreset(id: Long) = unitCommand(buildJsonObject { put("command", "apply_sound_preset"); put("id", id) })
    override fun renameSoundPreset(id: Long, name: String) = unitCommand(buildJsonObject { put("command", "rename_sound_preset"); put("id", id); put("name", name) })
    override fun deleteSoundPreset(id: Long) = unitCommand(buildJsonObject { put("command", "delete_sound_preset"); put("id", id) })
    override fun exportSoundPreset(id: Long): String = decode(buildJsonObject { put("command", "export_sound_preset"); put("id", id) })
    override fun importSoundPreset(document: String) = unitCommand(buildJsonObject { put("command", "import_sound_preset"); put("document", document) })
    override fun setTransitions(prefetch: Boolean, gapless: Boolean, crossfadeSeconds: Double) = unitCommand(buildJsonObject {
        put("command", "set_transitions")
        put("prefetch", prefetch)
        put("gapless", gapless)
        put("crossfade_seconds", crossfadeSeconds)
    })
    override fun setNormalization(on: Boolean) = unitCommand(buildJsonObject {
        put("command", "set_normalization")
        put("on", on)
    })
    override fun setPlaybackPreferences(highQuality: Boolean?, advanceOnError: Boolean?) = unitCommand(buildJsonObject {
        put("command", "set_playback_preferences")
        put("high_quality", highQuality)
        put("advance_on_error", advanceOnError)
    })
    override fun setAudioProcessing(settings: AudioProcessing) = unitCommand(buildJsonObject {
        put("command", "set_audio_processing")
        put("settings", json.encodeToJsonElement(AudioProcessing.serializer(), settings))
    })
    override fun outputDevices(): List<String> = decode(buildJsonObject { put("command", "output_devices") })
    override fun setOutputDevice(name: String?) = unitCommand(buildJsonObject { put("command", "set_output_device"); put("name", name) })

    private val closed = MutableStateFlow(false)
    private val eventScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    // Register the first collector before polling. The Android service and UI see the same
    // stream; when neither is listening there is no busy poll or new-event loss in Kotlin.
    private val eventStream = flow {
        var backoff = 25L
        while (currentCoroutineContext().isActive && !closed.value) {
            val item = try {
                transport.poll().also { backoff = 25L }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                delay(backoff)
                backoff = (backoff * 2).coerceAtMost(1_000L)
                continue
            }
            if (item == null) delay(25) else emit(item)
        }
    }.buffer(0).shareIn(eventScope, SharingStarted.WhileSubscribed(), replay = 0)

    override fun events(): Flow<String> = channelFlow {
        if (closed.value) return@channelFlow
        // A shared flow never completes on its own. Wake waiting service/UI collectors
        // when close() cancels the native poller, including when it has no pending event.
        val relay = launch(start = CoroutineStart.UNDISPATCHED) { eventStream.collect { send(it) } }
        try {
            closed.first { it }
        } finally {
            relay.cancel()
        }
    }.buffer(0)

    override fun close() {
        if (closed.compareAndSet(false, true)) {
            eventScope.cancel()
            transport.free()
        }
    }
}

class PlayerException(
    message: String,
    val kind: String? = null,
    val retryAfterSeconds: Long? = null,
    val vkCode: Long? = null,
) : IllegalStateException(message)
