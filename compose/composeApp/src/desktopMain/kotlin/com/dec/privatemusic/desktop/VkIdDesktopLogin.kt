package com.dec.privatemusic.desktop

import com.dec.privatemusic.player.Session
import com.dec.privatemusic.player.VkIdRenewal
import com.sun.net.httpserver.HttpServer
import java.awt.Desktop
import java.net.InetSocketAddress
import java.net.URI
import java.net.URLDecoder
import java.net.URLEncoder
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.security.MessageDigest
import java.security.SecureRandom
import java.time.Duration
import java.util.Base64
import java.util.Properties
import java.util.concurrent.Executors
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.*

/** Only an owner-registered public client may enable this optional desktop flow. */
internal data class VkIdDesktopConfig(val clientId: String, val redirect: URI, val scope: String) {
    companion object {
        const val CALLBACK_EXAMPLE = "http://127.0.0.1:32160/vkid/callback"
        fun fromEnvironment(): VkIdDesktopConfig? {
            val bundled = Properties().apply {
                runCatching { VkIdDesktopConfig::class.java.getResourceAsStream("/vkid.properties")?.use { load(it) } }
            }
            return parse(
                System.getProperty("pm.vkid.clientId") ?: System.getenv("PM_VKID_CLIENT_ID") ?: bundled.getProperty("clientId"),
                System.getProperty("pm.vkid.redirectUri") ?: System.getenv("PM_VKID_REDIRECT_URI") ?: bundled.getProperty("redirectUri"),
                System.getProperty("pm.vkid.scope") ?: System.getenv("PM_VKID_SCOPE") ?: bundled.getProperty("scope"),
            )
        }

        fun parse(id: String?, redirect: String?, scope: String?): VkIdDesktopConfig? {
            val client = id?.trim()?.takeIf { it.toLongOrNull()?.let { n -> n > 0 } == true && it.all(Char::isDigit) } ?: return null
            val uri = runCatching { URI(redirect ?: "") }.getOrNull() ?: return null
            // Do not receive authorization codes on a LAN interface, remote URL, or unregistered path.
            if (uri.scheme != "http" || uri.host != "127.0.0.1" || uri.port !in 1024..65535 ||
                uri.rawUserInfo != null || uri.rawQuery != null || uri.rawFragment != null ||
                uri.rawPath.isNullOrBlank() || uri.rawPath == "/" || uri.rawPath != uri.path ||
                !uri.path.matches(Regex("/[a-zA-Z0-9/_-]+"))) return null
            val requested = scope.orEmpty().trim()
            if (requested.length > 256 || !requested.matches(Regex("[a-zA-Z0-9_ .-]*"))) return null
            return VkIdDesktopConfig(client, uri, requested)
        }
    }
}

internal class VkIdLoginProblem(message: String) : Exception(message)
internal data class VkIdCallback(val code: String, val deviceId: String) {
    override fun toString() = "VkIdCallback(<redacted>)"
}

internal class VkIdAttempt(val config: VkIdDesktopConfig) {
    val state = randomUrlSafe()
    private val verifier = randomUrlSafe()
    val challenge = Base64.getUrlEncoder().withoutPadding().encodeToString(
        MessageDigest.getInstance("SHA-256").digest(verifier.toByteArray(Charsets.US_ASCII))
    )

    fun authorizationUri(): URI = URI("https://id.vk.ru/authorize?" + form(
        "client_id" to config.clientId,
        "redirect_uri" to config.redirect.toString(),
        "response_type" to "code",
        "scope" to config.scope,
        "state" to state,
        "code_challenge" to challenge,
        "code_challenge_method" to "s256",
    ))

    /** Ignores unrelated/malformed local requests without consuming the legitimate attempt. */
    fun callback(path: String, rawQuery: String?): Result<VkIdCallback>? {
        if (path != config.redirect.path || rawQuery == null || rawQuery.length > 16_384) return null
        val pairs = runCatching { rawQuery.split('&').map {
            val pair = it.split('=', limit = 2)
            require(pair.size == 2)
            URLDecoder.decode(pair[0], Charsets.UTF_8) to URLDecoder.decode(pair[1], Charsets.UTF_8)
        } }.getOrNull() ?: return null
        if (pairs.map { it.first }.distinct().size != pairs.size) return null
        val values = pairs.toMap()
        if (values["state"] != state) return null
        if (values.containsKey("error")) return Result.failure(VkIdLoginProblem("VK ID отклонил или отменил вход."))
        val code = values["code"]?.takeIf { validOpaque(it, 1) } ?: return null
        val device = values["device_id"]?.takeIf { validOpaque(it, 1) } ?: return null
        return Result.success(VkIdCallback(code, device))
    }

