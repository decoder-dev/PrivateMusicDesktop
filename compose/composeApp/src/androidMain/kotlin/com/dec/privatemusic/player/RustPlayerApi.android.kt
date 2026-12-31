package com.dec.privatemusic.player

import android.content.Context
import java.util.concurrent.atomic.AtomicLong

private val sharedTransport by lazy { JniTransport() }
private val sharedApi by lazy { RustPlayerApi(sharedTransport) }

private class JniTransport : RustTransport {
    private val pointer = AtomicLong(RustPlayerApiJni.pm_engine_new(
        AndroidPlayerRuntime.applicationContext(), AndroidPlayerRuntime.dataPath(),
    ).also { if (it == 0L) throw PlayerException("Could not start engine", "internal") })

    override fun command(raw: String): String = RustPlayerApiJni.pm_engine_command(pointer.get(), raw)
        ?: throw PlayerException("Null engine response", "internal")
    override fun poll(): String? = RustPlayerApiJni.pm_engine_poll_event(pointer.get())
    override fun free() = RustPlayerApiJni.pm_engine_free(pointer.getAndSet(0L))
}

private val sharedPlayer by lazy {
    object : PlayerApi by sharedApi {
        // The Android process shares one engine with PlaybackService and survives activity recreation.
        override fun close() = Unit
    }
}

actual fun platformPlayerApi(): PlayerApi = sharedPlayer
fun platformPausePlayback() = sharedApi.pausePlayback()
fun platformResumePlayback() = sharedApi.resumePlayback()
actual fun platformSignIn(session: Session) = sharedApi.signIn(session)
actual fun platformSignOut() = sharedApi.signOut()
actual fun platformSessionState(): SessionState = sharedApi.sessionState()
internal actual fun platformUtcOffset(): Int = java.time.OffsetDateTime.now().offset.totalSeconds / 60
internal actual val desktopOutputSelection: Boolean = false
internal actual fun formatQueueHistoryDate(savedAt: Long): String =
    java.text.DateFormat.getDateTimeInstance(java.text.DateFormat.SHORT, java.text.DateFormat.SHORT).format(java.util.Date(savedAt))

actual fun platformCatalogApi(): CatalogApi = sharedApi

object RustPlayerApiJni {
    init {
        System.loadLibrary("private_music_engine")
    }

    @JvmStatic external fun pm_engine_new(context: Context, dataDir: String): Long
    @JvmStatic external fun pm_engine_free(pointer: Long)
    @JvmStatic external fun pm_engine_command(pointer: Long, raw: String): String?
    @JvmStatic external fun pm_engine_poll_event(pointer: Long): String?
}
