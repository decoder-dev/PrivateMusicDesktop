package com.dec.privatemusic.player

import kotlin.time.Clock
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal suspend fun loadSmartPlaylist(
    api: CatalogApi, rule: SmartRule, now: () -> Long = { Clock.System.now().epochSeconds },
): List<Track> {
    val library = LinkedHashMap<String, Track>()
    var offset: Int? = 0
    var pages = 0
    while (offset != null) {
        if (++pages > 200) throw PlayerException("Медиатека слишком велика для полного расчёта подборки.")
        val requested = offset
        val page = withContext(Dispatchers.Default) { api.library(requested) }
        page.items.forEach { track -> library.getOrPut(track.key) { track } }
        if (rule.kind == "recent" && library.size >= rule.limit) break
        offset = page.next_offset
        if (offset != null && offset <= requested) throw PlayerException("Сервис не продвинул страницу медиатеки.")
    }
    return withContext(Dispatchers.Default) {
        val tracks = library.values.toList()
        when (rule.kind) {
            "offline" -> {
                val downloaded = api.downloads().mapTo(HashSet()) { it.track.key }
                tracks.filter { it.key in downloaded }
            }
            "month" -> {
                val plays = api.monthPlays()
                tracks.filter { (plays[it.key] ?: 0) > 0 }.sortedByDescending { plays[it.key] ?: 0 }
            }
            "forgotten" -> {
                // History may contain repeated plays; use the last actual play, not the last row in the response.
                val history = mutableMapOf<String, Long>()
                for (entry in api.listeningHistory()) {
                    history[entry.track.key] = maxOf(history[entry.track.key] ?: Long.MIN_VALUE, entry.played_at)
                }
                val since = now() - rule.days * 86_400L
                tracks.filter { (history[it.key] ?: 0) < since }.sortedBy { history[it.key] ?: 0 }
            }
            else -> tracks
        }.take(rule.limit)
    }
}
