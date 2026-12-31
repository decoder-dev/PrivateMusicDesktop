package com.dec.privatemusic.compose.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.media.AudioManager
import android.media.MediaMetadata
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.net.Uri
import android.os.Build
import android.os.IBinder
import android.os.SystemClock
import com.dec.privatemusic.player.PlayerState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.util.UUID
import kotlin.math.abs

/** Android 26+ system transport. Native events only invalidate; only a fresh snapshot is displayed. */
class PlaybackService : Service() {
    private val app get() = application as PrivateMusicApplication
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val refresh = Channel<Unit>(Channel.CONFLATED)
    private val instance = UUID.randomUUID().toString()
    private lateinit var session: MediaSession
    private lateinit var notifications: NotificationManager
    private var inFlight = 0
    private var startId = 0
    private var isForeground = false
    private var idleSince: Long? = null
    private var last: PlayerState? = null
    private var shownControl: String? = null
    private var lastPublishedAt = 0L
    private var picture: Bitmap? = null
    private var pictureTask: Job? = null
    private var artRevision = 0L
    private var notificationKey: List<Any?>? = null

    private val noisy = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action == AudioManager.ACTION_AUDIO_BECOMING_NOISY) dispatch { it.suppress() }
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        notifications = getSystemService(NotificationManager::class.java)
        notifications.createNotificationChannel(NotificationChannel(CHANNEL_ID, "Воспроизведение", NotificationManager.IMPORTANCE_LOW).apply {
            setShowBadge(false)
        })
        session = MediaSession(this, "PrivateMusic").apply {
            setCallback(object : MediaSession.Callback() {
                override fun onPlay() = button(PLAY)
                override fun onPause() = button(PAUSE)
                override fun onSkipToNext() = button(NEXT)
                override fun onSkipToPrevious() = button(PREVIOUS)
                override fun onSeekTo(pos: Long) = button(SEEK, pos)
                override fun onStop() = stopSession()
            })
            setSessionActivity(openApplication())
            isActive = true
        }
        val filter = IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY)
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(noisy, filter, RECEIVER_NOT_EXPORTED)
        else @Suppress("UnspecifiedRegisterReceiverFlag") registerReceiver(noisy, filter)

        scope.launch {
            for (ignored in refresh) {
                if (startId == 0) continue
                try {
                    val view = withContext(Dispatchers.IO) { app.playback.presentation() }
                    update(view)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    // A broken/closed engine must not leave the previous account's metadata visible.
                    clearAndStop()
                } catch (_: LinkageError) {
                    clearAndStop()
                }
                delay(120)
            }
        }
        scope.launch(Dispatchers.IO) {
            try { app.playback.events().collect { raw ->
                val event = runCatching { Json.parseToJsonElement(raw) as? JsonObject }.getOrNull()
                val type = (event?.get("type") as? JsonPrimitive)?.content
                if (type == "session_expired") app.playback.invalidateAccountControls()
                if (type == "state" || type == "queue" || type == "session_expired" || (type == null && event?.containsKey("status") == true)) {
                    refresh.trySend(Unit)
                }
            } } catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { /* the periodic authoritative snapshot is sufficient */ }
            catch (_: LinkageError) { /* the foreground launch path will stop cleanly */ }
        }
        scope.launch {
            while (true) {
                refresh.trySend(Unit)
                delay(if (last?.active == true || last?.track == null) 1_000 else 5_000)
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        this.startId = startId
        val action = intent?.action
        // Every startForegroundService / getForegroundService intent must be honored promptly.
        // Do not wait on JNI, the native decoder, the network, or cached artwork.
        if (!isForeground) {
            session.setMetadata(null)
            session.setPlaybackState(null)
            notificationKey = null
            promote(makeNotification(PlayerState()))
        }
        app.playbackForeground.enter(this)
        if (action != ENSURE && intent?.getStringExtra(INSTANCE) == instance) {
            val expected = intent.getStringExtra(EXPECTED)
            if (expected != null && action in listOf(PLAY, PAUSE, NEXT, PREVIOUS)) {
                dispatch { it.transport(action!!, expected) }
            }
        }
        refresh.trySend(Unit)
        return START_NOT_STICKY
    }

    private fun dispatch(block: suspend (AndroidPlayback) -> Unit) {
        inFlight++
        scope.launch {
            try { withContext(Dispatchers.IO) { block(app.playback) } }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { /* A denied start/focus leaves the session paused. */ }
            finally { inFlight--; refresh.trySend(Unit) }
        }
    }

    private fun button(action: String, position: Long = 0L) {
        val expected = shownControl ?: return
        dispatch { it.transport(action, expected, position) }
    }

    private fun stopSession() {
        val expected = shownControl ?: return
        dispatch { playback ->
            playback.stopSession(expected)?.let { lease ->
                withContext(Dispatchers.Main.immediate) { clearAndStop(lease) }
            }
        }
    }

    private fun update(view: Presentation) {
        val now = SystemClock.elapsedRealtime()
        val state = view.state
        val prev = last
        val active = state.active || view.waiting
        // A start newer than the IO snapshot wins over a stale demotion.
        if (!active && (inFlight != 0 || app.playbackForeground.revision() != view.lease)) {
            refresh.trySend(Unit)
            return
        }
        last = state
        if (state.track == null && !active) {
            clearAndStop(view.lease)
            return
        }
        if (shownControl != view.controlKey || prev?.track?.artwork_url != state.track?.artwork_url) {
            picture = null
            pictureTask?.cancel()
            val revision = ++artRevision
            val url = state.track?.artwork_url
            if (url != null) pictureTask = scope.launch {
                val bitmap = withContext(Dispatchers.IO) { readMediaCover(url) }
                if (bitmap != null && artRevision == revision) {
                    picture = bitmap
                    // Reconcile against a fresh native snapshot before publishing a late cover.
                    notificationKey = null
                    refresh.trySend(Unit)
                }
            }
        }
        shownControl = view.controlKey
        val key = listOf(view.controlKey, state.track?.title, state.track?.artist, state.track?.album_title,
            state.track?.artwork_url, state.status, state.can_next, durationMs(state.duration), picture)
        val changed = notificationKey != key
        val position = positionMs(state.position, state.duration)
        val estimated = if (prev?.status == "playing") positionMs(prev.position, prev.duration) + (now - lastPublishedAt) else null
        // Periodic re-anchoring also lets simple platform controllers read real progress
        // without relying indefinitely on their own elapsed-time extrapolation.
        if (changed || (estimated != null && (abs(position - estimated) > 1_000 || now - lastPublishedAt >= 5_000)) ||
            (estimated == null && (prev == null || position != positionMs(prev.position, prev.duration)))) {
            publishSession(state, position, now, changed)
            lastPublishedAt = now
        } else {
            // Keep the baseline paired with the timestamp used to extrapolate media progress.
            last = prev
        }
        val notification = if (changed || !isForeground && active) makeNotification(state) else null
        if (active) {
            idleSince = null
            if (!isForeground) {
                // Starting on demand must go through the platform's explicit FGS launch path.
                if (notification != null) {
                    promote(notification)
                    app.playbackForeground.enter(this)
                }
            } else if (notification != null) notifications.notify(NOTIFICATION_ID, notification)
        } else {
            if (isForeground) {
                if (!app.playbackForeground.ifCurrent(view.lease) {
                    app.playbackForeground.leave(this)
                    stopForeground(STOP_FOREGROUND_DETACH)
                    isForeground = false
                }) return
            }
            if (idleSince == null) idleSince = now
            if (now - (idleSince ?: now) >= PAUSED_KEEP_MS) {
                clearAndStop(view.lease)
                return
            }
            if (notification != null) notifications.notify(NOTIFICATION_ID, notification)
        }
        notificationKey = key
    }

    private fun publishSession(state: PlayerState, position: Long, now: Long, metadata: Boolean) {
        val track = state.track
        if (metadata) session.setMetadata(MediaMetadata.Builder()
            .putString(MediaMetadata.METADATA_KEY_TITLE, track?.title ?: "Private Music")
            .putString(MediaMetadata.METADATA_KEY_ARTIST, track?.artist.orEmpty())
            .putString(MediaMetadata.METADATA_KEY_ALBUM, track?.album_title.orEmpty())
            .putLong(MediaMetadata.METADATA_KEY_DURATION, durationMs(state.duration))
            .apply { picture?.let { putBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART, it) } }.build())
        var actions = PlaybackState.ACTION_PLAY_PAUSE or PlaybackState.ACTION_PLAY or PlaybackState.ACTION_PAUSE or
            PlaybackState.ACTION_SKIP_TO_PREVIOUS or PlaybackState.ACTION_STOP
        if (state.can_next) actions = actions or PlaybackState.ACTION_SKIP_TO_NEXT
        if (state.duration.isFinite() && state.duration > 0) actions = actions or PlaybackState.ACTION_SEEK_TO
        val native = when (state.status) {
            "playing" -> PlaybackState.STATE_PLAYING
            "loading", "buffering" -> PlaybackState.STATE_BUFFERING
            else -> if (track != null) PlaybackState.STATE_PAUSED else PlaybackState.STATE_NONE
        }
        session.setPlaybackState(PlaybackState.Builder().setActions(if (track == null) 0 else actions)
            .setState(native, position, if (native == PlaybackState.STATE_PLAYING) 1f else 0f, now).build())
    }

    private fun openApplication(): PendingIntent = PendingIntent.getActivity(this, 0,
        Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)

    private fun makeNotification(state: PlayerState): Notification {
        val builder = Notification.Builder(this, CHANNEL_ID).setSmallIcon(android.R.drawable.ic_media_play)
            .setContentTitle(state.track?.title ?: "Private Music").setContentText(state.track?.artist)
            .setLargeIcon(picture.takeIf { state.track != null }).setContentIntent(openApplication()).setCategory(Notification.CATEGORY_TRANSPORT)
            .setOnlyAlertOnce(true).setOngoing(state.active)
        val style = Notification.MediaStyle().setMediaSession(session.sessionToken)
        val expected = shownControl.takeIf { state.track != null }
        if (expected != null) {
            fun add(action: String, icon: Int, label: String) {
                val intent = Intent(this, PlaybackService::class.java).setAction(action)
                    .setData(Uri.Builder().scheme("privatemusic-control").authority(instance)
                        .appendPath(action).appendPath(expected).build())
                    .putExtra(INSTANCE, instance).putExtra(EXPECTED, expected)
                val pending = PendingIntent.getForegroundService(this, 0, intent, PendingIntent.FLAG_IMMUTABLE)
                builder.addAction(Notification.Action.Builder(android.graphics.drawable.Icon.createWithResource(this, icon), label, pending).build())
            }
            add(PREVIOUS, android.R.drawable.ic_media_previous, "Предыдущий")
            if (state.active) add(PAUSE, android.R.drawable.ic_media_pause, "Пауза")
            else add(PLAY, android.R.drawable.ic_media_play, "Играть")
            if (state.can_next) add(NEXT, android.R.drawable.ic_media_next, "Следующий")
            style.setShowActionsInCompactView(*(if (state.can_next) intArrayOf(0, 1, 2) else intArrayOf(0, 1)))
        }
        return builder.setStyle(style).build()
    }

    private fun promote(notification: Notification) {
        if (Build.VERSION.SDK_INT >= 29) startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK)
        else startForeground(NOTIFICATION_ID, notification)
        isForeground = true
    }

    private fun clearAndStop(lease: Long = app.playbackForeground.revision()) {
        app.playbackForeground.ifCurrent(lease) {
            if (stopSelfResult(startId)) {
                app.playbackForeground.leave(this)?.let(app::mediaServiceDestroyed)
                stopForeground(STOP_FOREGROUND_REMOVE)
                notifications.cancel(NOTIFICATION_ID)
                isForeground = false
                session.setMetadata(null)
                session.setPlaybackState(null)
                shownControl = null
            }
        }
    }

    override fun onDestroy() {
        scope.cancel()
        app.playbackForeground.leave(this)?.let(app::mediaServiceDestroyed)
        unregisterReceiver(noisy)
        session.release()
        notifications.cancel(NOTIFICATION_ID)
        super.onDestroy()
    }

    companion object {
        private const val CHANNEL_ID = "private_music_playback"
        private const val NOTIFICATION_ID = 41
        private const val PAUSED_KEEP_MS = 120_000L
        private const val INSTANCE = "instance"
        private const val EXPECTED = "track"
        internal const val ENSURE = "com.dec.privatemusic.media.ENSURE"
        internal const val PLAY = "com.dec.privatemusic.media.PLAY"
        internal const val PAUSE = "com.dec.privatemusic.media.PAUSE"
        internal const val NEXT = "com.dec.privatemusic.media.NEXT"
        internal const val PREVIOUS = "com.dec.privatemusic.media.PREVIOUS"
        internal const val SEEK = "com.dec.privatemusic.media.SEEK"
    }
}

internal fun durationMs(seconds: Double): Long =
    if (seconds.isFinite() && seconds > 0) (seconds * 1000).toLong() else 0L

internal fun positionMs(position: Double, duration: Double): Long =
    if (duration.isFinite() && duration > 0) durationMs(position).coerceAtMost(durationMs(duration)) else durationMs(position)
