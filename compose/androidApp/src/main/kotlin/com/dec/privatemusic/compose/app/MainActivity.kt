package com.dec.privatemusic.compose.app

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.media.MediaRouter2
import android.net.Uri
import android.provider.OpenableColumns
import android.os.Build
import android.os.Bundle
import androidx.core.content.ContextCompat
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.remember
import androidx.lifecycle.lifecycleScope
import com.dec.privatemusic.player.PlayerViewModel
import com.dec.privatemusic.player.SessionStore
import com.dec.privatemusic.player.SessionViewModel
import com.dec.privatemusic.player.platformPlayerApi
import com.dec.privatemusic.player.platformCatalogApi
import java.io.ByteArrayOutputStream
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import com.dec.privatemusic.ui.PrivateMusicApp

class MainActivity : ComponentActivity() {
    private lateinit var sessions: SessionStore
    private lateinit var sessionViewModel: SessionViewModel
    private val loginLauncher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        if (result.resultCode == RESULT_OK) {
            result.data?.getStringExtra("session")?.let {
                sessions.saveJson(it)
                sessions.sync()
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
                files.count { uri -> runCatching { importAudio(uri) }.isFailure }
            }
            callback?.invoke(if (failed == 0) null else "Не удалось импортировать файлов: $failed.")
        }
    }

    private var onLrcPicked: ((Result<String?>) -> Unit)? = null
    private val lrcPicker = registerForActivityResult(ActivityResultContracts.OpenDocument()) { file ->
        val callback = onLrcPicked
        onLrcPicked = null
        lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) { runCatching { file?.let(::readLrc) } }
            callback?.invoke(result)
        }
    }

    private fun readLrc(uri: Uri): String {
        val source = contentResolver.openInputStream(uri) ?: throw IllegalArgumentException("Файл недоступен.")
        return source.use { input ->
            val bytes = ByteArrayOutputStream()
            val buffer = ByteArray(8192)
            while (true) {
                val length = input.read(buffer)
                if (length < 0) break
                require(bytes.size() + length <= 256 * 1024) { "LRC должен быть не больше 256 КБ." }
                bytes.write(buffer, 0, length)
            }
            bytes.toByteArray().decodeToString()
        }
    }

    private fun importAudio(uri: Uri) {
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
                        val length = input.read(buffer)
                        if (length < 0) break
                        bytes += length
                        require(bytes <= 150_000_000L) { "Файл больше 150 МБ." }
                        output.write(buffer, 0, length)
                    }
                }
            }
            platformCatalogApi().importLocalAudio(temporary.absolutePath, name)
        } finally {
            temporary.delete()
        }
    }

    private val notificationPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        sessions = SessionStore(this)
        sessionViewModel = SessionViewModel()
        ContextCompat.startForegroundService(this, Intent(this, PlaybackService::class.java))
        if (Build.VERSION.SDK_INT >= 33 && ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(Color.TRANSPARENT),
        )
        setContent {
            val api = remember { platformPlayerApi() }
            val player = remember(api) { PlayerViewModel(api) }
            PrivateMusicApp(
                viewModel = player,
                sessionViewModel = sessionViewModel,
                onLogin = { loginLauncher.launch(Intent(this, VkLoginActivity::class.java)) },
                onLogout = {
                    sessions.clear()
                    sessionViewModel.refresh()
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
