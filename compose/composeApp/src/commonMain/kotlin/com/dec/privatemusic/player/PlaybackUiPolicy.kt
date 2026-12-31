package com.dec.privatemusic.player

/** These are the states for which Controller.toggle actually requests a pause. */
internal val PlayerState.togglePauses: Boolean
    get() = status == "playing" || status == "loading" || status == "buffering"

internal val PlayerState.supportsLongFormSkip: Boolean
    get() = track?.owner_id == 0L && duration.isFinite() && duration >= 600.0

/** A supplied shuffle order must describe every slot exactly once. Duplicate track IDs are valid slots. */
internal fun QueueEvent.hasUsableOrder(): Boolean {
    if (current != null && current !in tracks.indices) return false
    if (order.isEmpty()) return true
    if (order.size != tracks.size) return false
    val seen = BooleanArray(tracks.size)
    for (index in order) {
        if (index !in tracks.indices || seen[index]) return false
        seen[index] = true
    }
    return true
}

internal fun QueueEvent.stillMatches(other: QueueEvent): Boolean =
    hasUsableOrder() && other.hasUsableOrder() && current == other.current &&
        tracks.size == other.tracks.size && playbackIndices == other.playbackIndices &&
        tracks.indices.all { i -> tracks[i].key == other.tracks[i].key }

internal data class PlaybackSessionKey(val generation: Long, val signedIn: Boolean, val account: Long?)
internal fun SessionState.playbackKey() = PlaybackSessionKey(generation, signed_in, profile?.id)

/** Scope + request identity prevent a late history read from replacing the current screen. */
internal class QueueHistoryPage(
    val scope: PlaybackSessionKey?,
    val loading: Boolean = false,
    val entries: List<QueueHistoryItem> = emptyList(),
    val error: String? = null,
)
