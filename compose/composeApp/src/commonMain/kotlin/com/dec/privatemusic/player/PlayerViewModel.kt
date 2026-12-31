package com.dec.privatemusic.player

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.contentOrNull

class PlayerViewModel(
    private val api: PlayerApi,
    scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
) {
    private val lifetime = SupervisorJob(scope.coroutineContext[Job])
    private val worker = CoroutineScope(scope.coroutineContext + lifetime)
    private val json = Json { ignoreUnknownKeys = true }
    private val mutableState = MutableStateFlow(PlayerState())
    private val mutableQueue = MutableStateFlow(QueueEvent())
    private val mutableHistory = MutableStateFlow(QueueHistoryPage(null))
    private val mutableAudio = MutableStateFlow(AudioPreferences())
    private val mutableOutputs = MutableStateFlow<List<String>>(emptyList())
    private val mutableEqualizer = MutableStateFlow<List<Float>?>(null)
    private val mutablePresets = MutableStateFlow(SoundPresetPage())
    private val mutablePresetBusy = MutableStateFlow(false)
    private val mutableTimer = MutableStateFlow(SleepTimer())
    private val mutableSpectrum = MutableStateFlow<List<Float>>(emptyList())
    private val mutableError = MutableStateFlow<String?>(null)
    private val started = MutableStateFlow(false)
    private val activeSession = MutableStateFlow<PlaybackSessionKey?>(null)
    private val sessionRevision = MutableStateFlow(0L)
    private var previousVolume = 1f
    private val actions = Channel<suspend () -> Unit>(64)
    private val invalidated = Channel<Unit>(Channel.CONFLATED)
    private val pending = MutableStateFlow(0)

    val state: StateFlow<PlayerState> = mutableState.asStateFlow()
    val queue: StateFlow<QueueEvent> = mutableQueue.asStateFlow()
    internal val historyPage = mutableHistory.asStateFlow()
    val audioPreferences = mutableAudio.asStateFlow()
    val outputDevices = mutableOutputs.asStateFlow()
    val equalizer = mutableEqualizer.asStateFlow()
    internal val soundPresetPage = mutablePresets.asStateFlow()
    val soundPresetBusy = mutablePresetBusy.asStateFlow()
    val sleepTimer = mutableTimer.asStateFlow()
    val spectrum = mutableSpectrum.asStateFlow()
    val error: StateFlow<String?> = mutableError.asStateFlow()

    init {
        // A single consumer orders UI submissions by enqueue time, not by launch scheduling.
        // Refresh notifications never fill this FIFO or evict user transport commands.
        worker.launch {
            while (isActive) select<Unit> {
                actions.onReceive { it() }
                invalidated.onReceive { refresh(pending.getAndUpdate { 0 }, sessionRevision.value) }
            }
        }
        lifetime.invokeOnCompletion { actions.cancel(); invalidated.cancel(); api.close() }
    }

    fun start(onSessionExpired: () -> Unit = {}) {
        if (!started.compareAndSet(false, true) || !lifetime.isActive) return
        worker.launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                api.events().collect { raw ->
                    val body = try { json.parseToJsonElement(raw) as? JsonObject } catch (_: IllegalArgumentException) { null }
                    if (body != null) when ((body["type"] as? JsonPrimitive)?.contentOrNull) {
                        // A delayed native event can arrive AFTER a successful UI command.
                        // It is an invalidation, never evidence that its payload is newer.
                        "queue" -> invalidate(QUEUE or STATE)
                        "sleep_timer" -> invalidate(TIMER)
                        "spectrum" -> {
                            val bands = body["bands"]?.let {
                                try { json.decodeFromJsonElement<List<Float>>(it) } catch (_: IllegalArgumentException) { null }
                            }
                            if (bands != null) mutableSpectrum.value = bands.take(128).map { if (it.isFinite()) it.coerceIn(0f, 1f) else 0f }
                        }
                        "error" -> (body["message"] as? JsonPrimitive)?.contentOrNull?.let { mutableError.value = it }
                        "session_expired" -> onSessionExpired()
                        else -> if (body.isPlayerStateEvent()) invalidate(STATE)
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (e: Exception) {
                mutableError.compareAndSet(null, e.message ?: "Не удалось получить события плеера.")
            }
        }
        invalidate(ALL)
    }

    fun bindSession(session: SessionState) {
        val key = session.playbackKey()
        val previous = activeSession.getAndUpdate { key }
        if (previous == null || previous == key) return
        sessionRevision.update { it + 1 }
        mutableQueue.value = QueueEvent()
        mutableState.value = PlayerState()
        mutableHistory.value = QueueHistoryPage(key)
        mutableTimer.value = SleepTimer()
        mutableSpectrum.value = emptyList()
        mutableError.value = null
        invalidate(ALL)
    }

    fun play(tracks: List<Track>, index: Int = 0) {
        if (index !in tracks.indices) return
        val copy = tracks.toList()
        run(STATE or QUEUE) { api.playTracks(copy, index) }
    }
    fun toggle() = run { api.toggle() }
    fun next() = run(STATE or QUEUE) { api.next() }
    fun previous() = run(STATE or QUEUE) { api.previous() }
    fun seek(seconds: Double) = seek(seconds, state.value.track?.key, state.value.queue_index)
    internal fun seek(seconds: Double, track: String?, index: Int?) {
        if (!seconds.isFinite() || track == null) return
        run {
            val current = api.state()
            if (current.track?.key == track && current.queue_index == index && current.duration.isFinite() && current.duration > 0) {
                api.seek(seconds.coerceIn(0.0, current.duration))
            }
        }
    }
    internal fun skipLongForm(delta: Int, expected: PlayerState) {
        if (!expected.supportsLongFormSkip || delta !in listOf(-30, 30)) return
        run {
            val current = api.state()
            if (current.supportsLongFormSkip && current.track?.key == expected.track?.key &&
                current.queue_index == expected.queue_index && current.position.isFinite()) {
                api.seek((current.position + delta).coerceIn(0.0, current.duration))
            }
        }
    }
    fun setVolume(volume: Float) {
        if (volume.isFinite()) run { api.setVolume(volume.coerceIn(0f, 1f)) }
    }
    fun jump(index: Int, shown: QueueEvent = queue.value) = queueEdit(shown) {
        if (index in shown.tracks.indices) api.jump(index)
    }
    fun toggleShuffle() = run(STATE or QUEUE) { api.setShuffle(!api.state().shuffle) }
    fun cycleRepeat() = run {
        api.setRepeat(when (api.state().repeat) {
            "off" -> "all"
            "all" -> "one"
            else -> "off"
        })
    }
    fun toggleMute() = run {
        val volume = api.state().volume
        if (volume > 0f) previousVolume = volume
        api.setVolume(if (volume > 0f) 0f else previousVolume)
    }
    fun playNext(track: Track) = run(STATE or QUEUE) { api.playNext(track) }
    fun playLast(track: Track) = run(STATE or QUEUE) { api.playLast(track) }
    fun moveUpcoming(index: Int, to: Int, shown: QueueEvent = queue.value) = queueEdit(shown) {
        val upcoming = shown.playbackIndices.drop(shown.currentPosition + 1)
        if (index != to && index in upcoming && to in upcoming) api.moveUpcoming(index, to)
    }
    fun removeFromQueue(index: Int, shown: QueueEvent = queue.value) = queueEdit(shown) {
        if (index in shown.tracks.indices) api.removeFromQueue(index)
    }
    fun clearUpcoming(shown: QueueEvent = queue.value) = queueEdit(shown) { api.clearUpcoming() }

    private fun queueEdit(shown: QueueEvent, edit: suspend () -> Unit) = run(STATE or QUEUE) {
        if (shown.stillMatches(api.queueSnapshot())) edit()
    }

    fun refreshQueueHistory(session: SessionState? = null) = readQueueHistory(session?.playbackKey() ?: activeSession.value)

    private fun readQueueHistory(key: PlaybackSessionKey?) {
        if (activeSession.value != null && activeSession.value != key) return
        val request = QueueHistoryPage(key, loading = true)
        mutableHistory.value = request
        if (!submit {
            if (mutableHistory.value === request) {
                val result = try {
                    QueueHistoryPage(key, entries = api.queueHistory().distinctBy { it.id })
                } catch (e: CancellationException) { throw e }
                catch (e: Exception) { QueueHistoryPage(key, error = e.message ?: "Не удалось загрузить историю очередей.") }
                mutableHistory.compareAndSet(request, result)
            }
        }) mutableHistory.compareAndSet(request, QueueHistoryPage(key, error = BUSY))
    }
    internal fun restoreQueue(id: String, shown: QueueHistoryPage) = run(STATE or QUEUE) {
        if (mutableHistory.value === shown && shown.entries.any { it.id == id } &&
            (activeSession.value == null || activeSession.value == shown.scope)) {
            api.restoreQueue(id)
            readQueueHistory(shown.scope)
        }
    }

    fun setTransitions(prefetch: Boolean? = null, gapless: Boolean? = null, crossfadeSeconds: Double? = null) = run(AUDIO) {
        val current = api.audioPreferences()
        api.setTransitions(prefetch ?: current.prefetch, gapless ?: current.gapless, crossfadeSeconds ?: current.crossfade_seconds)
    }
    fun setNormalization(on: Boolean) = run(AUDIO) { api.setNormalization(on) }
    fun setPlaybackPreferences(highQuality: Boolean? = null, advanceOnError: Boolean? = null) = run(AUDIO) {
        api.setPlaybackPreferences(highQuality, advanceOnError)
    }
    fun updateAudioProcessing(update: (AudioProcessing) -> AudioProcessing) = run(AUDIO) {
        api.setAudioProcessing(update(api.audioPreferences().processing))
    }
    fun refreshOutputDevices() = invalidate(OUTPUTS)
    fun refreshQueue() = invalidate(STATE or QUEUE)
    fun setOutputDevice(name: String?) = run(AUDIO or OUTPUTS) { api.setOutputDevice(name) }
    fun setEqualizer(gains: List<Float>?) = run(EQ) { api.setEqualizer(gains?.toList()) }
    fun refreshSoundPresets() = presetAction { }
    fun saveSoundPreset(name: String, onSaved: () -> Unit = {}) = presetAction(onSuccess = onSaved) { api.saveSoundPreset(name) }
    fun applySoundPreset(id: Long) = presetAction(refreshList = false, refreshAudio = true) { api.applySoundPreset(id) }
    fun renameSoundPreset(id: Long, name: String, onSaved: () -> Unit = {}) = presetAction(onSuccess = onSaved) { api.renameSoundPreset(id, name) }
    fun deleteSoundPreset(id: Long, onDeleted: () -> Unit = {}) = presetAction(onSuccess = onDeleted) { api.deleteSoundPreset(id) }
    fun importSoundPreset(document: String, onImported: () -> Unit = {}) = presetAction(onSuccess = onImported) { api.importSoundPreset(document) }
    fun exportSoundPreset(id: Long, deliver: (String) -> Unit) = presetAction(refreshList = false) { deliver(api.exportSoundPreset(id)) }

    /** Shares the command FIFO with equalizer commits, so a saved profile is
     * the authoritative settings after its preceding slider/toggle actions. */
    private fun presetAction(refreshList: Boolean = true, refreshAudio: Boolean = false, onSuccess: () -> Unit = {}, action: () -> Unit) {
        if (!mutablePresetBusy.compareAndSet(false, true)) return
        val revision = sessionRevision.value
        if (!submit {
            try {
                if (revision == sessionRevision.value && lifetime.isActive) {
                    mutablePresets.update { it.copy(error = null) }
                    action()
                    if (revision == sessionRevision.value && lifetime.isActive && refreshList) {
                        val fresh = api.soundPresets()
                        if (revision == sessionRevision.value && lifetime.isActive) mutablePresets.value = SoundPresetPage(fresh, loaded = true)
                    }
                    if (refreshAudio) refresh(AUDIO or EQ, revision)
                    if (revision == sessionRevision.value && lifetime.isActive) onSuccess()
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                if (revision == sessionRevision.value) mutablePresets.update { it.copy(error = failure.message ?: "Не удалось выполнить действие с пресетом.") }
            } finally {
                mutablePresetBusy.value = false
            }
        }) {
            mutablePresetBusy.value = false
            mutablePresets.update { it.copy(error = BUSY) }
        }
    }
    fun refreshSleepTimer() = invalidate(TIMER)
    fun setSleepTimer(seconds: Long?, endOfTrack: Boolean = false) = run(TIMER) { api.setSleepTimer(seconds, endOfTrack) }
    fun extendSleepTimer() = run(TIMER) {
        // Read at dispatch time, not the remaining value sampled when the dialog opened.
        val current = api.sleepTimer()
        val remaining = current.remaining ?: return@run
        if (!current.end_of_track && remaining in 1 until 86_400L) {
            api.setSleepTimer((remaining + 900).coerceAtMost(86_400L), false)
        }
    }
    fun setVisualizer(on: Boolean) = run(0, userAction = false) {
        api.setVisualizer(on)
        if (!on) mutableSpectrum.value = emptyList()
    }
    fun playRadio(source: JsonObject, tracks: List<Track>, index: Int, nextOffset: Int?) {
        if (index !in tracks.indices) return
        val copy = tracks.toList()
        run(STATE or QUEUE) { api.playRadio(source, copy, index, nextOffset) }
    }

    private fun invalidate(mask: Int) {
        if (!lifetime.isActive) return
        pending.update { it or mask }
        invalidated.trySend(Unit)
    }

    private fun submit(block: suspend () -> Unit): Boolean {
        if (!lifetime.isActive) return false
        return actions.trySend(block).isSuccess
    }

    private fun run(mask: Int = STATE, userAction: Boolean = true, action: suspend () -> Unit) {
        val revision = sessionRevision.value
        if (!submit {
            if (revision == sessionRevision.value) {
                if (userAction) mutableError.value = null
                try { action() }
                catch (e: CancellationException) { throw e }
                catch (e: Exception) {
                    if (revision == sessionRevision.value) mutableError.value = e.message ?: "Не удалось выполнить действие."
                }
                refresh(mask, revision)
            }
        } && lifetime.isActive) mutableError.value = BUSY
    }

    private suspend fun refresh(mask: Int, revision: Long) {
        suspend fun <T> read(bit: Int, flow: MutableStateFlow<T>, value: suspend () -> T) {
            if ((mask and bit) == 0 || !lifetime.isActive || revision != sessionRevision.value) return
            try {
                val next = value()
                if (lifetime.isActive && revision == sessionRevision.value) flow.value = next
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                if (revision == sessionRevision.value) mutableError.compareAndSet(null, e.message ?: "Не удалось обновить плеер.")
            }
        }
        read(STATE, mutableState) { api.state() }
        read(QUEUE, mutableQueue) { api.queueSnapshot() }
        read(TIMER, mutableTimer) { api.sleepTimer() }
        read(AUDIO, mutableAudio) { api.audioPreferences() }
        read(EQ, mutableEqualizer) {
            api.equalizer()?.takeIf { gains -> gains.size == 10 && gains.all { it.isFinite() && it in -12f..12f } }
        }
        read(OUTPUTS, mutableOutputs) { api.outputDevices().distinct() }
    }

    fun close() { lifetime.cancel() }

    private companion object {
        const val STATE = 1
        const val QUEUE = 2
        const val TIMER = 4
        const val AUDIO = 8
        const val EQ = 16
        const val OUTPUTS = 32
        const val ALL = STATE or QUEUE or TIMER or AUDIO or EQ
        const val BUSY = "Плеер занят. Повтори действие."
    }
}
