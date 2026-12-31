package com.dec.privatemusic.player

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class PlayerViewModelTest {
    private val a = Track(1, 0, "One", "Fixture", duration = 1_200)
    private val b = a.copy(track_id = 2, title = "Two")
    private val c = a.copy(track_id = 3, title = "Three")
    private val alice = SessionState(signed_in = true, profile = Profile(id = 1), generation = 1)
    private val bob = SessionState(signed_in = true, profile = Profile(id = 2), generation = 2)

    private inner class Engine : PlayerApi by DemoPlayerApi() {
        val packets = MutableSharedFlow<String>(extraBufferCapacity = 8)
        val calls = mutableListOf<String>()
        var snapshot = QueueEvent(listOf(a, b, c), 0)
        var current = PlayerState(status = "playing", track = a, duration = 1_200.0, queue_index = 0)
        var timer = SleepTimer()
        var history: List<QueueHistoryItem> = emptyList()
        var blockToggle: CompletableDeferred<Unit>? = null
        var failNext = false
        var historyFailure = false
        var stateReads = 0
        var queueReads = 0
        var closes = 0
        override fun events() = packets
        override suspend fun state(): PlayerState { stateReads++; return current }
        override suspend fun queueSnapshot(): QueueEvent { queueReads++; return snapshot }
        override suspend fun toggle() { calls += "toggle"; blockToggle?.await() }
        override suspend fun next() {
            calls += "next"
            if (failNext) error("Недоступен следующий трек")
            current = current.copy(track = b, queue_index = 1)
            snapshot = snapshot.copy(current = 1)
        }
        override suspend fun previous() { calls += "previous"; current = current.copy(track = a, queue_index = 0) }
        override suspend fun seek(seconds: Double) { calls += "seek:$seconds"; current = current.copy(position = seconds) }
        override suspend fun setVolume(volume: Float) { calls += "volume:$volume" }
        override suspend fun jump(index: Int) { calls += "jump:$index" }
        override suspend fun moveUpcoming(from: Int, to: Int) { calls += "move:$from:$to" }
        override suspend fun removeFromQueue(index: Int) { calls += "remove:$index" }
        override suspend fun clearUpcoming() { calls += "clear" }
        override fun queueHistory(): List<QueueHistoryItem> { if (historyFailure) error("Ошибка истории"); return history }
        override fun restoreQueue(id: String) { calls += "restore:$id" }
        override fun sleepTimer() = timer
        override fun setSleepTimer(seconds: Long?, endOfTrack: Boolean) { calls += "timer:$seconds"; timer = SleepTimer(seconds, endOfTrack) }
        override fun close() { closes++ }
    }

    private fun TestScope.open(engine: Engine) = PlayerViewModel(engine, backgroundScope).also { it.start(); runCurrent() }

    @Test fun rapidActionsKeepSubmissionOrderWhileFirstSuspends() = runTest {
        val e = Engine()
        val vm = open(e)
        val gate = CompletableDeferred<Unit>()
        e.blockToggle = gate
        vm.toggle(); vm.next(); vm.previous()
        runCurrent()
        assertEquals(listOf("toggle"), e.calls)
        gate.complete(Unit); runCurrent()
        assertEquals(listOf("toggle", "next", "previous"), e.calls)
        vm.close()
    }

    @Test fun delayedPacketsCannotResetStateQueueOrTimer() = runTest {
        val e = Engine(); val vm = open(e)
        vm.next(); vm.setSleepTimer(900); runCurrent()
        e.packets.emit("""{"type":"state","status":"paused","track":null}""")
        e.packets.emit("""{"type":"queue","tracks":[],"current":null}""")
        e.packets.emit("""{"type":"sleep_timer","remaining":null}""")
        runCurrent()
        assertEquals(b, vm.state.value.track)
        assertEquals(1, vm.queue.value.current)
        assertEquals(900L, vm.sleepTimer.value.remaining)
        vm.close()
    }

    @Test fun eventBurstCoalescesWhileUserCommandsAreBlocked() = runTest {
        val e = Engine(); val vm = open(e)
        e.blockToggle = CompletableDeferred()
        vm.toggle(); runCurrent()
        val reads = e.stateReads; val queues = e.queueReads
        repeat(128) { e.packets.emit("""{"type":"state"}"""); e.packets.emit("""{"type":"queue"}""") }
        runCurrent()
        assertEquals(reads, e.stateReads)
        e.blockToggle!!.complete(Unit); runCurrent()
        assertEquals(reads + 2, e.stateReads, "one post-command read plus one coalesced event read")
        assertEquals(queues + 1, e.queueReads)
        vm.close()
    }

    @Test fun seekDoesNotLandOnNextTrackOrNewOccurrence() = runTest {
        val e = Engine(); val vm = open(e)
        vm.next(); vm.seek(300.0); runCurrent()
        assertEquals(listOf("next"), e.calls)
        e.current = e.current.copy(track = b, queue_index = 2)
        vm.seek(300.0, b.key, 1); runCurrent()
        assertEquals(listOf("next"), e.calls)
        vm.seek(5_000.0, b.key, 2); runCurrent()
        assertEquals("seek:1200.0", e.calls.last())
        vm.close()
    }

    @Test fun staleQueueEditsNeverMutateUnrelatedSlots() = runTest {
        val e = Engine(); val vm = open(e); val displayed = vm.queue.value
        e.snapshot = QueueEvent(listOf(b, a, c), 0)
        vm.jump(1, displayed); vm.removeFromQueue(1, displayed); vm.moveUpcoming(1, 2, displayed); vm.clearUpcoming(displayed)
        runCurrent(); assertTrue(e.calls.isEmpty()); assertEquals(e.snapshot, vm.queue.value)
        vm.moveUpcoming(1, 2, vm.queue.value); runCurrent()
        assertEquals(listOf("move:1:2"), e.calls)
        vm.close()
    }

    @Test fun malformedShuffleOrderDisablesQueueEditsAndNeverIndexesInvalidSlots() = runTest {
        val e = Engine(); val vm = open(e)
        val broken = listOf(QueueEvent(listOf(a, b), 0, listOf(999, 0)), QueueEvent(listOf(a, b), 0, listOf(1, 1)),
            QueueEvent(listOf(a, b), 0, listOf(1)), QueueEvent(listOf(a), 5))
        broken.forEach { q -> assertFalse(q.hasUsableOrder()); e.snapshot = q; vm.removeFromQueue(0, q); runCurrent() }
        assertTrue(e.calls.isEmpty()); assertTrue(QueueEvent(listOf(a, a), 1, listOf(1, 0)).hasUsableOrder())
        vm.close()
    }

    @Test fun backgroundUpdatesDoNotHideTransportFailure() = runTest {
        val e = Engine(); val vm = open(e); e.failNext = true
        vm.next(); runCurrent()
        assertEquals("Недоступен следующий трек", vm.error.value)
        vm.refreshOutputDevices(); vm.refreshSleepTimer(); vm.setVisualizer(false); runCurrent()
        assertEquals("Недоступен следующий трек", vm.error.value)
        vm.previous(); runCurrent(); assertNull(vm.error.value)
        vm.close()
    }

    @Test fun longFormSeekUsesLatestPositionAndChecksLocalIdentity() = runTest {
        val e = Engine(); val vm = open(e); val displayed = vm.state.value
        e.current = e.current.copy(position = 1_190.0)
        vm.skipLongForm(30, displayed); runCurrent(); assertEquals("seek:1200.0", e.calls.last())
        e.current = e.current.copy(position = 8.0)
        vm.skipLongForm(-30, displayed); runCurrent(); assertEquals("seek:0.0", e.calls.last())
        e.current = e.current.copy(track = b)
        vm.skipLongForm(30, displayed); runCurrent()
        vm.skipLongForm(5, displayed); runCurrent(); assertEquals(2, e.calls.size)
        assertFalse(displayed.copy(track = a.copy(owner_id = 4)).supportsLongFormSkip)
        assertFalse(displayed.copy(duration = 599.0).supportsLongFormSkip)
        vm.close()
    }

    @Test fun timerExtensionIsBoundedAndNeverResurrectsExpiredOrEndOfTrackTimer() = runTest {
        val e = Engine(); val vm = open(e)
        e.timer = SleepTimer(86_390)
        vm.extendSleepTimer(); runCurrent(); assertEquals(86_400L, vm.sleepTimer.value.remaining)
        vm.extendSleepTimer(); runCurrent()
        e.timer = SleepTimer(0); vm.extendSleepTimer(); runCurrent()
        e.timer = SleepTimer(end_of_track = true); vm.extendSleepTimer(); runCurrent()
        assertEquals(listOf("timer:86400"), e.calls)
        vm.close()
    }

    @Test fun sessionChangeInvalidatesOldCommandsAndHistorySelection() = runTest {
        val e = Engine(); val vm = open(e); vm.bindSession(alice)
        e.history = listOf(QueueHistoryItem("a", 1, "Alice history", "", 4, 20.0))
        vm.refreshQueueHistory(alice); runCurrent()
        val shown = vm.historyPage.value
        assertEquals("a", shown.entries.single().id)
        vm.toggle(); vm.restoreQueue("a", shown)
        e.history = emptyList()
        vm.bindSession(bob)
        vm.refreshQueueHistory(bob); runCurrent()
        assertTrue(e.calls.isEmpty()); assertTrue(vm.historyPage.value.entries.isEmpty())
        assertEquals(bob.playbackKey(), vm.historyPage.value.scope)
        vm.restoreQueue("a", shown); runCurrent(); assertTrue(e.calls.isEmpty())
        vm.close()
    }

    @Test fun historyFailureNotMisreportedAsEmptyAndRetryRecovers() = runTest {
        val e = Engine(); val vm = open(e); e.historyFailure = true
        vm.refreshQueueHistory(alice); assertTrue(vm.historyPage.value.loading); runCurrent()
        assertEquals("Ошибка истории", vm.historyPage.value.error)
        e.historyFailure = false; vm.refreshQueueHistory(alice); runCurrent()
        assertNull(vm.historyPage.value.error); assertFalse(vm.historyPage.value.loading)
        vm.close()
    }

    @Test fun controlsMatchNativeToggleAndNonFiniteInputsAreRejected() = runTest {
        val e = Engine(); val vm = open(e)
        listOf("playing", "loading", "buffering").forEach { assertTrue(PlayerState(status = it).togglePauses) }
        listOf("idle", "paused").forEach { assertFalse(PlayerState(status = it).togglePauses) }
        vm.seek(Double.NaN); vm.setVolume(Float.NaN); runCurrent(); assertTrue(e.calls.isEmpty())
        vm.close(); vm.close(); runCurrent(); assertEquals(1, e.closes)
        vm.toggle(); runCurrent(); assertTrue(e.calls.isEmpty())
    }
}
