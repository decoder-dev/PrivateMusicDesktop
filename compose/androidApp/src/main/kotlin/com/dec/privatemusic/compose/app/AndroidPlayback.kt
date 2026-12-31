package com.dec.privatemusic.compose.app

import android.content.Context
import android.content.Intent
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import com.dec.privatemusic.player.PlayerApi
import com.dec.privatemusic.player.PlayerState
import com.dec.privatemusic.player.Track
import com.dec.privatemusic.player.platformPausePlayback
import com.dec.privatemusic.player.platformResumePlayback
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonObject

/** Small boundary around Android's audio focus and foreground-service contracts. */
internal interface PlaybackOutput {
    suspend fun prepare()
    fun request(onLoss: () -> Unit): (() -> Unit)?
    fun now(): Long
    fun revision(): Long
}

internal class AndroidOutput(private val context: Context, private val foreground: ForegroundGate) : PlaybackOutput {
    override fun now() = SystemClock.elapsedRealtime()
    override fun revision() = foreground.revision()

    override suspend fun prepare() {
        // A target-35+ app must be topmost or already running a foreground service
        // when requesting audio focus. Service launch and promotion are asynchronous.
        foreground.awaitReady {
            try { context.startForegroundService(Intent(context, PlaybackService::class.java).setAction(PlaybackService.ENSURE)) }
            catch (_: IllegalStateException) { throw IllegalStateException("Откройте плеер, чтобы запустить воспроизведение.") }
            catch (_: SecurityException) { throw IllegalStateException("Система не разрешила запуск медиасервиса.") }
        }
    }

    override fun request(onLoss: () -> Unit): (() -> Unit)? {
        val audio = context.getSystemService(AudioManager::class.java)
        val request = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
            .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build())
            .setWillPauseWhenDucked(true)
            .setOnAudioFocusChangeListener({ change ->
                if (change == AudioManager.AUDIOFOCUS_LOSS || change == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT ||
                    change == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK) onLoss()
            }, Handler(Looper.getMainLooper()))
            .build()
        if (audio.requestAudioFocus(request) != AudioManager.AUDIOFOCUS_REQUEST_GRANTED) return null
        return { audio.abandonAudioFocusRequest(request) }
    }
}

