package com.dec.privatemusic.player

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** Exercise the same view model entry points as the full player, using the shipped offline demo engine. */
@OptIn(ExperimentalCoroutinesApi::class)
class DemoPlayerFlowTest {
    @Test fun startFromLibraryThenSkipPauseEditQueueAndRestoreHistory() = runTest {
        val vm = PlayerViewModel(DemoPlayerApi(), backgroundScope)
        val account = SessionState(signed_in = true, profile = Profile(id = 7), generation = 1)
        val tracks = (1L..3L).map { Track(it, 0, "Fixture $it", "Local", duration = 1_800) }
        try {
            vm.bindSession(account)
            vm.start()
            vm.play(tracks)
            runCurrent()
            assertEquals("playing", vm.state.value.status)
            assertEquals(tracks[0], vm.state.value.track)

            vm.skipLongForm(30, vm.state.value)
            vm.toggle()
            runCurrent()
            assertEquals(30.0, vm.state.value.position)
            assertEquals("paused", vm.state.value.status)
            val beforeEdit = vm.queue.value
            vm.moveUpcoming(2, 1, beforeEdit)
            runCurrent()
            assertEquals(listOf(tracks[0], tracks[2], tracks[1]), vm.queue.value.tracks)

            vm.next()
            // A finger released late on the previous track must not skip the start of the new one.
            vm.seek(700.0, tracks[0].key, beforeEdit.current)
            runCurrent()
            assertEquals(tracks[2], vm.state.value.track)
            assertEquals(0.0, vm.state.value.position)

            vm.clearUpcoming(vm.queue.value)
            vm.refreshQueueHistory(account)
            runCurrent()
            assertEquals(2, vm.queue.value.tracks.size)
            val history = vm.historyPage.value
            val saved = assertNotNull(history.entries.firstOrNull { it.count == 3 && it.title == tracks[2].title })
            vm.restoreQueue(saved.id, history)
            runCurrent()
            assertEquals(3, vm.queue.value.tracks.size)
            assertEquals(tracks[2], vm.state.value.track)

            vm.setSleepTimer(900)
            vm.extendSleepTimer()
            runCurrent()
            assertTrue((vm.sleepTimer.value.remaining ?: -1L) in 1_790L..1_800L)
            vm.setSleepTimer(null)
            runCurrent()
            assertFalse(vm.sleepTimer.value.active)
        } finally { vm.close() }
    }
}
