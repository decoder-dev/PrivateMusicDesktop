package com.dec.privatemusic.player

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.test.runTest
import kotlin.test.*

class CatalogPagingTest {
    private val a = Track(1, 7, "Север", "Тест", "Море", duration = 180)
    private val b = Track(2, 7, "Ночь", "Тест", "Море", duration = 120)
    private val c = Track(1, 9, "Берег", "Другой", duration = 120)
    private fun vm(api: CatalogApi) = CatalogViewModel(api, CoroutineScope(SupervisorJob() + Dispatchers.Unconfined))

    @Test fun wholeLibraryFilterUsesOnlyLoadedAndAvailableIdentitiesInVisibleOrder() {
        val source = listOf(a, b, c)
        assertEquals(listOf(b, a), visibleLibraryTracks(source, "море", CollectionTrackSort.Duration, setOf(a.key, b.key)))
        assertEquals(listOf(c), visibleLibraryTracks(source, "", CollectionTrackSort.Original, setOf(c.key, "missing_9")))
        assertTrue(visibleLibraryTracks(source, "Море", CollectionTrackSort.Title, setOf(c.key)).isEmpty())
        assertEquals(source, visibleLibraryTracks(source, "", CollectionTrackSort.Original, null))
    }

    @Test fun filteredPagesAdvanceByRawServerOffsetNotKeptTrackCount() {
        val calls = mutableListOf<Int>()
        val api = object : CatalogApi by DemoCatalogApi() {
            override fun library(offset: Int, count: Int): TrackPage {
                calls += offset
                return when (offset) {
                    0 -> TrackPage(listOf(a), 23, 10)
                    10 -> TrackPage(emptyList(), 23, 20)
                    20 -> TrackPage(listOf(a.copy(title = "Duplicate"), b, c), 23)
                    else -> error("bad offset $offset")
                }
            }
        }
        val model = vm(api)
        try {
            model.refreshLibrary()
            assertFalse(model.libraryState.value.complete)
            model.loadAllLibrary()
            assertEquals(listOf(0, 10, 20), calls)
            assertEquals(listOf(a, b, c), model.libraryState.value.items)
            assertTrue(model.libraryState.value.complete)
            model.loadMoreLibrary()
            assertEquals(3, calls.size)
        } finally { model.close() }
    }

    @Test fun invalidCursorIsRetryableAndNeverTurnsIntoACompleteResult() {
        var request = 0
        val api = object : CatalogApi by DemoCatalogApi() {
            override fun search(query: String, offset: Int, count: Int): TrackPage = when (++request) {
                1 -> TrackPage(listOf(a), 3, 5)
                2 -> TrackPage(listOf(b), 3, 5)
                else -> TrackPage(listOf(b, c), 3)
            }
        }
        val model = vm(api)
        try {
            model.search("abc"); model.loadMoreSearch()
            val failed = model.searchState.value
            assertEquals(5, failed.nextOffset); assertNotNull(failed.error); assertFalse(failed.complete)
            model.loadMoreSearch()
            assertEquals(listOf(a, b, c), model.searchState.value.items)
            assertTrue(model.searchState.value.complete)
        } finally { model.close() }
    }

    @Test fun searchAppendFailureKeepsVerifiedRowsAndCursorThenRetriesOnlyTheFailedPage() {
        val offsets = mutableListOf<Int>()
        val api = object : CatalogApi by DemoCatalogApi() {
            override fun search(query: String, offset: Int, count: Int): TrackPage {
                offsets += offset
                if (offsets.size == 2) throw PlayerException("offline")
                return if (offset == 0) TrackPage(listOf(a), 2, 1) else TrackPage(listOf(b), 2)
            }
        }
        val model = vm(api)
        try {
            model.search("  Тест  "); model.loadMoreSearch()
            assertEquals("Тест", model.searchState.value.query)
            assertEquals(listOf(a), model.searchState.value.items)
            assertEquals("offline", model.searchState.value.error)
            assertEquals(1, model.searchState.value.nextOffset)
            model.loadMoreSearch()
            assertEquals(listOf(0, 1, 1), offsets); assertEquals(listOf(a, b), model.searchState.value.items)
        } finally { model.close() }
    }

    @Test fun previousQueryCannotPublishEvenIfBlockingCallFinishesAfterReplacement() {
        lateinit var model: CatalogViewModel
        val api = object : CatalogApi by DemoCatalogApi() {
            override fun search(query: String, offset: Int, count: Int): TrackPage {
                if (query == "first") { model.search("next"); return TrackPage(listOf(a), 1) }
                return TrackPage(listOf(b), 1)
            }
        }
        model = vm(api)
        try {
            model.search("first")
            assertEquals("next", model.searchState.value.query)
            assertEquals(listOf(b), model.searchState.value.items)
            assertFalse(model.searchState.value.loading)
        } finally { model.close() }
    }

