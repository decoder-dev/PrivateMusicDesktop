package com.dec.privatemusic.player

import kotlinx.coroutines.flow.Flow
import kotlinx.serialization.json.JsonObject

interface PlayerApi {
    suspend fun state(): PlayerState
    suspend fun playTracks(tracks: List<Track>, index: Int)
    suspend fun toggle()
    suspend fun next()
    suspend fun previous()
    suspend fun seek(seconds: Double)
    suspend fun setVolume(volume: Float)
    suspend fun jump(index: Int)
    suspend fun queueSnapshot(): QueueEvent
    fun queueHistory(): List<QueueHistoryItem>
    fun restoreQueue(id: String)
    suspend fun playNext(track: Track)
    suspend fun playLast(track: Track)
    suspend fun moveUpcoming(from: Int, to: Int)
    suspend fun removeFromQueue(index: Int)
    suspend fun clearUpcoming()
    fun setShuffle(on: Boolean)
    fun setRepeat(repeat: String)
    fun equalizer(): List<Float>?
    fun setEqualizer(gains: List<Float>?)
    fun sleepTimer(): SleepTimer
    fun setSleepTimer(seconds: Long?, endOfTrack: Boolean)
    fun setVisualizer(on: Boolean)
    fun audioPreferences(): AudioPreferences
    fun soundPresets(): List<SoundPreset>
    fun saveSoundPreset(name: String)
    fun applySoundPreset(id: Long)
    fun renameSoundPreset(id: Long, name: String)
    fun deleteSoundPreset(id: Long)
    fun exportSoundPreset(id: Long): String
    fun importSoundPreset(document: String)
    fun setTransitions(prefetch: Boolean, gapless: Boolean, crossfadeSeconds: Double)
    fun setNormalization(on: Boolean)
    fun setPlaybackPreferences(highQuality: Boolean? = null, advanceOnError: Boolean? = null)
    fun setAudioProcessing(settings: AudioProcessing)
    fun outputDevices(): List<String>
    fun setOutputDevice(name: String?)
    suspend fun playRadio(source: JsonObject, tracks: List<Track>, index: Int, nextOffset: Int?)
    fun events(): Flow<String>
    fun close() {}
}

expect fun platformPlayerApi(): PlayerApi
expect fun platformSignIn(session: Session)
expect fun platformSignOut()
expect fun platformSessionState(): SessionState
expect fun platformCatalogApi(): CatalogApi
internal expect val desktopOutputSelection: Boolean
internal expect fun formatQueueHistoryDate(savedAt: Long): String
internal expect fun platformUtcOffset(): Int
