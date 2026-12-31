package com.dec.privatemusic.desktop

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyShortcut
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.FrameWindowScope
import androidx.compose.ui.window.MenuBar
import androidx.compose.ui.window.MenuBarScope
import androidx.compose.ui.window.Window
import androidx.compose.ui.window.application
import androidx.compose.ui.window.rememberWindowState
import com.dec.privatemusic.player.*
import com.dec.privatemusic.ui.PrivateMusicApp
import java.awt.FileDialog
import java.awt.Frame
import java.io.File
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private sealed interface Startup {
    data object Loading : Startup
    data class Ready(val api: PlayerApi, val player: PlayerViewModel) : Startup
    data class Failed(val message: String) : Startup
}

fun main() = launchDesktop(::platformPlayerApi)

internal fun launchDesktop(loadPlayer: () -> PlayerApi, exitOnClose: Boolean = true) = application(exitProcessOnExit = exitOnClose) {
    var title by remember { mutableStateOf(APP_TITLE) }
    Window(onCloseRequest = ::exitApplication, title = title, state = rememberWindowState(width = 1080.dp, height = 720.dp)) {
        // Loading JNA, restoring the local DB and opening the OS credential store can all block.
        val startup by produceState<Startup>(Startup.Loading) {
            var created: PlayerViewModel? = null
            try {
                value = withContext(Dispatchers.IO) {
                    val api = loadPlayer()
                    val player = PlayerViewModel(api)
                    created = player
                    Startup.Ready(api, player)
                }
                awaitCancellation()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: LinkageError) {
                value = Startup.Failed("Не удалось загрузить аудиодвижок. Установи сборку для своей системы и архитектуры.")
            } catch (_: Exception) {
                value = Startup.Failed("Не удалось запустить аудиодвижок. Закрой приложение и попробуй снова.")
            } finally {
                // Also owns an engine whose background init completed after the window already closed.
                // PlayerViewModel.close cancels one lifetime; closing from the UI too is idempotent.
                created?.close()
            }
        }
        when (val state = startup) {
            is Startup.Ready -> DesktopPlayer(state.api, state.player) { title = it }
            else -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Text((state as? Startup.Failed)?.message ?: "Открываем плеер…")
            }
        }
    }
}

@Composable
private fun FrameWindowScope.DesktopPlayer(api: PlayerApi, player: PlayerViewModel, setTitle: (String) -> Unit) {
    val session = remember { SessionViewModel() }
    val scope = rememberCoroutineScope()
    val shown by remember(player) { player.state.map { it.desktopPlayback() }.distinctUntilChanged() }
        .collectAsState(DesktopPlayback())
    val owner by remember(session) { session.state.map { it.playbackKey() }.distinctUntilChanged() }
        .collectAsState(session.state.value.playbackKey())
    fun dispatch(command: MediaCommand) {
        val current = player.state.value
        if (current.track == null) return
        when (command) {
            MediaCommand.Toggle -> player.toggle()
            MediaCommand.Next -> if (current.can_next) player.next()
            MediaCommand.Previous -> player.previous()
        }
    }
    val mediaKeys = remember(player, session) {
        DesktopMediaKeys(submit = { command, expected ->
            if (session.state.value.playbackKey() == expected) dispatch(command)
        })
    }
    LaunchedEffect(mediaKeys, owner, shown.wantsGlobalKeys) { mediaKeys.update(owner.takeIf { shown.wantsGlobalKeys }) }
    DisposableEffect(mediaKeys) { onDispose { mediaKeys.close() } }
    LaunchedEffect(shown.title) { setTitle(shown.title) }
    // A native menu makes the fallback visible on Linux/macOS, or on Windows if another app owns a key.
    val isMac = remember { System.getProperty("os.name").startsWith("mac", ignoreCase = true) }
    MenuBar { DesktopPlaybackMenu({ shown }, isMac, ::dispatch) }

    var signingOut by remember { mutableStateOf(false) }
    var logoutError by remember { mutableStateOf(false) }
    if (logoutError) AlertDialog(
        onDismissRequest = { logoutError = false }, title = { Text("Не удалось выйти") },
        text = { Text("Если профиль по-прежнему открыт, попробуй выйти ещё раз.") },
        confirmButton = { TextButton({ logoutError = false }) { Text("Закрыть") } },
    )
    PrivateMusicApp(
        viewModel = player,
        sessionViewModel = session,
        onLogin = null, // The common profile screen owns the manual login flow.
        onImportLocalAudio = { finished ->
            scope.launch {
                val result = try {
                    val files = pickFiles(window, "Импортировать аудио", multiple = true, audioExtensions)
                    withContext(Dispatchers.IO) {
                        if (files.isEmpty()) null else {
                            val catalog = platformCatalogApi()
                            importDesktopAudio(files.asIterable()) { catalog.importLocalAudio(it.absolutePath, it.name) }
                        }
                    }
                } catch (cancelled: CancellationException) { throw cancelled }
                catch (_: Exception) { "Не удалось открыть выбранные файлы." }
                finished(result)
            }
        },
        onPickLrc = { finished ->
            val target = desktopTarget(player.state.value, session.state.value)
            scope.launch {
                val result = try {
                    val file = pickFiles(window, "Импортировать LRC", multiple = false, setOf("lrc")).firstOrNull()
                    val text = file?.let {
                        withContext(Dispatchers.IO) {
                            readCurrentDesktopLrc(it, target) { desktopTarget(api.state(), platformSessionState()) }
                        }
                    }
                    Result.success(text)
                } catch (cancelled: CancellationException) { throw cancelled }
                catch (badFile: IllegalArgumentException) { Result.failure(badFile) }
                catch (_: Exception) { Result.failure(IllegalStateException("Не удалось открыть LRC-файл.")) }
                finished(result)
            }
        },
        onLogout = {
            if (!signingOut) {
                signingOut = true
                scope.launch {
                    try { withContext(Dispatchers.IO) { platformSignOut() } }
                    catch (cancelled: CancellationException) { throw cancelled }
                    catch (_: Exception) { logoutError = true }
                    finally { signingOut = false; session.refresh() }
                }
            }
        },
    )
}

/** Read the latest state inside the native menu's own Compose composition. */
@Composable
internal fun MenuBarScope.DesktopPlaybackMenu(current: () -> DesktopPlayback, isMac: Boolean, dispatch: (MediaCommand) -> Unit) {
    fun shortcut(key: Key) = KeyShortcut(key, ctrl = !isMac, meta = isMac, shift = true)
    Menu("Воспроизведение") {
        val shown = current()
        Item("Воспроизведение / пауза", onClick = { dispatch(MediaCommand.Toggle) },
            enabled = shown.hasTrack, shortcut = shortcut(Key.P))
        Item("Следующий трек", onClick = { dispatch(MediaCommand.Next) }, enabled = shown.canNext, shortcut = shortcut(Key.N))
        Item("Предыдущий трек", onClick = { dispatch(MediaCommand.Previous) }, enabled = shown.hasTrack, shortcut = shortcut(Key.B))
    }
}

private val audioExtensions = setOf("mp3", "m4a", "aac", "wav", "flac")

private fun pickFiles(window: Frame, title: String, multiple: Boolean, extensions: Set<String>): Array<File> {
    val picker = FileDialog(window, title, FileDialog.LOAD)
    return try {
        picker.isMultipleMode = multiple
        // Some native dialogs ignore this hint. The engine/decoder still validates every selected file.
        picker.setFilenameFilter { _, name -> name.substringAfterLast('.', "").lowercase() in extensions }
        picker.isVisible = true
        picker.files
    } finally { picker.dispose() }
}
