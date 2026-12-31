package com.dec.privatemusic.desktop

import com.dec.privatemusic.player.PlaybackSessionKey
import com.dec.privatemusic.player.PlayerState
import com.dec.privatemusic.player.SessionState
import com.dec.privatemusic.player.Track
import com.sun.jna.Native
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit.SECONDS
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest

class DesktopRuntimeTest {
    private val first = PlaybackSessionKey(1, true, 10)
    private val second = PlaybackSessionKey(2, true, 11)
    private val track = Track(7, 0, "Session\nfixture", "Artist", duration = 60,
        stream_url = "https://example.invalid/?access=secret", access_key = "private")

    private class Pump(private val denied: MediaCommand? = null) : HotkeyPump {
        val added = LinkedBlockingQueue<Pair<Int, MediaCommand>>()
        val removed = LinkedBlockingQueue<Int>()
        val messages = LinkedBlockingQueue<Int>()
        val reads = AtomicInteger()
        val wakes = AtomicInteger()
        override fun register(id: Int, command: MediaCommand): Boolean {
            added.put(id to command)
            return command != denied
        }
        override fun unregister(id: Int) { removed.put(id) }
        override fun read(): Int? { reads.incrementAndGet(); return messages.take().takeUnless { it < 0 } }
        override fun wake() { wakes.incrementAndGet(); messages.put(0) }
        fun registration() = List(MediaCommand.entries.size) { added.waitValue() }.associate { (id, command) -> command to id }
    }

    @Test fun globalKeysUseRegistrationOrderAndCannotReachAnotherAccount() {
        val pump = Pump()
        val callbacks = LinkedBlockingQueue<Pair<MediaCommand, PlaybackSessionKey>>()
        val keys = DesktopMediaKeys({ command, owner -> callbacks.add(command to owner) }, { pump })
        try {
            keys.update(first)
            val a = pump.registration()
            // Includes an unavailable/unknown id before valid rapid, ordered transport commands.
            listOf(999, a.getValue(MediaCommand.Next), a.getValue(MediaCommand.Toggle)).forEach(pump.messages::put)
            assertEquals(MediaCommand.Next to first, callbacks.waitValue())
            assertEquals(MediaCommand.Toggle to first, callbacks.waitValue())
            keys.update(second)
            val b = pump.registration()
            assertTrue(a.values.none { it in b.values })
            listOf(a.getValue(MediaCommand.Next), b.getValue(MediaCommand.Previous)).forEach(pump.messages::put)
            assertEquals(MediaCommand.Previous to second, callbacks.waitValue())
            keys.update(null)
            assertEquals((a.values + b.values).toSet(), List(6) { pump.removed.waitValue() }.toSet())
            pump.messages.put(b.getValue(MediaCommand.Toggle))
        } finally { keys.close() }
        assertTrue(callbacks.isEmpty())
    }

    @Test fun partialRegistrationAndQuitReleaseOnlyOwnedKeys() {
        val pump = Pump(denied = MediaCommand.Next)
        val callbacks = LinkedBlockingQueue<MediaCommand>()
        val worker = CompletableFuture<Thread>()
        val keys = DesktopMediaKeys({ command, _ -> callbacks.add(command) }, { worker.complete(Thread.currentThread()); pump })
        keys.update(first)
        val ids = pump.registration()
        pump.messages.put(ids.getValue(MediaCommand.Next))
        pump.messages.put(ids.getValue(MediaCommand.Toggle))
        assertEquals(MediaCommand.Toggle, callbacks.waitValue())
        pump.messages.put(-1) // GetMessage returns quit/error
        worker.get(5, SECONDS).join(5_000)
        assertFalse(worker.get().isAlive)
        assertEquals(setOf(ids.getValue(MediaCommand.Toggle), ids.getValue(MediaCommand.Previous)),
            List(2) { pump.removed.waitValue() }.toSet())
        keys.close()
        assertTrue(pump.removed.isEmpty())
    }

    @Test fun closeDuringNativeStartupDoesNotBlockUiOrRegisterLateKeys() {
        val pump = Pump()
        val release = CountDownLatch(1)
        val opened = CompletableFuture<Thread>()
        val keys = DesktopMediaKeys({ _, _ -> error("late callback") }, {
            opened.complete(Thread.currentThread())
            check(release.await(5, SECONDS))
            pump
        })
        keys.update(first)
        val thread = opened.get(5, SECONDS)
        try {
            keys.close()
            keys.close()
            keys.update(second)
            assertTrue(thread.isAlive)
        } finally { release.countDown() }
        thread.join(5_000)
        assertFalse(thread.isAlive)
        assertEquals(0, pump.reads.get())
        assertTrue(pump.added.isEmpty())
    }

    @Test fun idleNeverStartsNativePumpAndNoBackendIsANoop() {
        var opens = 0
        val keys = DesktopMediaKeys({ _, _ -> error("unexpected command") }, { opens++; Pump() })
        keys.update(null)
        keys.close()
        keys.update(first)
        assertEquals(0, opens)
        DesktopMediaKeys({ _, _ -> error("unexpected command") }, null).use { it.update(first); it.update(null) }
    }

