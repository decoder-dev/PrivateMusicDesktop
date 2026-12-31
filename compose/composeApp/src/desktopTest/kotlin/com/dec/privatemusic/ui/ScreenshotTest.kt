package com.dec.privatemusic.ui

import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.padding
import androidx.compose.ui.unit.dp
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.PointerType
import androidx.compose.ui.use
import com.dec.privatemusic.player.*
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.runBlocking
import org.jetbrains.skia.EncodedImageFormat
import org.jetbrains.skia.Image
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest

@OptIn(ExperimentalComposeUiApi::class)
class ScreenshotTest {
    @Test
    fun homeAndFullPlayerRenderToPng() = runBlocking {
        withDemo {
            renderApp(320, 660, "compact", Offset(72f, 565f))
            renderApp(390, 844, "mobile", Offset(90f, 749f))
            renderApp(900, 720, "desktop-narrow", Offset(90f, 675f))
            renderApp(1280, 840, "desktop", Offset(90f, 795f))
        }
    }

    private suspend fun renderApp(width: Int, height: Int, layout: String, miniPlayer: Offset) {
        val api = DemoPlayerApi()
        api.playTracks(demoTracks, 1)
        api.setRepeat("all")
        val viewModel = PlayerViewModel(api)
        val session = SessionViewModel()
        try {
            ImageComposeScene(width = width, height = height) {
                PrivateMusicApp(viewModel, session, onLogin = null, onLogout = session::refresh)
            }.use { scene ->
                withTimeout(3_000) {
                    while (viewModel.state.value.track == null || !session.state.value.signed_in) {
                        scene.render()
                        delay(20)
                    }
                }
                // Let the session-generation binding and catalog's local demo request finish.
                repeat(6) { scene.render(); delay(20) }
                val home = save(scene.render(), "$layout-home")
                scene.sendPointerEvent(PointerEventType.Press, miniPlayer, type = PointerType.Touch)
                scene.sendPointerEvent(PointerEventType.Release, miniPlayer, type = PointerType.Touch)
                repeat(5) { scene.render(); delay(20) }
                val afterTap = save(scene.render(), "$layout-after-player-tap")
                assertFalse(home.contentEquals(afterTap), "Mini player interaction had no rendered effect on $layout")
            }
        } finally {
            viewModel.close()
            session.close()
        }
    }

    @Test
    fun realMiniPlayerOpensAtNarrowAndWideWidths() {
        val track = demoTracks.first()
        for (width in listOf(320, 390, 900, 1280)) {
            var opens = 0
            ImageComposeScene(width = width, height = 130) {
                MusicTheme {
                    MiniPlayer(
                        PlayerState(status = "paused", track = track, duration = 240.0, position = 42.0),
                        roomForControls = width >= 820,
                        onOpen = { opens++ }, onToggle = {}, onNext = {}, onPrevious = {},
                        onQueue = {}, onVolume = {}, onSeek = {}, onShuffle = {}, onRepeat = {},
                    )
                }
            }.use { scene ->
                scene.render()
                scene.sendPointerEvent(PointerEventType.Press, Offset(70f, 30f), type = PointerType.Touch)
                scene.sendPointerEvent(PointerEventType.Release, Offset(70f, 30f), type = PointerType.Touch)
                scene.render()
                assertEquals(1, opens, "Opening the actual mini player at width $width")
            }
        }
    }

    @Test
    fun slimSliderRetainsRealTapAndReleaseCommit() {
        var value by mutableFloatStateOf(0.25f)
        var commits = 0
        ImageComposeScene(width = 320, height = 96) {
            MusicTheme {
                MusicSlider(value, { value = it }, Modifier.fillMaxWidth(), onValueChangeFinished = { commits++ })
            }
        }.use { scene ->
            scene.render()
            scene.sendPointerEvent(PointerEventType.Press, Offset(240f, 24f), type = PointerType.Touch)
            scene.sendPointerEvent(PointerEventType.Release, Offset(240f, 24f), type = PointerType.Touch)
            scene.render()
            assertTrue(value in 0.65f..0.85f, "Actual slider target: $value")
            assertEquals(1, commits)
        }
    }

