package com.dec.privatemusic.player

/** Immutable snapshot: a failed append retains the previous items and cursor for retry. */
data class CatalogPageState<T>(
    val items: List<T> = emptyList(),
    val nextOffset: Int? = 0,
    val total: Int = 0,
    val initialized: Boolean = false,
    val loading: Boolean = false,
    val error: String? = null,
    val query: String = "",
    internal val generation: Long = 0,
) {
    val complete: Boolean get() = initialized && nextOffset == null && error == null

    internal fun append(page: CatalogPage<T>, requested: Int, key: (T) -> Any?): CatalogPageState<T> {
        val unique = (items + page.items).distinctBy(key)
        // The VK engine filters unplayable/invalid entries; items may be empty even while the raw cursor advances.
        // Never derive the next offset from our deduplicated item count.
        val next = page.next_offset
        val invalid = next != null && next <= requested
        return copy(
            items = unique,
            nextOffset = if (invalid) requested else next,
            total = page.total.coerceAtLeast(unique.size),
            initialized = true,
            loading = false,
            error = if (invalid) "Сервис вернул некорректную страницу. Повторите загрузку." else null,
        )
    }

    internal fun failed(failure: Exception) = copy(
        loading = false,
        error = failure.message?.takeIf(String::isNotBlank) ?: "Не удалось получить данные.",
    )
}

data class CatalogLoadState<T>(
    val value: T,
    val initialized: Boolean = false,
    val loading: Boolean = false,
    val error: String? = null,
    internal val generation: Long = 0,
)

enum class CollectionTrackSort(val label: String) {
    Original("По порядку"), Title("По названию"), Artist("По исполнителю"), Duration("По длительности"),
}

private val queryWhitespace = Regex("\\s+")

/** All tokens must match. Sorting is stable for equal keys and doesn't mutate source order. */
internal fun visibleCollectionTracks(
    tracks: List<Track>, query: String, sort: CollectionTrackSort,
): List<Track> {
    val tokens = query.trim().split(queryWhitespace).filter(String::isNotEmpty)
    val filtered = if (tokens.isEmpty()) tracks else tracks.filter { track ->
        val text = listOf(track.title, track.artist, track.album_title.orEmpty()).joinToString(" ")
        tokens.all { text.contains(it, ignoreCase = true) }
    }
    return when (sort) {
        CollectionTrackSort.Original -> filtered
        CollectionTrackSort.Title -> filtered.sortedBy { it.title.trim().lowercase() }
        CollectionTrackSort.Artist -> filtered.sortedBy { it.artist.trim().lowercase() }
        CollectionTrackSort.Duration -> filtered.sortedBy { it.duration.coerceAtLeast(0) }
    }
}

internal fun TrackPage.catalogPage() = CatalogPage(items, total, next_offset)

/** A single playback operation in visible order; hidden and obsolete selections never leak in. */
internal fun selectedCollectionTracks(visible: List<Track>, selected: Set<String>) =
    visible.filter { it.key in selected }.distinctBy(Track::key)

/** Local availability is an explicit filter over the loaded VK library, not
 * a replacement from unrelated recommendations. Null means no offline filter. */
internal fun visibleLibraryTracks(tracks: List<Track>, query: String, sort: CollectionTrackSort, downloadedKeys: Set<String>?): List<Track> =
    visibleCollectionTracks(if (downloadedKeys == null) tracks else tracks.filter { it.key in downloadedKeys }, query, sort)