/** Users can start from Compose or system transport controls. Both pass through the same gate. */
internal class AndroidPlayback(
    private val engine: PlayerApi,
    private val output: PlaybackOutput,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
    private val nativePause: () -> Unit = ::platformPausePlayback,
    private val nativeResume: () -> Unit = ::platformResumePlayback,
) : PlayerApi by engine {
    private val changes = Mutex()
    private var accountRevision = 0L
    private var focusTag: Any? = null
    private var abandon: (() -> Unit)? = null
    private var awaitingUntil = 0L

    private suspend fun acquire() {
        output.prepare()
        if (abandon == null) {
            val tag = Any()
            val release = output.request {
                scope.launch {
                    changes.withLock {
                        // A late loss from a retired request cannot pause a new user action.
                        if (focusTag === tag) try { pauseLocked() } catch (_: Exception) { /* closed engine */ }
                    }
                }
            } ?: throw IllegalStateException("Другая программа заняла аудиовыход.")
            focusTag = tag
            abandon = release
        }
        // Native resume can acknowledge before its decoder posts Playing.
        awaitingUntil = output.now() + 2_000
    }

    private fun releaseFocus() {
        val release = abandon
        abandon = null
        focusTag = null
        awaitingUntil = 0L
        release?.invoke()
    }

    private fun pauseLocked() {
        try { nativePause() } finally { releaseFocus() }
    }

    private suspend fun start(command: suspend () -> Unit) {
        acquire()
        try {
            command()
        } catch (error: Throwable) {
            if (runCatching { engine.state().active }.getOrNull() != true) releaseFocus()
            throw error
        }
    }

    override suspend fun playTracks(tracks: List<Track>, index: Int) = changes.withLock {
        if (index in tracks.indices) start { engine.playTracks(tracks, index) }
    }
    override suspend fun playRadio(source: JsonObject, tracks: List<Track>, index: Int, nextOffset: Int?) = changes.withLock {
        if (index in tracks.indices) start { engine.playRadio(source, tracks, index, nextOffset) }
    }
    override suspend fun toggle() = changes.withLock {
        val current = engine.state()
        if (current.active) pauseLocked() else if (current.track != null) start { nativeResume() }
    }
    override suspend fun next() = changes.withLock {
        if (engine.state().can_next) start { engine.next() }
    }
    override suspend fun previous() = changes.withLock {
        if (engine.state().track != null) start { engine.previous() }
    }
    override suspend fun jump(index: Int) = changes.withLock {
        if (index in 0 until engine.state().queue_len) start { engine.jump(index) }
    }
    override suspend fun playNext(track: Track) = changes.withLock {
        if (engine.state().queue_len == 0) start { engine.playNext(track) } else engine.playNext(track)
    }
    override suspend fun playLast(track: Track) = changes.withLock {
        if (engine.state().queue_len == 0) start { engine.playLast(track) } else engine.playLast(track)
    }
    override suspend fun removeFromQueue(index: Int) = changes.withLock {
        val before = engine.state()
        if (index == before.queue_index && before.queue_len > 1) start { engine.removeFromQueue(index) }
        else engine.removeFromQueue(index)
    }

    /** Notification buttons are scoped to a track + queue slot. PLAY/PAUSE never toggle. */
    suspend fun transport(action: String, expected: String?, seekMs: Long = 0L) = changes.withLock {
        val current = engine.state()
        if (current.track == null || (expected != null && expected != current.controlKey(accountRevision))) return@withLock
        when (action) {
            PlaybackService.PLAY -> if (!current.active) start { nativeResume() }
            PlaybackService.PAUSE -> pauseLocked()
            PlaybackService.NEXT -> if (current.can_next) start { engine.next() }
            PlaybackService.PREVIOUS -> start { engine.previous() }
            PlaybackService.SEEK -> if (current.duration.isFinite() && current.duration > 0) {
                engine.seek((seekMs / 1000.0).coerceIn(0.0, current.duration))
            }
        }
    }

    /** Serialize explicit account transitions with system commands. A new account can queue
     * the same track at the same slot; its old notification still must not control it. */
    suspend fun changeAccount(change: () -> Unit) = changes.withLock {
        accountRevision++
        try { change() } finally {
            if (runCatching { engine.state().active }.getOrNull() != true) releaseFocus()
        }
    }

    /** Even a delayed expiry notice may invalidate controls, but never changes disk or auth. */
    suspend fun invalidateAccountControls() = changes.withLock { accountRevision++; Unit }

    suspend fun stopSession(expected: String): Long? = changes.withLock {
        val state = engine.state()
        if (expected != state.controlKey(accountRevision)) return@withLock null
        pauseLocked()
        if (state.duration.isFinite() && state.duration > 0) engine.seek(0.0)
        output.revision()
    }

    suspend fun suppress() = changes.withLock { pauseLocked() }

    fun serviceDestroyed(lease: Long) {
        scope.launch {
            changes.withLock {
                // Unexpected service death must never leave native audio playing without a
                // foreground owner. Do not pause a new user play that has already reacquired it.
                if (abandon != null && output.revision() == lease) {
                    try { pauseLocked() } catch (_: Exception) { /* closed engine */ }
                }
            }
        }
    }

    suspend fun presentation(): Presentation = changes.withLock {
        val current = engine.state()
        if (current.active) awaitingUntil = 0L
        val waiting = abandon != null && output.now() < awaitingUntil
        if (!current.active && !waiting) releaseFocus()
        Presentation(current, waiting, output.revision(), current.controlKey(accountRevision))
    }
}

internal data class Presentation(val state: PlayerState, val waiting: Boolean, val lease: Long, val controlKey: String?)
internal val PlayerState.active: Boolean get() = status == "playing" || status == "loading" || status == "buffering"
internal fun PlayerState.controlKey(account: Long): String? = track?.let { "$account:${it.key}:${queue_index ?: -1}" }

/** No JNI call from the service's launch deadline path. Only the current service can demote. */
internal class ForegroundGate {
    private var owner: Any? = null
    private var version = 0L

    @Synchronized fun revision(): Long = version

    @Synchronized fun ifCurrent(lease: Long, operation: () -> Unit): Boolean {
        if (lease != version) return false
        operation()
        return true
    }
    private var pending: CompletableDeferred<Unit>? = null

    suspend fun awaitReady(launch: () -> Unit) {
        val ticket = synchronized(this) {
            version++
            if (owner != null) return
            pending ?: CompletableDeferred<Unit>().also {
                pending = it
                try { launch() } catch (error: Throwable) { pending = null; throw error }
            }
        }
        // One cancelled waiter must not detach the ticket still awaited by other callers.
        if (withTimeoutOrNull(5_000) { ticket.await(); true } != true) {
            synchronized(this) { if (pending === ticket) pending = null }
            throw IllegalStateException("Не удалось запустить сервис воспроизведения.")
        }
    }

    @Synchronized fun enter(service: Any) {
        owner = service
        pending?.complete(Unit)
        pending = null
    }

    @Synchronized fun leave(service: Any): Long? {
        if (owner !== service) return null
        owner = null
        return version
    }
}
