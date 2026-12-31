package com.dec.privatemusic.compose.app

import com.dec.privatemusic.player.PlayerApi
import com.dec.privatemusic.player.PlayerState
import com.dec.privatemusic.player.Session
import com.dec.privatemusic.player.Track
import java.lang.reflect.Proxy
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test

class AndroidPlaybackTest {
    private val item = Track(1, 0, "Fixture", "Fixture", duration = 10)

    private class Output : PlaybackOutput {
        var clock = 0L
        var token = 0L
        var granted = true
        var prepares = 0
        var releases = 0
        val callbacks = mutableListOf<() -> Unit>()
        override suspend fun prepare() { prepares++; token++ }
        override fun now() = clock
        override fun revision() = token
        override fun request(onLoss: () -> Unit): (() -> Unit)? {
            if (!granted) return null
            callbacks += onLoss
            return { releases++ }
        }
    }

    private class Rig(item: Track) {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val out = Output()
        var state = PlayerState(status = "paused", track = item, queue_index = 0, queue_len = 1)
        var plays = 0
        var pauses = 0
        var lastSeek: Double? = null
        private val native = Proxy.newProxyInstance(PlayerApi::class.java.classLoader, arrayOf(PlayerApi::class.java)) { _, method, args ->
            when (method.name) {
                "state" -> state
                "seek" -> { lastSeek = args[0] as Double; Unit }
                else -> throw AssertionError("Unexpected native action: ${method.name}")
            }
        } as PlayerApi
        val api = AndroidPlayback(native, out, scope,
            { pauses++; state = state.copy(status = "paused") },
            { plays++; state = state.copy(status = "playing") })
    }

    @Test fun focusAndExplicitCommandsNeverResumeOnLossOrDuplicatePause() = runBlocking {
        val r = Rig(item)
        try {
            r.api.transport(PlaybackService.PLAY, r.state.controlKey(0))
            r.api.transport(PlaybackService.PLAY, r.state.controlKey(0))
            assertEquals(1, r.plays)
            assertEquals(1, r.out.callbacks.size)
            r.out.callbacks.single().invoke()
            assertEquals("paused", r.state.status)
            assertEquals(1, r.out.releases)
            r.api.transport(PlaybackService.PAUSE, r.state.controlKey(0))
            assertEquals(1, r.plays)
            r.api.transport(PlaybackService.PLAY, r.state.controlKey(0))
            r.out.callbacks.first().invoke() // delayed callback from the previous request
            assertEquals("playing", r.state.status)
            assertEquals(2, r.plays)
            r.api.suppress() // unplugged headphones
            assertEquals("paused", r.state.status)
            assertEquals(2, r.out.releases)
        } finally { r.scope.cancel() }
    }

    @Test fun losingTheServiceStopsNativeAudioButNeverStopsItsReplacement() = runBlocking {
        val r = Rig(item)
        try {
            r.api.transport(PlaybackService.PLAY, r.state.controlKey(0))
            val oldLease = r.out.token
            r.api.suppress()
            r.api.transport(PlaybackService.PLAY, r.state.controlKey(0))
            r.api.serviceDestroyed(oldLease)
            assertEquals("playing", r.state.status)
            r.api.serviceDestroyed(r.out.token)
            assertEquals("paused", r.state.status)
            assertEquals(2, r.out.releases)
        } finally { r.scope.cancel() }
    }

    @Test fun noFocusNoNativeStartAndNoUnsignedAccountRequirementForLocalAudio() = runBlocking {
        val r = Rig(item)
        try {
            r.out.granted = false
            assertTrue(runCatching { r.api.toggle() }.isFailure)
            assertEquals(1, r.out.prepares)
            assertEquals(0, r.plays)
            r.out.granted = true
            r.api.toggle()
            assertEquals(1, r.plays)
            r.api.presentation()
            r.state = PlayerState() // end of playback or account handover
            val stopped = r.api.presentation()
            assertNull(stopped.state.track)
            assertFalse(stopped.waiting)
            assertEquals(1, r.out.releases)
            r.api.toggle()
            assertEquals(2, r.out.prepares) // an empty queue cannot start a service
        } finally { r.scope.cancel() }
    }

