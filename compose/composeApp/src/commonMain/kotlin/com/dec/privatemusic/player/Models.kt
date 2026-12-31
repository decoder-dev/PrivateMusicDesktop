package com.dec.privatemusic.player

import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.Serializable

fun JsonObject.isPlayerStateEvent(): Boolean =
    this["type"] == JsonPrimitive("state") || ("type" !in this && "status" in this)

@Serializable
data class Track(
    val track_id: Long,
    val owner_id: Long,
    val title: String,
    val artist: String,
    val album_title: String? = null,
    val duration: Int,
    val stream_url: String? = null,
    val artwork_url: String? = null,
    val access_key: String? = null,
    val lyrics_id: Long? = null,
    val is_hq: Boolean = false,
    val track_code: String? = null,
    val artists: List<JsonElement> = emptyList(),
    val album: JsonElement? = null,
) {
    val key: String get() = "${owner_id}_$track_id"
}

@Serializable
data class PlayerState(
    val status: String = "idle",
    val track: Track? = null,
    val position: Double = 0.0,
    val duration: Double = 0.0,
    val volume: Float = 1.0f,
    val shuffle: Boolean = false,
    val repeat: String = "off",
    val queue_index: Int? = null,
    val queue_len: Int = 0,
    val can_next: Boolean = false,
    val radio: String? = null,
    val radio_context: JsonElement? = null,
)

@Serializable
data class QueueEvent(
    val tracks: List<Track> = emptyList(),
    val current: Int? = null,
    val order: List<Int> = emptyList(),
) {
    val playbackIndices: List<Int> get() = order.ifEmpty { tracks.indices.toList() }
    val currentPosition: Int get() = playbackIndices.indexOf(current ?: -1)
}

@Serializable
data class SleepTimer(
    val remaining: Long? = null,
    val end_of_track: Boolean = false,
) {
    val active: Boolean get() = remaining != null || end_of_track
}

@Serializable
data class AudioProcessing(
    val preamp: Float = 0f,
    val compression: Boolean = false,
    val spatial: Boolean = false,
    val spatialIntensity: Float = 0.35f,
)

@Serializable
data class AudioPreferences(
    val prefetch: Boolean = true,
    val gapless: Boolean = true,
    val crossfade_seconds: Double = 0.0,
    val normalization: Boolean = false,
    val high_quality: Boolean = true,
    val advance_on_error: Boolean = true,
    val processing: AudioProcessing = AudioProcessing(),
    val output_device: String? = null,
)

/** Portable sonic controls only; no output route, account or network options. */
@Serializable
data class SoundPresetSettings(
    val normalization: Boolean,
    val processing: AudioProcessing,
    val equalizer: List<Float>?,
) {
    internal fun valid() = processing.preamp.isFinite() && processing.preamp in -12f..6f &&
        processing.spatialIntensity.isFinite() && processing.spatialIntensity in 0f..1f &&
        (equalizer == null || equalizer.size == 10 && equalizer.all { it.isFinite() && it in -12f..12f })
}

@Serializable
data class SoundPreset(val id: Long, val name: String, val settings: SoundPresetSettings)

@Serializable
internal data class PortableSoundPreset(val format: String, val version: Int, val name: String, val settings: SoundPresetSettings)

internal data class SoundPresetPage(val items: List<SoundPreset> = emptyList(), val loaded: Boolean = false, val error: String? = null)

@Serializable
data class QueueHistoryItem(
    val id: String,
    val saved_at: Long,
    val title: String,
    val artist: String,
    val count: Int,
    val position: Double,
)

val demoTracks = listOf(
    Track(101, 1, "Reise, Reise", "Rammstein", duration = 250),
    Track(102, 1, "Engel", "Rammstein", duration = 264),
    Track(103, 1, "The Cycle of Songs", "Sabaton", duration = 339),
    Track(104, 1, "Nightside of Siberia", "Powerwolf", duration = 233),
    Track(105, 1, "My Demons", "STARSET", duration = 288),
)
