package com.dec.privatemusic.player

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse

class SessionViewModelTest {
    @Test
    fun newerRefreshCannotPublishOlderAccount() = runTest {
        val first = CompletableDeferred<SessionState>()
        val second = CompletableDeferred<SessionState>()
        var calls = 0
        val vm = SessionViewModel(backgroundScope) { if (++calls == 1) first.await() else second.await() }
        vm.refresh()
        testScheduler.runCurrent()
        vm.refresh()
        first.complete(SessionState(signed_in = true, generation = 1, profile = Profile(id = 7)))
        testScheduler.runCurrent()
        assertFalse(vm.state.value.signed_in, "obsolete profile must not appear")
        second.complete(SessionState(signed_in = true, generation = 2, profile = Profile(id = 91)))
        testScheduler.runCurrent()
        assertEquals(2L, vm.state.value.generation)
        assertEquals(91L, vm.state.value.profile?.id)
        vm.close()
    }

    @Test
    fun refreshAfterFailureCanRecover() = runTest {
        var calls = 0
        val vm = SessionViewModel(backgroundScope) {
            if (++calls == 1) error("temporary")
            SessionState(signed_in = true, generation = 1)
        }
        vm.refresh()
        testScheduler.runCurrent()
        assertFalse(vm.state.value.signed_in)
        vm.refresh()
        testScheduler.runCurrent()
        assertEquals(1L, vm.state.value.generation)
        vm.close()
    }
}
