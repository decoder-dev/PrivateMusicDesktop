package com.dec.privatemusic.player

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield

class RustPlayerApiTest {
    @Test
    fun nativeEventsAreBroadcastToAllCollectors() = runBlocking {
        val transport = FakeTransport()
        val api = RustPlayerApi(transport)
        val first = async(start = CoroutineStart.UNDISPATCHED) { api.events().first() }
        val second = async(start = CoroutineStart.UNDISPATCHED) { api.events().first() }
        yield() // let both subscriber channels enter the shared stream before the fixture emits
        transport.gate.unlock()
        withTimeout(2_000) {
            assertEquals("""{"status":"playing"}""", first.await())
            assertEquals("""{"status":"playing"}""", second.await())
        }
        api.close()
        assertEquals(1, transport.eventsSent)
    }

    @Test
    fun equalizerGainsAreEncodedAsJsonNumbers() = runBlocking {
        val transport = FakeTransport()
        val api = RustPlayerApi(transport)
        api.setEqualizer(listOf(0.25f, -1.5f))
        assertTrue(transport.lastCommand.contains("0.25"))
        assertTrue(transport.lastCommand.contains("-1.5"))
        api.close()
    }

    @Test
    fun explicitPauseAndResumeDoNotReadOrTogglePriorState() {
        val transport = FakeTransport { "null" }
        val api = RustPlayerApi(transport)
        try {
            repeat(2) { api.pausePlayback(); assertEquals("""{"command":"pause"}""", transport.lastCommand) }
            repeat(2) { api.resumePlayback(); assertEquals("""{"command":"resume"}""", transport.lastCommand) }
            assertEquals(4, transport.commandCount)
        } finally {
            api.close()
        }
    }

    @Test
    fun stateSendsExactlyOneNativeCommand() = runBlocking {
        val transport = FakeTransport()
        val api = RustPlayerApi(transport)
        api.state()
        assertEquals(1, transport.commandCount)
        assertEquals("""{"command":"player_state"}""", transport.lastCommand)
        api.close()
    }

    @Test
    fun playTracksEncodesRustRequiredDefaults() = runBlocking {
        val transport = FakeTransport()
        val api = RustPlayerApi(transport)
        api.playTracks(listOf(demoTracks.first()), 0)
        assertTrue(transport.lastCommand.contains("\"is_hq\":false"))
        assertTrue(transport.lastCommand.contains("\"artists\":[]"))
        assertTrue(transport.lastCommand.contains("\"stream_url\":null"))
        api.close()
    }

    @Test
    fun catalogAndPlaybackAcceptNativeArraysPrimitivesAndNull() = runBlocking {
        val api = RustPlayerApi(FakeTransport { raw ->
            when {
                raw.contains("\"downloads\"") -> "[]"
                raw.contains("\"output_devices\"") -> """["Динамики"]"""
                raw.contains("\"remove_download\"") -> "false"
                else -> "null"
            }
        })
        try {
            api.toggle()
            assertEquals(emptyList(), api.downloads())
            assertEquals(listOf("Динамики"), api.outputDevices())
            assertFalse(api.removeDownload("1_101"))
            assertNull(api.lyrics(demoTracks.first()))
        } finally {
            api.close()
        }
    }

    @Test
    fun nativeErrorsReachCatalogAndPlaybackCallers() = runBlocking {
        val api = RustPlayerApi(FakeTransport { """{"error":"test failure"}""" })
        try {
            assertEquals("test failure", assertFailsWith<PlayerException> { api.downloads() }.message)
            assertEquals("test failure", assertFailsWith<PlayerException> { api.toggle() }.message)
        } finally {
            api.close()
        }
    }

    @Test
    fun typedNativeErrorsKeepRetryTimeAndVkCode() {
        val api = RustPlayerApi(FakeTransport {
            """{"error":"Замедлите запросы","kind":"rate","retry_after_seconds":31,"vk_code":6}"""
        })
        try {
            val error = assertFailsWith<PlayerException> { api.search("example") }
            assertEquals("Замедлите запросы", error.message)
            assertEquals("rate", error.kind)
            assertEquals(31L, error.retryAfterSeconds)
            assertEquals(6L, error.vkCode)
        } finally {
            api.close()
        }
    }

    @Test
    fun failingNativePollRecoversAndDeliversToFirstSubscriber() = runBlocking {
        val transport = object : RustTransport {
            private var calls = 0
            override fun command(raw: String) = "null"
            override fun poll(): String? = when (++calls) {
                1 -> throw IllegalStateException("Temporary poll failure")
                2 -> "recovered"
                else -> null
            }
            override fun free() = Unit
        }
        val api = RustPlayerApi(transport)
        try {
            assertEquals("recovered", withTimeout(3_000) { api.events().first() })
        } finally {
            api.close()
        }
    }

    @Test
    fun closedApiFreesExactlyOnceAndDoesNotDispatchCommands() = runBlocking {
        val transport = FakeTransport()
        val api = RustPlayerApi(transport)
        val awaitingClose = async(start = CoroutineStart.UNDISPATCHED) { api.events().toList() }
        yield()
        api.close()
        api.close()
        assertTrue(withTimeout(2_000) { awaitingClose.await() }.isEmpty())
        assertTrue(api.events().toList().isEmpty())
        assertEquals(1, transport.freeCount)
        assertEquals("closed", assertFailsWith<PlayerException> { api.state() }.kind)
        assertEquals(0, transport.commandCount)
    }

    @Test
    fun resultOfAlreadyRunningCommandIsDiscardedAfterClose() = runBlocking {
        val inCommand = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val api = RustPlayerApi(object : RustTransport {
            override fun command(raw: String): String {
                inCommand.complete(Unit)
                runBlocking { withTimeout(3_000) { release.await() } }
                return "{}"
            }
            override fun poll(): String? = null
            override fun free() = Unit
        })
        try {
            val result = async(Dispatchers.Default) { runCatching { api.state() } }
            withTimeout(2_000) { inCommand.await() }
            api.close()
            release.complete(Unit)
            assertEquals("closed", (result.await().exceptionOrNull() as? PlayerException)?.kind)
        } finally {
            release.complete(Unit)
            api.close()
        }
    }

    private class FakeTransport(private val response: (String) -> String = { "{}" }) : RustTransport {
        val gate = Mutex(locked = true)
        var eventsSent = 0
        var commandCount = 0
        var freeCount = 0
        var lastCommand = ""

        override fun command(raw: String): String {
            commandCount += 1
            lastCommand = raw
            return response(raw)
        }

        override fun poll(): String? {
            if (gate.isLocked || eventsSent > 0) return null
            eventsSent += 1
            return """{"status":"playing"}"""
        }

        override fun free() { freeCount += 1 }
    }
}