    @Test
    fun realRecommendationCardsRender() {
        renderScreen("recommendation-cards", 390, 844) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                PageTitle("Рекомендации")
                RecommendedRail(demoTracks, null, false) { _, _ -> }
            }
        }
    }

    @Test
    fun fullPlayerAlwaysRendersAtAllTargetSizes() = runBlocking {
        val api = DemoPlayerApi()
        api.playTracks(demoTracks, 1)
        api.seek(42.0)
        val viewModel = PlayerViewModel(api, CoroutineScope(SupervisorJob() + Dispatchers.Unconfined))
        val catalog = CatalogViewModel(DemoCatalogApi(), CoroutineScope(SupervisorJob() + Dispatchers.Unconfined))
        viewModel.start()
        catalog.start()
        try {
            for ((width, height, layout) in listOf(Triple(320, 660, "compact"), Triple(390, 844, "mobile"), Triple(900, 720, "desktop-narrow"), Triple(1280, 840, "desktop"))) {
                renderScreen("$layout-player", width, height) {
                    FullPlayer(viewModel.state.value, viewModel.queue.value, viewModel, catalog, true, {}, {}, {}, {}, {})
                }
            }
        } finally {
            viewModel.close()
            catalog.close()
        }
    }

    @Test
    fun playerOptionsAndQueueRenderToPng() = runBlocking {
        val api = DemoPlayerApi()
        api.playTracks(demoTracks, 1)
        val viewModel = PlayerViewModel(api, CoroutineScope(SupervisorJob() + Dispatchers.Unconfined))
        viewModel.start()
        try {
            viewModel.setEqualizer(listOf(4f, 3f, 2f, 0f, -1f, 1f, 3f, 4f, 4f, 3f))
            renderScreen("player-queue") { QueueScreen(viewModel.queue.value, {}, viewModel) }
            renderScreen("player-equalizer") { EqualizerScreen(viewModel, {}) }
        } finally {
            viewModel.close()
        }
    }

    @Test
    fun historyAndAudioSettingsRenderToPng() = runBlocking {
        val api = DemoPlayerApi()
        api.playTracks(demoTracks, 1)
        api.seek(42.0)
        api.playTracks(demoTracks.reversed(), 0)
        val viewModel = PlayerViewModel(api, CoroutineScope(SupervisorJob() + Dispatchers.Unconfined))
        viewModel.start()
        try {
            viewModel.refreshQueueHistory()
            viewModel.setTransitions(crossfadeSeconds = 3.5)
            viewModel.setNormalization(true)
            renderScreen("player-history") { QueueHistoryScreen(viewModel, SessionState(), {}) }
            renderScreen("player-audio-settings") { AudioSettingsScreen(viewModel, {}) }
        } finally {
            viewModel.close()
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun soundPresetsRenderFromLoadedState() = runTest {
        val api = DemoPlayerApi()
        val viewModel = PlayerViewModel(api, backgroundScope)
        try {
            viewModel.start()
            viewModel.setNormalization(true)
            viewModel.saveSoundPreset("Мой звук")
            runCurrent()
            assertEquals("Мой звук", viewModel.soundPresetPage.value.items.single().name)
            // Do not run Unconfined engine writes during ImageComposeScene's
            // initial snapshot composition. Its refresh uses the test dispatcher.
            renderScreen("sound-presets", settle = { runCurrent() }) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    SoundPresetPanel(viewModel, viewModel.audioPreferences.value)
                }
            }
            runCurrent()
            assertEquals(1, viewModel.soundPresetPage.value.items.size)
            assertFalse(viewModel.soundPresetBusy.value)
        } finally {
            viewModel.close()
        }
    }

    @Test
    fun expandedCatalogAndListeningScreensRender() = runBlocking {
        val api = DemoCatalogApi()
        val viewModel = PlayerViewModel(DemoPlayerApi(), CoroutineScope(SupervisorJob() + Dispatchers.Unconfined))
        viewModel.start()
        try {
            renderScreen("library-collections") { LibraryScreen(api, null, 1L, {}, {}, viewModel) }
            renderScreen("listening-history") { ListeningHistoryScreen(api, true, viewModel, {}) }
            renderScreen("listening-statistics") { ListeningStatsScreen(api, true, {}) }
            renderScreen("local-audio") { LocalAudioScreen(api, viewModel, null, {}) }
            renderScreen("smart-playlists") { SmartPlaylistsScreen(api, viewModel, {}) }
            renderScreen("taste-settings") { TasteScreen(api, emptyMap(), {}) }
        } finally {
            viewModel.close()
        }
    }

    @Test
    fun catalogScreensRenderToPng() {
        renderScreen("profile") {
            ProfileScreen(SessionState(signed_in = true, profile = Profile(first_name = "Demo", last_name = "Listener")), null, {}, {},
                onOpenLibrary = {}, onOpenHistory = {}, onOpenStatistics = {}, onOpenAudio = {}, onOpenLocalAudio = {},
                onOpenSmart = {}, onOpenTaste = {})
        }
        catalogScreen("search") { SearchScreen(it) { _, _ -> } }
        catalogScreen("mixes", prepare = { it.start() }) { MixesScreen(it) { } }
        catalogScreen("downloads", prepare = { it.download(demoTracks.first()) }) { DownloadsScreen(it) { _, _ -> } }
        catalogScreen("lyrics") { LyricsScreen(demoTracks.first(), it) }
    }

    private fun catalogScreen(name: String, prepare: (CatalogViewModel) -> Unit = {}, content: @Composable (CatalogViewModel) -> Unit) {
        val viewModel = CatalogViewModel(DemoCatalogApi(), CoroutineScope(SupervisorJob() + Dispatchers.Unconfined))
        prepare(viewModel)
        renderScreen(name) { content(viewModel) }
        viewModel.close()
    }

    private fun renderScreen(name: String, width: Int = 390, height: Int = 844, settle: () -> Unit = {}, content: @Composable () -> Unit) {
        ImageComposeScene(width = width, height = height) {
            MusicTheme {
                Surface(Modifier.fillMaxSize()) { content() }
            }
        }.use { scene ->
            scene.render()
            settle()
            scene.render()
            save(scene.render(), name)
        }
    }

    private fun save(image: Image, name: String): ByteArray {
        val bytes = image.encodeToData(EncodedImageFormat.PNG)?.bytes ?: error("Cannot encode $name")
        val output = File("build/screenshots/$name.png")
        output.parentFile.mkdirs()
        output.writeBytes(bytes)
        check(output.length() > 1_000) { "$name screenshot is empty" }
        return bytes
    }

    private inline fun withDemo(block: () -> Unit) {
        val previous = System.getProperty("pm.compose.demo")
        try {
            System.setProperty("pm.compose.demo", "1")
            block()
        } finally {
            if (previous == null) System.clearProperty("pm.compose.demo")
            else System.setProperty("pm.compose.demo", previous)
        }
    }
}
