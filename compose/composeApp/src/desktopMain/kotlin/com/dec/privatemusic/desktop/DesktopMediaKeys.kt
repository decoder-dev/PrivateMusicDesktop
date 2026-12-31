package com.dec.privatemusic.desktop

import com.dec.privatemusic.player.PlaybackSessionKey
import com.sun.jna.Native
import com.sun.jna.Pointer
import com.sun.jna.Structure
import com.sun.jna.win32.StdCallLibrary

internal enum class MediaCommand(val winKey: Int) { Toggle(0xB3), Next(0xB0), Previous(0xB1) }

/** The queue, registrations and message reads belong to one thread. Only wake() is cross-thread. */
internal interface HotkeyPump {
    fun register(id: Int, command: MediaCommand): Boolean
    fun unregister(id: Int)
    fun read(): Int? // null: quit/error; zero: wake/unrelated message
    fun wake()
}

/** Optional global Windows keys. Menu commands remain available on every desktop. */
internal class DesktopMediaKeys(
    private val submit: (MediaCommand, PlaybackSessionKey) -> Unit,
    private val open: (() -> HotkeyPump)? =
        if (System.getProperty("os.name").startsWith("Windows", ignoreCase = true)) ::WinHotkeyPump else null,
) : AutoCloseable {
    private val lock = Any()
    private var closed = false
    private var worker: Thread? = null
    private var pump: HotkeyPump? = null
    private var owner: PlaybackSessionKey? = null
    private var revision = 0L

    fun update(newOwner: PlaybackSessionKey?): Unit = synchronized(lock) {
        if (closed || open == null || owner == newOwner) return
        owner = newOwner
        revision++
        if (worker == null) {
            worker = Thread({ runLoop(open) }, "private-music-media-keys").apply { isDaemon = true; start() }
        } else pump?.wake()
    }

    private fun runLoop(open: () -> HotkeyPump) {
        try {
            val queue = open()
            val registered = mutableMapOf<Int, MediaCommand>()
            var applied = -1L
            var nextId = 1
            try {
                synchronized(lock) { if (closed) return; pump = queue }
                while (true) {
                    val (epoch, scope) = synchronized(lock) { if (closed) return; revision to owner }
                    if (applied != epoch) {
                        registered.keys.forEach(queue::unregister)
                        registered.clear()
                        if (scope != null) {
                            for (command in MediaCommand.entries) {
                                // WM_HOTKEY from an earlier registration can still be queued.
                                val id = nextId
                                nextId = if (id == 0xbfff) 1 else id + 1
                                if (queue.register(id, command)) registered[id] = command
                            }
                        }
                        applied = epoch
                    }
                    val id = queue.read() ?: break
                    val command = registered[id] ?: continue
                    // submit only enqueues on PlayerViewModel. Never call the engine or block the EDT here.
                    synchronized(lock) { if (!closed && revision == applied && scope != null) submit(command, scope) }
                }
            } finally {
                synchronized(lock) { pump = null }
                registered.keys.forEach(queue::unregister)
            }
        } catch (_: LinkageError) {
            // No usable native bindings. Do not lose the focused-window menu/keyboard controls.
        } catch (_: Exception) {
            // An OS without hotkey support must still be able to play music.
        } finally {
            synchronized(lock) { worker = null }
        }
    }

    override fun close() {
        synchronized(lock) {
            if (closed) return
            closed = true
            owner = null
            // No join on the Compose/AWT event thread. A close racing open is noticed before read.
            pump?.wake()
        }
    }
}

private class WinHotkeyPump : HotkeyPump {
    private val user32 = Native.load("user32", HotkeyApi::class.java)
    private val kernel32 = Native.load("kernel32", KernelApi::class.java)
    private val threadId = kernel32.GetCurrentThreadId()
    private val message = HotkeyMessage()

    init {
        // PostThreadMessageW fails until this thread owns a message queue. Create it before publication.
        user32.PeekMessageW(message, null, 0, 0, 0)
    }

    override fun register(id: Int, command: MediaCommand) = user32.RegisterHotKey(null, id, 0x4000, command.winKey)
    override fun unregister(id: Int) { user32.UnregisterHotKey(null, id) }
    override fun read(): Int? {
        val result = user32.GetMessageW(message, null, 0, 0)
        return if (result <= 0) null else if (message.message == 0x0312) Pointer.nativeValue(message.wParam).toInt() else 0
    }

    override fun wake() { user32.PostThreadMessageW(threadId, 0x8001, null, null) }

    private interface HotkeyApi : StdCallLibrary {
        fun RegisterHotKey(window: Pointer?, id: Int, modifiers: Int, key: Int): Boolean
        fun UnregisterHotKey(window: Pointer?, id: Int): Boolean
        fun PeekMessageW(message: HotkeyMessage, window: Pointer?, min: Int, max: Int, remove: Int): Boolean
        fun GetMessageW(message: HotkeyMessage, window: Pointer?, min: Int, max: Int): Int
        fun PostThreadMessageW(thread: Int, message: Int, wParam: Pointer?, lParam: Pointer?): Boolean
    }

    private interface KernelApi : StdCallLibrary {
        fun GetCurrentThreadId(): Int
    }
}

// Complete Windows SDK MSG, including its reserved trailing field on 32-bit hosts.
@Structure.FieldOrder("hwnd", "message", "wParam", "lParam", "time", "point", "lPrivate")
internal class HotkeyMessage : Structure() {
    @JvmField var hwnd: Pointer? = null
    @JvmField var message: Int = 0
    @JvmField var wParam: Pointer? = null
    @JvmField var lParam: Pointer? = null
    @JvmField var time: Int = 0
    @JvmField var point: NativePoint = NativePoint()
    @JvmField var lPrivate: Int = 0
}

@Structure.FieldOrder("x", "y")
internal class NativePoint : Structure() {
    @JvmField var x: Int = 0
    @JvmField var y: Int = 0
}