    @Test fun staleControlCannotSeekOrResumeAnotherTrackAndSeekPreservesMs() = runBlocking {
        val r = Rig(item)
        try {
            val old = r.state.controlKey(0)
            r.state = r.state.copy(track = item.copy(track_id = 2), duration = 5.0)
            r.api.transport(PlaybackService.SEEK, old, 3500)
            r.api.transport(PlaybackService.PLAY, old)
            assertNull(r.lastSeek)
            assertEquals(0, r.plays)
            r.api.transport(PlaybackService.SEEK, r.state.controlKey(0), 1_234)
            assertEquals(1.234, r.lastSeek!!, 0.000001)
            r.api.transport(PlaybackService.SEEK, r.state.controlKey(0), 50_000)
            assertEquals(5.0, r.lastSeek!!, 0.0)
            assertNull(r.api.stopSession(old!!))
            assertEquals(r.out.token, r.api.stopSession(r.state.controlKey(0)!!))
            assertEquals(0.0, r.lastSeek!!, 0.0)
            assertEquals(1234L, positionMs(1.2345, 5.0))
            assertEquals(5000L, positionMs(50.0, 5.0))
            assertEquals(2500L, positionMs(2.5, 0.0))
            assertEquals(0L, positionMs(Double.NaN, 5.0))
        } finally { r.scope.cancel() }
    }

    @Test fun aNewAccountCannotBeControlledByTheOldAccountsIdenticalTrack() = runBlocking {
        val r = Rig(item)
        try {
            val old = r.api.presentation().controlKey
            r.api.changeAccount { /* another account queues the same identifier at slot zero */ }
            val fresh = r.api.presentation().controlKey
            assertNotEquals(old, fresh)
            r.api.transport(PlaybackService.PLAY, old)
            assertEquals(0, r.plays)
            r.api.transport(PlaybackService.PLAY, fresh)
            assertEquals(1, r.plays)
            r.api.invalidateAccountControls()
            r.api.transport(PlaybackService.PAUSE, fresh)
            assertEquals("playing", r.state.status)
        } finally { r.scope.cancel() }
    }

    @Test fun aForegroundRequestWaitsForPromotionAndNeverUsesAnotherOwnersDemotion() = runBlocking {
        val gate = ForegroundGate()
        val first = Any(); val second = Any()
        var launches = 0
        val waiter = async(start = CoroutineStart.UNDISPATCHED) { gate.awaitReady { launches++ } }
        assertFalse(waiter.isCompleted)
        val follower = async(start = CoroutineStart.UNDISPATCHED) { gate.awaitReady { launches++ } }
        assertEquals(1, launches)
        waiter.cancel()
        gate.enter(first)
        withTimeout(1_000) { follower.await() }
        val lease = gate.revision()
        gate.awaitReady { fail("Already promoted") }
        assertFalse(gate.ifCurrent(lease) { fail("Stale demotion") })
        gate.enter(second)
        gate.leave(first)
        gate.awaitReady { fail("An older service cannot demote its replacement") }
        gate.leave(second)
        assertTrue(runCatching { gate.awaitReady { error("Denied start") } }.isFailure)
        val retry = async(start = CoroutineStart.UNDISPATCHED) { gate.awaitReady { launches++ } }
        assertFalse(retry.isCompleted)
        gate.enter(second)
        withTimeout(1_000) { retry.await() }
        assertEquals(2, launches)
    }

    @Test fun loginResultIsOneShotAndCannotCrossLogoutReplacementOrProcessDeath() {
        val handoff = OneShotLogin<String>()
        val first = handoff.begin()
        val latest = handoff.begin()
        assertFalse(handoff.offer(first, "old"))
        assertTrue(handoff.offer(latest, "fixture"))
        assertFalse(handoff.offer(latest, "duplicate"))
        handoff.cancel(first)
        assertEquals("fixture", handoff.take(latest))
        assertNull(handoff.take(latest))
        val cancelled = handoff.begin()
        handoff.reset()
        assertFalse(handoff.offer(cancelled, "late"))
        assertNull(OneShotLogin<String>().take(cancelled))
    }

    @Test fun aLaterLogoutOutlivesTheActivityAndWinsOverRunningLogin() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val release = CountDownLatch(1)
        val entered = CompletableDeferred<Unit>()
        val order = mutableListOf<String>()
        try {
            val accounts = AccountActions(scope, {
                entered.complete(Unit)
                check(release.await(3, TimeUnit.SECONDS))
                order += "in"
            }, { order += "out" })
            val id = accounts.handoff.begin()
            val fake = Session("synthetic-value", api_user_agent = "fixture", refresh_cookie = "", web_user_agent = "fixture")
            accounts.handoff.offer(id, fake)
            val login = accounts.accept(id)!!
            withTimeout(3_000) { entered.await() }
            val old = accounts.handoff.begin()
            val logout = accounts.logout()
            assertFalse(accounts.handoff.offer(old, fake))
            release.countDown()
            assertTrue(withTimeout(3_000) { login.await() && logout.await() })
            assertEquals(listOf("in", "out"), order)
        } finally { release.countDown(); scope.cancel() }
    }
}
