package com.dec.privatemusic.compose.app

import com.dec.privatemusic.player.Session
import com.dec.privatemusic.player.platformSignIn
import com.dec.privatemusic.player.platformSignOut
import java.util.UUID
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch

/** Only an opaque ID may cross ActivityResultRegistry, framework state or saved task records. */
internal class OneShotLogin<T : Any> {
    private var attempt: String? = null
    private var value: T? = null

    @Synchronized fun begin(): String = UUID.randomUUID().toString().also { attempt = it; value = null }
    @Synchronized fun hasPending(): Boolean = attempt != null
    @Synchronized fun active(id: String?): Boolean = id != null && id == attempt
    @Synchronized fun offer(id: String?, result: T): Boolean {
        if (!active(id) || value != null) return false
        value = result
        return true
    }
    @Synchronized fun take(id: String?): T? {
        if (!active(id)) return null
        return value.also { reset() }
    }
    @Synchronized fun cancel(id: String?) { if (active(id)) reset() }
    @Synchronized fun reset() { attempt = null; value = null }
}

/** User-triggered mutations survive Activity recreation and execute in submission order, off the UI thread. */
internal class AccountActions(
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
    private val signIn: suspend (Session) -> Unit = ::platformSignIn,
    private val signOut: suspend () -> Unit = ::platformSignOut,
) {
    val handoff = OneShotLogin<Session>()
    private val requests = Channel<Pair<suspend () -> Unit, CompletableDeferred<Boolean>>>(Channel.UNLIMITED)

    init {
        scope.launch {
            for ((action, result) in requests) {
                try { action(); result.complete(true) }
                catch (_: Exception) { result.complete(false) }
                catch (_: LinkageError) { result.complete(false) }
            }
        }
    }

    private fun submit(action: suspend () -> Unit): Deferred<Boolean> = CompletableDeferred<Boolean>().also { answer ->
        if (requests.trySend(action to answer).isFailure) answer.complete(false)
    }

    @Synchronized fun accept(id: String?): Deferred<Boolean>? {
        val session = handoff.take(id) ?: return null
        return submit { signIn(session) }
    }

    @Synchronized fun logout(): Deferred<Boolean> {
        handoff.reset()
        return submit(signOut)
    }
}
