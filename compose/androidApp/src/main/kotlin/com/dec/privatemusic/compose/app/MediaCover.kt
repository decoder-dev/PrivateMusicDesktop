package com.dec.privatemusic.compose.app

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import java.io.ByteArrayOutputStream
import java.net.URI
import javax.net.ssl.HttpsURLConnection
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/** Deliberately small: a decoded image is sent through Binder to Android's media session. */
internal suspend fun readMediaCover(url: String): Bitmap? {
    try {
        val uri = URI(url)
        if (!"https".equals(uri.scheme, ignoreCase = true) || uri.host.isNullOrBlank() || uri.userInfo != null) return null
        val connection = uri.toURL().openConnection() as HttpsURLConnection
        val bytes = try {
            connection.instanceFollowRedirects = false
            connection.connectTimeout = 3_000
            connection.readTimeout = 3_000
            connection.useCaches = false
            if (connection.responseCode != 200 || connection.contentLengthLong > MAX_COVER_BYTES) return null
            connection.inputStream.use { input ->
                val out = ByteArrayOutputStream()
                val buf = ByteArray(8192)
                while (true) {
                    currentCoroutineContext().ensureActive()
                    val n = input.read(buf)
                    if (n < 0) break
                    if (n > MAX_COVER_BYTES - out.size()) return null
                    out.write(buf, 0, n)
                }
                out.toByteArray()
            }
        } finally { connection.disconnect() }
        val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
        if (options.outWidth !in 1..8192 || options.outHeight !in 1..8192) return null
        val longest = maxOf(options.outWidth, options.outHeight)
        options.inJustDecodeBounds = false
        options.inSampleSize = 1
        while (longest > 256 * options.inSampleSize) options.inSampleSize *= 2
        currentCoroutineContext().ensureActive()
        return BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        return null // Optional artwork must never stop playback; do not log signed URLs.
    }
}

private const val MAX_COVER_BYTES = 2 * 1024 * 1024