    @Test fun desktopMetadataUsesOnlyLabelsAndLeavesGlobalKeysFreeWhenIdle() {
        assertEquals(DesktopPlayback(), PlayerState().desktopPlayback())
        val state = PlayerState(status = "loading", track = track, can_next = true)
        val playing = state.desktopPlayback()
        assertEquals("Artist · Sessionfixture | Private Music", playing.title)
        assertTrue(playing.wantsGlobalKeys && playing.canNext)
        assertTrue(state.copy(status = "paused").desktopPlayback().wantsGlobalKeys)
        assertFalse(state.copy(status = "idle").desktopPlayback().wantsGlobalKeys)
        assertTrue(state.copy(status = "idle").desktopPlayback().hasTrack)
        assertEquals(APP_TITLE, state.copy(track = track.copy(title = "", artist = "   ")).desktopPlayback().title)
    }

    @Test fun jnaWin32MessageHasTheCompleteSdkLayout() {
        assertEquals(8, NativePoint().size())
        assertEquals(if (Native.POINTER_SIZE == 8) 48 else 32, HotkeyMessage().size())
    }

    @Test fun audioImportContinuesAfterAFailureButDoesNotReimportDuplicatePaths() = runTest {
        val files = listOf(File("one.wav"), File("./one.wav"), File("bad.wav"), File("two.wav"))
        val seen = mutableListOf<String>()
        val result = importDesktopAudio(files) {
            seen.add(it.name)
            if (it.name == "bad.wav") throw IllegalArgumentException("Invalid fixture")
        }
        assertEquals(listOf("one.wav", "bad.wav", "two.wav"), seen)
        assertEquals("Не удалось импортировать файлов: 1.", result)
        assertNull(importDesktopAudio(emptyList()) { error("picker was cancelled") })
    }

    @Test fun cancelledAudioImportDoesNotContinueWithTheRestOfTheBatch() = runTest {
        var calls = 0
        assertFailsWith<CancellationException> {
            importDesktopAudio(listOf(File("one.wav"), File("two.wav"))) {
                calls++
                throw CancellationException("screen closed")
            }
        }
        assertEquals(1, calls)
    }

    @Test fun lrcAcceptsBoundedUtf8AndBomTaggedUtf16WithoutReplacementText() = withTempFile { file ->
        val original = "[00:00.00]Тестовая строка"
        for ((encoding, bom) in listOf(
            Charsets.UTF_8 to byteArrayOf(),
            Charsets.UTF_8 to byteArrayOf(0xef.toByte(), 0xbb.toByte(), 0xbf.toByte()),
            Charsets.UTF_16LE to byteArrayOf(0xff.toByte(), 0xfe.toByte()),
            Charsets.UTF_16BE to byteArrayOf(0xfe.toByte(), 0xff.toByte()),
        )) {
            file.writeBytes(bom + original.toByteArray(encoding))
            assertEquals(original, readDesktopLrc(file))
        }
        file.writeBytes(byteArrayOf(0xff.toByte(), 0x7f))
        assertFailsWith<IllegalArgumentException> { readDesktopLrc(file) }
        file.writeBytes(byteArrayOf(0, 1, 0))
        assertFailsWith<IllegalArgumentException> { readDesktopLrc(file) }
    }

    @Test fun lrcRejectsDirectoriesAndLimitsBothSourceAndDecodedText() = withTempFile { file ->
        assertFailsWith<IllegalArgumentException> { readDesktopLrc(file.parentFile) }
        file.writeBytes(ByteArray(256 * 1024) { 0x61 })
        assertEquals(256 * 1024, readDesktopLrc(file).length)
        file.appendBytes(byteArrayOf(0x61))
        assertFailsWith<IllegalArgumentException> { readDesktopLrc(file) }
        val wide = "字".repeat(90_000).toByteArray(Charsets.UTF_16LE)
        file.writeBytes(byteArrayOf(0xff.toByte(), 0xfe.toByte()) + wide)
        assertFailsWith<IllegalArgumentException> { readDesktopLrc(file) }
    }

    @Test fun sameTrackInAnotherQueueSlotOrAccountCannotReceiveDelayedPickerResult() = runTest {
        val file = Files.createTempFile("desktop-lrc-target", ".lrc").toFile()
        try {
            file.writeText("[00:00.00]fixture")
            val state = PlayerState(track = track, queue_index = 1)
            val session = SessionState(generation = 1)
            val shown = desktopTarget(state, session)
            assertEquals(file.readText(), readCurrentDesktopLrc(file, shown) { shown })
            val newSlot = desktopTarget(state.copy(queue_index = 2), session)
            assertFailsWith<IllegalArgumentException> { readCurrentDesktopLrc(file, shown) { newSlot } }
            var snapshots = 0
            assertFailsWith<IllegalArgumentException> {
                readCurrentDesktopLrc(file, shown) {
                    if (snapshots++ == 0) shown else desktopTarget(state, session.copy(generation = 2))
                }
            }
            assertEquals(2, snapshots)
        } finally { file.delete() }
    }

    private fun withTempFile(f: (File) -> Unit) {
        val file = Files.createTempFile("desktop-lrc", ".lrc").toFile()
        try { f(file) } finally { file.delete() }
    }

    private companion object {
        fun <T> LinkedBlockingQueue<T>.waitValue(): T = poll(5, SECONDS) ?: error("No event within deadline")
    }
}
