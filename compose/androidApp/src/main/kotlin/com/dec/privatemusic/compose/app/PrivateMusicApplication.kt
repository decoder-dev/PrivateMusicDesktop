package com.dec.privatemusic.compose.app

import android.app.Application
import com.dec.privatemusic.player.AndroidPlayerRuntime
import com.dec.privatemusic.player.platformPlayerApi
import com.dec.privatemusic.player.platformSignIn
import com.dec.privatemusic.player.platformSignOut

class PrivateMusicApplication : Application() {
    internal val accounts by lazy { AccountActions(
        signIn = { session -> playback.changeAccount { platformSignIn(session) } },
        signOut = { playback.changeAccount { platformSignOut() } },
    ) }
    internal val playbackForeground = ForegroundGate()
    private val engine = lazy { AndroidPlayback(platformPlayerApi(), AndroidOutput(this, playbackForeground)) }
    internal val playback by engine

    internal fun mediaServiceDestroyed(lease: Long) {
        if (engine.isInitialized()) playback.serviceDestroyed(lease)
    }

    override fun onCreate() {
        super.onCreate()
        AndroidPlayerRuntime.initialize(this)
        // The native Android SecretStore reads its Keystore once. Do not reapply a
        // second, possibly expired copy from an Activity or login result.
    }
}