    @Test fun favoriteScansLaterPagesBeforeRemovingTheExistingTrack() {
        val requests = mutableListOf<Int>()
        val removed = mutableListOf<String>()
        val api = object : CatalogApi by DemoCatalogApi() {
            override fun library(offset: Int, count: Int): TrackPage {
                requests += offset
                return if (offset == 0) TrackPage(listOf(a), 2, 11) else TrackPage(listOf(b), 2)
            }
            override fun removeFromLibrary(track: Track) { removed += track.key }
            override fun addToLibrary(track: Track): Track = error("Would duplicate a favorite")
        }
        val model = vm(api)
        try {
            model.refreshLibrary(); model.toggleFavorite(b)
            assertEquals(listOf(0, 11), requests); assertEquals(listOf(b.key), removed)
            assertEquals(listOf(a), model.libraryState.value.items)
        } finally { model.close() }
    }

    @Test fun lostWriteResponseRequiresRefreshInsteadOfBlindReplay() {
        var serverLibrary = listOf(a)
        var adds = 0
        var deletes = 0
        val api = object : CatalogApi by DemoCatalogApi() {
            override fun library(offset: Int, count: Int) = TrackPage(serverLibrary, serverLibrary.size)
            override fun addToLibrary(track: Track): Track {
                adds++
                // The service applied the write but its acknowledgement was lost.
                serverLibrary = listOf(b)
                throw PlayerException("offline")
            }
            override fun removeFromLibrary(track: Track) { deletes++ }
        }
        val model = vm(api)
        try {
            model.refreshLibrary(); model.toggleFavorite(b)
            assertFalse(model.libraryState.value.initialized)
            assertNotNull(model.libraryState.value.error)
            model.toggleFavorite(b)
            assertEquals(1, adds); assertEquals(0, deletes)
            // Even a retry through Load more replaces previously displayed, unconfirmed rows.
            model.loadMoreLibrary()
            assertEquals(listOf(b), model.libraryState.value.items)
            model.toggleFavorite(b)
            assertEquals(1, adds); assertEquals(1, deletes)
        } finally { model.close() }
    }

    @Test fun boundedLibraryScanDoesNotOverwriteFamiliarTracksOrMutateUnconfirmedMembership() {
        var reads = 0
        var writes = 0
        val api = object : CatalogApi by DemoCatalogApi() {
            override fun library(offset: Int, count: Int): TrackPage {
                reads++
                return TrackPage(emptyList(), 2000, offset + 1)
            }
            override fun setTaste(preferences: TastePreferences) { writes++ }
            override fun addToLibrary(track: Track): Track { writes++; return track }
        }
        val model = vm(api)
        try {
            model.refreshLibrary(); model.toggleFavorite(c)
            assertEquals(101, reads); assertEquals(0, writes)
            assertEquals(101, model.libraryState.value.nextOffset); assertFalse(model.libraryState.value.complete)
            assertNotNull(model.error.value)
        } finally { model.close() }
    }

    @Test fun eachShelfOwnsItsFailureAndAnEmptySuccessIsDistinctFromInitialState() {
        var offline = true
        val api = object : CatalogApi by DemoCatalogApi() {
            override fun recommendations(): List<Track> = if (offline) throw PlayerException("network") else emptyList()
        }
        val model = vm(api)
        try {
            assertFalse(model.recommendationsState.value.initialized)
            model.refreshRecommendations()
            assertEquals("network", model.recommendationsState.value.error)
            model.search("ab"); assertNull(model.searchState.value.error)
            offline = false; model.refreshRecommendations()
            assertTrue(model.recommendationsState.value.initialized)
            assertNull(model.recommendationsState.value.error); assertEquals(emptyList(), model.recommendationsState.value.value)
        } finally { model.close() }
    }

    @Test fun visibleSortFilterAndSelectedPlaybackAreStableByOwnerAndTrack() {
        val all = listOf(a, c, b)
        assertEquals(listOf(b,a), visibleCollectionTracks(all, "море ТЕСТ", CollectionTrackSort.Title))
        assertEquals(listOf(c,b,a), visibleCollectionTracks(all, "", CollectionTrackSort.Duration))
        assertEquals(listOf(c,b), selectedCollectionTracks(listOf(c,b,a), setOf(b.key,c.key,"absent")))
        assertEquals(listOf(a,c,b), all)
    }

    @Test fun smartPlaylistIncludesTracksAfterAnEmptyAdvancingPageAndUsesLatestHistoryTimestamp() = runTest {
        val api = object : CatalogApi by DemoCatalogApi() {
            override fun library(offset: Int, count: Int) = if (offset == 0) TrackPage(emptyList(), 2, 12) else TrackPage(listOf(a,b), 2)
            override fun listeningHistory() = listOf(ListeningEntry(a, 190000), ListeningEntry(a, 200))
        }
        val result = loadSmartPlaylist(api, SmartRule("one","forgotten","forgotten",days=1)) { 200000 }
        assertEquals(listOf(b), result)
    }

    @Test fun smartPlaylistNeverClaimsCompleteForAStalledCursor() = runTest {
        val api = object : CatalogApi by DemoCatalogApi() {
            override fun library(offset: Int, count: Int) = TrackPage(emptyList(), 50, offset)
        }
        assertFailsWith<PlayerException> { loadSmartPlaylist(api, SmartRule("one","recent","recent")) }
    }
}
