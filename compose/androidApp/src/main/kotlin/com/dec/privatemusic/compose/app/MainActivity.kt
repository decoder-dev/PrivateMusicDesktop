package com.dec.privatemusic.compose.app

import android.content.Intent
import android.graphics.Color
import android.media.MediaRouter2
import android.net.Uri
import android.provider.OpenableColumns
import android.os.Build
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.remember
import androidx.lifecycle.lifecycleScope
import com.dec.privatemusic.player.PlayerViewModel
import com.dec.privatemusic.player.SessionViewModel
import com.dec.privatemusic.player.platformCatalogApi
import java.io.ByteArrayOutputStream
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import com.dec.privatemusic.ui.PrivateMusicApp

class MainActivity : ComponentActivity() {
    private val app get() = application as PrivateMusicApplication
    private lateinit var sessionViewModel: SessionViewModel
    private val loginLauncher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val id = result.data?.getStringExtra("login_attempt")
        if (result.resultCode != RESULT_OK) {
            app.accounts.handoff.cancel(id)
        } else {
            val accepted = app.accounts.accept(id)
            lifecycleScope.launch {
                if (accepted?.await() != true) showMessage("Вход не сохранён. Откройте вход ещё раз.")
                sessionViewModel.refresh()
            }
        }
    }

    private var onLocalImportFinished: ((String?) -> Unit)? = null
    private val audioPicker = registerForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { files ->
        val callback = onLocalImportFinished
        onLocalImportFinished = null
        lifecycleScope.launch {
            val failed = withContext(Dispatchers.IO) {
                var count = 0
                for (uri in files.distinct()) {
                    currentCoroutineContext().ensureActive()
                    try { importAudio(uri) } catch (cancelled: CancellationException) { throw cancelled }
                    catch (_: Exception) { count++ }
                }
                count
            }
            callback?.invoke(if (failed == 0) null else "Не удалось импортировать файлов: $failed.")
        }
    }

    private var onLrcPicked: ((Result<String?>) -> Unit)? = null
    private val lrcPicker = registerForActivityResult(ActivityResultContracts.OpenDocument()) { file ->
        val callback = onLrcPicked
        onLrcPicked = null
        lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) {
                try { Result.success(file?.let { readLrc(it) }) }
                catch (cancelled: CancellationException) { throw cancelled }
                catch (error: Exception) { Result.failure(error) }
            }
            callback?.invoke(result)
        }
    }

    private suspend fun readLrc(uri: Uri): String {
        val source = contentResolver.openInputStream(uri) ?: throw IllegalArgumentException("Файл недоступен.")
        return source.use { input ->
            val bytes = ByteArrayOutputStream()
            val buffer = ByteArray(8192)
            while (true) {
                currentCoroutineContext().ensureActive()
                val length = input.read(buffer)
                if (length < 0) break
                require(bytes.size() + length <= 256 * 1024) { "LRC должен быть не больше 256 КБ." }
                bytes.write(buffer, 0, length)
            }
            bytes.toByteArray().decodeToString()
        }
    }

    private suspend fun importAudio(uri: Uri) {
        val name = contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
            ?.use { cursor -> if (cursor.moveToFirst()) cursor.getString(0) else null }
            ?: throw IllegalArgumentException("Не удалось определить имя файла.")
        val temporary = File.createTempFile("audio-import-", ".cache", cacheDir)
        try {
            val source = contentResolver.openInputStream(uri) ?: throw IllegalArgumentException("Файл недоступен.")
            source.use { input ->
                temporary.outputStream().use { output ->
                    val buffer = ByteArray(65_536)
                    var bytes = 0L
                    while (true) {
                        currentCoroutineContext().ensureActive()
                        val length = input.read(buffer)
                        if (length < 0) break
                        bytes += length
                        require(bytes <= 150_000_000L) { "Файл больше 150 МБ." }
                        output.write(buffer, 0, length)
                    }
                }
            }
            currentCoroutineContext().ensureActive()
            platformCatalogApi().importLocalAudio(temporary.absolutePath, name)
        } finally {
            temporary.delete()
        }
    }

    private fun showMessage(text: String) = Toast.makeText(this, text, Toast.LENGTH_LONG).show()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        sessionViewModel = SessionViewModel()
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(Color.TRANSPARENT),
        )
        openPlayer()
    }

    private fun openPlayer() {
        lifecycleScope.launch {
            val api = try { withContext(Dispatchers.IO) { app.playback } }
            catch (_: LinkageError) {
                startupFailure("Аудиодвижок не установлен. Установите APK для архитектуры этого устройства.", false)
                return@launch
            }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) {
                startupFailure("Не удалось открыть хранилище плеера.", true)
                return@launch
            }
            showPlayer(api)
        }
    }

    private fun startupFailure(message: String, retry: Boolean) {
        setContentView(android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            gravity = android.view.Gravity.CENTER
            addView(android.widget.TextView(this@MainActivity).apply { text = message })
            addView(android.widget.Button(this@MainActivity).apply {
                text = if (retry) "Повторить" else "Закрыть"
                setOnClickListener {
                    isEnabled = false
                    if (retry) openPlayer() else finish()
                }
            })
        })
    }

    override fun onDestroy() {
        if (::sessionViewModel.isInitialized) sessionViewModel.close()
        super.onDestroy()
    }

    private fun showPlayer(api: AndroidPlayback) {
        setContent {
            val player = remember(api) { PlayerViewModel(api) }
            PrivateMusicApp(
                viewModel = player,
                sessionViewModel = sessionViewModel,
                onLogin = {
                    val id = app.accounts.handoff.begin()
                    try { loginLauncher.launch(Intent(this, VkLoginActivity::class.java).putExtra("login_attempt", id)) }
                    catch (_: Exception) {
                        app.accounts.handoff.cancel(id)
                        showMessage("Не удалось открыть окно входа.")
                    }
                },
                onLogout = {
                    val result = app.accounts.logout()
                    VkLoginActivity.forgetLoginPage()
                    lifecycleScope.launch {
                        if (!result.await()) showMessage("Не удалось завершить выход.")
                        sessionViewModel.refresh()
                    }
                },
                bindBackHandler = { enabled, onBack -> BackHandler(enabled, onBack) },
                onImportLocalAudio = { finished ->
                    onLocalImportFinished = finished
                    val result = runCatching { audioPicker.launch(arrayOf("audio/*")) }
                    if (result.isFailure) {
                        onLocalImportFinished = null
                        finished("Не удалось открыть выбор файлов.")
                    }
                },
                onPickLrc = { finished ->
                    onLrcPicked = finished
                    val result = runCatching { lrcPicker.launch(arrayOf("*/*")) }
                    if (result.isFailure) {
                        onLrcPicked = null
                        finished(Result.failure(IllegalStateException("Не удалось открыть выбор файла.")))
                    }
                },
                onOpenSystemOutput = if (Build.VERSION.SDK_INT >= 34) {
                    { MediaRouter2.getInstance(this@MainActivity).showSystemOutputSwitcher() }
                } else null,
            )
        }
    }
}
