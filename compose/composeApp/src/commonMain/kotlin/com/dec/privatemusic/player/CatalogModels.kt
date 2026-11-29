package com.dec.privatemusic.player

import kotlinx.serialization.Serializable

interface CatalogApi {
    val isDemo: Boolean get() = false
    fun library(offset: Int = 0, count: Int = 200): TrackPage
    fun search(query: String, offset: Int = 0, count: Int = 100): TrackPage
    fun catalogMixes(): List<MusicMix>
    fun streamMix(id: String, options: String? = null, offset: Int = 0): List<Track>
    fun recommendations(): List<Track>
    fun newReleases(): List<Album>
    fun playlists(offset: Int = 0, count: Int = 50): CatalogPage<Playlist>
    fun playlistTracks(playlist: Playlist, offset: Int = 0, count: Int = 100): TrackPage
    fun createPlaylist(title: String, description: String, hidden: Boolean): Playlist
    fun editPlaylist(playlist: Playlist, title: String, description: String): Playlist
    fun deletePlaylist(playlist: Playlist)
    fun addToPlaylist(playlist: Playlist, track: Track)
    fun removeFromPlaylist(playlist: Playlist, track: Track)
    fun followedAlbums(offset: Int = 0, count: Int = 50): CatalogPage<Album>
    fun searchAlbums(query: String, offset: Int = 0, count: Int = 50): CatalogPage<Album>
    fun albumTracks(album: Album, offset: Int = 0, count: Int = 100): AlbumTracks
    fun followAlbum(album: Album, follow: Boolean)
    fun searchArtists(query: String, offset: Int = 0, count: Int = 50): List<Artist>
    fun artistTracks(id: String, offset: Int = 0, count: Int = 100): TrackPage
    fun artistAlbums(id: String, offset: Int = 0, count: Int = 50): ArtistAlbums
    fun friends(offset: Int = 0, count: Int = 50): CatalogPage<Profile>
    fun friendTracks(id: Long, offset: Int = 0, count: Int = 100): TrackPage
    fun friendPlaylists(id: Long, offset: Int = 0, count: Int = 50): CatalogPage<Playlist>
    fun listeningHistory(): List<ListeningEntry>
    fun removeListeningHistory(track: Track)
    fun clearListeningHistory()
    fun listeningStats(scope: String, choice: String? = null): ListeningStats
    fun resetListeningStats()
    fun setUtcOffset(minutes: Int)
    fun monthPlays(): Map<String, Int>
    fun smartRules(): List<SmartRule>
    fun saveSmartRules(rules: List<SmartRule>)
    fun taste(): TastePreferences
    fun setTaste(preferences: TastePreferences)
    fun downloads(): List<OfflineTrack>
    fun localAudio(): List<OfflineTrack>
    fun importLocalAudio(path: String, displayName: String): OfflineTrack
    fun download(track: Track): OfflineTrack
    fun removeDownload(trackId: String): Boolean
    fun lyrics(track: Track): Lyrics?
    fun lyricsVersions(track: Track): List<Lyrics>
    fun personalLyrics(track: Track): PersonalLyrics
    fun setLyricsOffset(track: Track, offset: Double)
    fun saveLyricsVersion(track: Track, lyrics: Lyrics)
    fun importLyrics(track: Track, raw: String)
    fun resetPersonalLyrics(track: Track)
    fun addToLibrary(track: Track): Track
    fun removeFromLibrary(track: Track)
}

@Serializable
data class Session(
    val access_token: String,
    val user_id: Long? = null,
    val expires_at: Long? = null,
    val api_user_agent: String,
    val refresh_cookie: String,
    val web_user_agent: String,
)

@Serializable
data class Profile(
    val id: Long? = null,
    val first_name: String = "",
    val last_name: String = "",
    val photo_url: String? = null,
)

@Serializable
data class SessionState(
    val signed_in: Boolean = false,
    val profile: Profile? = null,
    val persistent: Boolean = true,
)

@Serializable
data class MusicMix(
    val id: String,
    val title: String,
    val subtitle: String = "",
    val artwork_url: String? = null,
    val section_title: String? = null,
    val options: String? = null,
)

@Serializable
data class TrackPage(
    val items: List<Track> = emptyList(),
    val total: Int = 0,
    val next_offset: Int? = null,
)

@Serializable
data class OfflineTrack(
    val track: Track,
    val file: String,
    val bytes: Long,
    val added: Long,
)

@Serializable
data class ArtistRef(
    val id: String,
    val name: String,
)

@Serializable
data class CatalogPage<T>(val items: List<T> = emptyList(), val total: Int = 0, val next_offset: Int? = null)

@Serializable
data class Playlist(
    val playlist_id: Long,
    val owner_id: Long,
    val title: String,
    val description: String? = null,
    val count: Int = 0,
    val artwork_url: String? = null,
    val access_key: String? = null,
) {
    val key: String get() = "${owner_id}_$playlist_id"
}

@Serializable
data class Artist(val id: String, val name: String, val photo_url: String? = null)

@Serializable
data class AlbumTracks(val album: Album, val tracks: TrackPage)

@Serializable
data class ArtistAlbums(val albums: CatalogPage<Album> = CatalogPage())

@Serializable
data class SmartRule(val id: String, val title: String, val kind: String, val days: Int = 30, val limit: Int = 100)

val standardSmartRules = listOf(
    SmartRule("forgotten", "Давно не слушал", "forgotten", limit = 200),
    SmartRule("recent", "Недавно добавлено", "recent"),
    SmartRule("month", "Любимые за месяц", "month"),
    SmartRule("offline", "Скачанное избранное", "offline", limit = 1000),
)

@Serializable
data class TastePreferences(
    val tracks: List<String> = emptyList(),
    val artists: List<String> = emptyList(),
    val less: List<String> = emptyList(),
    val familiar: List<String> = emptyList(),
    val novelty: Int = 50,
)

@Serializable
data class ListeningEntry(val track: Track, val played_at: Long)

@Serializable
data class ListeningStats(val summary: ListeningSummary, val months: List<String> = emptyList(), val years: List<Int> = emptyList())

@Serializable
data class ListeningSummary(
    val total_seconds: Double = 0.0,
    val plays: Int = 0,
    val active_days: Int = 0,
    val top_artists: List<ListeningRank> = emptyList(),
    val top_tracks: List<ListeningRank> = emptyList(),
    val hour_seconds: List<Double> = emptyList(),
    val peak_hour: Int? = null,
    val favourite_weekday: Int? = null,
    val busiest_day: ListeningDay? = null,
    val is_empty: Boolean = true,
)

@Serializable
data class ListeningRank(val id: String, val title: String, val subtitle: String? = null, val plays: Int, val seconds: Double)

@Serializable
data class ListeningDay(val key: String, val seconds: Double)

@Serializable
data class Album(
    val album_id: Long,
    val owner_id: Long,
    val title: String,
    val description: String? = null,
    val count: Int = 0,
    val artwork_url: String? = null,
    val access_key: String? = null,
    val artists: List<ArtistRef> = emptyList(),
    val year: Int? = null,
    val is_followed: Boolean = false,
    val follow_hash: String? = null,
)

@Serializable
data class PersonalLyrics(val lyrics: Lyrics? = null, val offset: Double = 0.0)

@Serializable
data class LyricsLine(
    val time: Double,
    val text: String,
)

@Serializable
data class Lyrics(
    val source: String,
    val text: String,
    val lines: List<LyricsLine> = emptyList(),
)
