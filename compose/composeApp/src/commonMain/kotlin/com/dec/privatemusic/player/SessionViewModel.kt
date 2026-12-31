package com.dec.privatemusic.player

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

class SessionViewModel(
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
    private val load: suspend () -> SessionState = { platformSessionState() },
) {
    private val mutableState = MutableStateFlow(SessionState())
    val state: StateFlow<SessionState> = mutableState.asStateFlow()
    private val revision = MutableStateFlow(0L)
    private val requests = Channel<Unit>(Channel.CONFLATED)

    init {
        scope.launch {
            for (request in requests) {
                val started = revision.value
                val result = try {
                    load()
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    continue
                }
                // Native session/profile calls can finish after a subsequent
                // refresh requested by login or logout. Publish only the latest.
                if (revision.value == started) mutableState.value = result
            }
        }
    }

    fun start() {
        if (mutableState.value.signed_in) return
        refresh()
    }

    fun refresh() {
        revision.update { it + 1 }
        requests.trySend(Unit)
    }

    fun close() {
        requests.close()
        scope.cancel()
    }
}