    /** Browser credentials are never read by this app. Only the one-time authorization code is exchanged. */
    fun exchange(callback: VkIdCallback): Session {
        val client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10))
            .followRedirects(HttpClient.Redirect.NEVER).build()
        val request = HttpRequest.newBuilder(URI("https://id.vk.ru/oauth2/auth"))
            .timeout(Duration.ofSeconds(20))
            .header("Content-Type", "application/x-www-form-urlencoded")
            .header("Accept", "application/json")
            .POST(HttpRequest.BodyPublishers.ofString(form(
                "grant_type" to "authorization_code", "client_id" to config.clientId,
                "redirect_uri" to config.redirect.toString(), "state" to state,
                "device_id" to callback.deviceId, "code_verifier" to verifier, "code" to callback.code,
            ))).build()
        val response = client.send(request, HttpResponse.BodyHandlers.ofInputStream())
        val bytes = response.body().use { it.readNBytes(65_537) }
        if (response.statusCode() !in 200..299) throw VkIdLoginProblem("VK ID отклонил обмен кода (HTTP ${response.statusCode()}).")
        if (bytes.size > 65_536) throw VkIdLoginProblem("Некорректный ответ VK ID.")
        return decode(bytes.toString(Charsets.UTF_8), callback.deviceId)
    }

    internal fun decode(raw: String, device: String, now: Long = System.currentTimeMillis() / 1000): Session {
        val body = runCatching { Json.parseToJsonElement(raw).jsonObject }.getOrNull()
            ?: throw VkIdLoginProblem("Некорректный ответ VK ID.")
        fun field(name: String): JsonPrimitive? = body[name] as? JsonPrimitive
        fun token(name: String): String = field(name)?.takeIf { it.isString }?.content
            ?.takeIf { validOpaque(it, 16) } ?: throw VkIdLoginProblem("VK ID не выдал необходимые данные сеанса.")
        if (body.containsKey("error")) throw VkIdLoginProblem("VK ID не разрешил вход. Проверь настройки приложения и права.")
        if (field("state")?.contentOrNull != state) throw VkIdLoginProblem("Не удалось подтвердить ответ VK ID.")
        val expires = field("expires_in")?.longOrNull?.takeIf { it in 1..31_536_000 }
            ?: throw VkIdLoginProblem("VK ID не указал срок действия сеанса.")
        val user = field("user_id")?.longOrNull?.takeIf { it > 0 }
            ?: throw VkIdLoginProblem("VK ID не подтвердил аккаунт.")
        if (!validOpaque(device, 1)) throw VkIdLoginProblem("VK ID не подтвердил устройство.")
        return Session(token("access_token"), user, now + expires, "PrivateMusicDesktop/1.0", "", "",
            VkIdRenewal(config.clientId, config.redirect.toString(), device, token("refresh_token")))
    }
}

private fun validOpaque(value: String, minimum: Int) =
    value.length in minimum..8192 && value.all { it.code in 33..126 }

private fun randomUrlSafe(): String = Base64.getUrlEncoder().withoutPadding().encodeToString(
    ByteArray(32).also { SecureRandom().nextBytes(it) }
)

private fun form(vararg fields: Pair<String, String>): String = fields.joinToString("&") { (k, v) ->
    "${URLEncoder.encode(k, Charsets.UTF_8)}=${URLEncoder.encode(v, Charsets.UTF_8)}"
}

/** Listens on the exact registered loopback URI; cancellation always closes the socket. */
internal suspend fun signInWithVkId(
    config: VkIdDesktopConfig,
    open: (URI) -> Unit = { uri ->
        if (Desktop.isDesktopSupported() && Desktop.getDesktop().isSupported(Desktop.Action.BROWSE)) {
            Desktop.getDesktop().browse(uri)
        } else if (System.getProperty("os.name").startsWith("Linux", ignoreCase = true)) {
            ProcessBuilder("xdg-open", uri.toString()).start()
        } else throw VkIdLoginProblem("Не удалось открыть браузер.")
    },
    exchange: (VkIdAttempt, VkIdCallback) -> Session = { attempt, callback -> attempt.exchange(callback) },
): Session = withContext(Dispatchers.IO) {
    val attempt = VkIdAttempt(config)
    val result = CompletableDeferred<Result<VkIdCallback>>()
    val executor = Executors.newSingleThreadExecutor { task -> Thread(task, "vkid-callback").apply { isDaemon = true } }
    val server = try { HttpServer.create(InetSocketAddress("127.0.0.1", config.redirect.port), 1) }
        catch (_: Exception) { executor.shutdownNow(); throw VkIdLoginProblem("Не удалось открыть локальный адрес возврата. Проверь, свободен ли порт.") }
    try {
        server.executor = executor
        server.createContext(config.redirect.path) { request ->
            request.use {
                val callback = if (request.requestMethod == "GET" && request.requestURI.rawPath == config.redirect.rawPath &&
                    request.requestHeaders.getFirst("Host") == config.redirect.authority)
                    attempt.callback(request.requestURI.path, request.requestURI.rawQuery) else null
                val accepted = callback != null && !result.isCompleted
                val page = if (accepted) "Вернитесь в Private Music. Можно закрыть эту страницу."
                    else "Запрос не принят. Вернитесь к текущему окну входа."
                val bytes = page.toByteArray(Charsets.UTF_8)
                request.responseHeaders.set("Content-Type", "text/plain; charset=utf-8")
                request.responseHeaders.set("Cache-Control", "no-store")
                request.responseHeaders.set("Referrer-Policy", "no-referrer")
                request.sendResponseHeaders(if (accepted) 200 else 400, bytes.size.toLong())
                try { request.responseBody.use { it.write(bytes) } } finally {
                    if (accepted && callback != null) result.complete(callback)
                }
            }
        }
        server.start()
        open(attempt.authorizationUri())
        val callback = withTimeout(180_000) { result.await() }.getOrThrow()
        currentCoroutineContext().ensureActive()
        exchange(attempt, callback)
    } finally {
        server.stop(0)
        executor.shutdownNow()
        result.cancel()
    }
}
