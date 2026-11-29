package com.dec.privatemusic.desktop

import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.WindowState
import androidx.compose.ui.window.singleWindowApplication
import com.dec.privatemusic.player.PlayerViewModel
import com.dec.privatemusic.player.SessionViewModel
import com.dec.privatemusic.player.platformPlayerApi
import com.dec.privatemusic.player.platformCatalogApi
import java.awt.FileDialog
import java.awt.Frame
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import com.dec.privatemusic.ui.PrivateMusicApp

fun main() = singleWindowApplication(title = "Private Music", state = WindowState(size = DpSize(1080.dp, 720.dp))) {
    val api = remember { platformPlayerApi() }
    val viewModel = remember(api) { PlayerViewModel(api) }
    val session = remember { SessionViewModel() }
    val scope = rememberCoroutineScope()
    val mediaKeys = remember(api) { DesktopMediaKeys(api) }
    DisposableEffect(mediaKeys) {
        mediaKeys.start()
        onDispose { mediaKeys.close() }
    }
    PrivateMusicApp(
        viewModel = viewModel,
        sessionViewModel = session,
        onLogin = null,
        onImportLocalAudio = { finished ->
            val chosen = pickFiles(window, "Импортировать аудио", multiple = true)
            scope.launch {
                val failed = withContext(Dispatchers.IO) {
                    val catalog = platformCatalogApi()
                    chosen.count { file -> runCatching { catalog.importLocalAudio(file.absolutePath, file.name) }.isFailure }
                }
                finished(if (failed == 0) null else "Не удалось импортировать файлов: $failed.")
            }
        },
        onPickLrc = { finished ->
            val chosen = pickFiles(window, "Импортировать LRC", multiple = false).firstOrNull()
            scope.launch {
                val result = withContext(Dispatchers.IO) {
                    runCatching {
                        chosen?.inputStream()?.use { input ->
                            val bytes = input.readNBytes(256 * 1024 + 1)
                            require(bytes.size <= 256 * 1024) { "LRC должен быть не больше 256 КБ." }
                            bytes.decodeToString()
                        }
                    }
                }
                finished(result)
            }
        },
        onLogout = {
            com.dec.privatemusic.player.platformSignOut()
            session.refresh()
        },
    )
}

private fun pickFiles(window: Frame, title: String, multiple: Boolean): Array<File> {
    val picker = FileDialog(window, title, FileDialog.LOAD)
    return try {
        picker.isMultipleMode = multiple
        picker.isVisible = true
        picker.files
    } finally {
        picker.dispose()
    }
}
