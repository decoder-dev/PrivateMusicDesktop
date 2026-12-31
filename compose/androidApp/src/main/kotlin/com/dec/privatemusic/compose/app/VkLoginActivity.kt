package com.dec.privatemusic.compose.app

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.webkit.CookieManager
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.LinearLayout
import android.widget.Toast
import com.dec.privatemusic.player.Session
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors
import javax.net.ssl.HttpsURLConnection

/** Isolated VK sign-in: password and 2FA stay on vk.ru, only the session returns to the app. */
class VkLoginActivity : Activity() {
    companion object {
        // Public timing information only; shared across Activity recreation.
        private val cooldown = LoginCooldown()
        const val USER_AGENT = "Mozilla/5.0 (Linux; Android 10; K) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36"
        const val API_USER_AGENT = "KateMobileAndroid/56 lite-460 (Android 4.4.2; SDK 19; x86; unknown Android SDK built for x86; ru)"
        /** Clears only this app's embedded browser state, not the user's system browser. */
        fun forgetLoginPage() {
            runCatching { CookieManager.getInstance().removeAllCookies(null) }
            runCatching { android.webkit.WebStorage.getInstance().deleteAllData() }
        }

        const val TOKEN_URL = "https://login.vk.ru/?act=web_token"
    }

    private val handoff get() = (application as PrivateMusicApplication).accounts.handoff
    private val attempt get() = intent.getStringExtra("login_attempt")
    private val main = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor()
    private var webView: WebView? = null
    private var finished = false
    private var exchanging = false
    private val requestPolicy = LoginAttemptPolicy()
    private var lastHeader: String? = null

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setResult(RESULT_CANCELED, Intent().putExtra("login_attempt", attempt))
        if (!handoff.active(attempt)) { finish(); return }
        val close = Button(this).apply { text = "✕"; setOnClickListener { finish() } }
        val done = Button(this).apply { text = "Продолжить"; setOnClickListener { lastHeader = null; checkSession(manual = true) } }
        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            addView(close, LinearLayout.LayoutParams(dp(56), dp(56)))
            addView(done, LinearLayout.LayoutParams(0, dp(56), 1f))
        }
        val wv = WebView(this)
        webView = wv
        wv.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            allowFileAccess = false
            allowContentAccess = false
            savePassword = false
            saveFormData = false
            mixedContentMode = android.webkit.WebSettings.MIXED_CONTENT_NEVER_ALLOW
            safeBrowsingEnabled = true
            userAgentString = USER_AGENT
        }
        val cookies = CookieManager.getInstance()
        cookies.setAcceptCookie(true)
        cookies.setAcceptThirdPartyCookies(wv, true)
        wv.webViewClient = WebViewClient()
        wv.loadUrl("https://vk.com/audios")
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(bar)
            addView(wv, LinearLayout.LayoutParams(0, 0, 1f))
        }
        setContentView(root)
        main.postDelayed(object : Runnable {
            override fun run() {
                if (!finished) {
                    checkSession()
                    main.postDelayed(this, 1500)
                }
            }
        }, 1500)
    }

    private fun checkSession(manual: Boolean = false) {
        if (finished || exchanging || !handoff.active(attempt)) return
        val decision = requestPolicy.decision(manual, SystemClock.elapsedRealtime(), cooldown.until)
        if (decision != LoginAttempt.ALLOW) {
            if (manual) notice(if (decision == LoginAttempt.STOP) "Эта попытка входа завершена." else "VK попросил подождать. Повтор пока недоступен.")
            return
        }
        val manager = CookieManager.getInstance()
        val pairs = SessionCookies.merge(manager.getCookie(TOKEN_URL), manager.getCookie("https://vk.ru/"))
        val header = SessionCookies.sessionHeader(pairs, manual) ?: return
        if (header == lastHeader) return
        lastHeader = header
        exchanging = true
        worker.execute {
            val outcome = runCatching { exchange(header, USER_AGENT) }
            val failure = outcome.exceptionOrNull() as? LoginStopped
            if (failure?.reason == LoginRefusal.THROTTLED || failure?.reason == LoginRefusal.TEMPORARY) {
                // A closed/rotated Activity must not lose a limit that the request already received.
                cooldown.hold(loginRetryDeadline(failure.retry, System.currentTimeMillis(), SystemClock.elapsedRealtime(), 60_000))
            }
            main.post {
                exchanging = false
                if (finished || isFinishing || !handoff.active(attempt)) return@post
                val result = outcome.getOrNull()
                if (result != null) finishWith(result) else {
                    // After *any* failure, polling must not issue another exchange. A
                    // user may retry an ordinary transient failure, never a denied challenge.
                    requestPolicy.fail(failure?.reason)
                    notice(when (failure?.reason) {
                        LoginRefusal.CHALLENGE -> "VK требует дополнительную проверку. Автоматический вход остановлен."
                        LoginRefusal.DENIED -> "VK не разрешил вход. Повтор этой попытки остановлен."
                        LoginRefusal.THROTTLED -> "VK ограничил частоту запросов. Повторите вручную позже."
                        LoginRefusal.TEMPORARY -> "VK временно недоступен. Повторите вручную позже."
                        else -> "Не удалось завершить вход. Автоматического повтора не будет."
                    })
                }
            }
        }
    }

    private fun notice(text: String) = Toast.makeText(this, text, Toast.LENGTH_LONG).show()

    private fun finishWith(session: Session) {
        if (finished) return
        finished = true
        if (handoff.offer(attempt, session)) {
            setResult(RESULT_OK, Intent().putExtra("login_attempt", attempt))
        }
        finish()
    }

    override fun onDestroy() {
        finished = true
        if (isFinishing && (handoff.active(attempt) || !handoff.hasPending())) forgetLoginPage()
        main.removeCallbacksAndMessages(null)
        worker.shutdownNow()
        webView?.destroy()
        webView = null
        super.onDestroy()
    }

    private fun dp(value: Int) = (value * resources.displayMetrics.density).toInt()
}

private object SessionCookies {
    private val names = setOf("remixsid", "remixsid6", "remixnsid")

    fun merge(vararg headers: String?): List<Pair<String, String>> {
        val result = LinkedHashMap<String, String>()
        headers.filterNotNull().forEach { header ->
            header.split(';').forEach { part ->
                val eq = part.indexOf('=')
                if (eq > 0) {
                    val name = part.substring(0, eq).trim()
                    if (name.isNotEmpty() && !result.containsKey(name)) result[name] = part.substring(eq + 1).trim()
                }
            }
        }
        return result.entries.map { it.key to it.value }
    }

    fun sessionHeader(cookies: List<Pair<String, String>>, manual: Boolean): String? {
        val signedIn = cookies.any { (name, value) -> name.lowercase() in names && value.isNotEmpty() }
        if (!(signedIn || (manual && cookies.isNotEmpty()))) return null
        return cookies.joinToString("; ") { (name, value) -> "$name=$value" }
    }
}

private data class WebReply(val body: String, val setCookies: List<String>, val retry: String?)

private fun exchange(cookieHeader: String, userAgent: String): Session? {
    val headers = linkedMapOf(
        "Content-Type" to "application/x-www-form-urlencoded; charset=utf-8",
        "Accept" to "application/json",
        "Origin" to "https://vk.ru",
        "Referer" to "https://vk.ru/",
        "Cookie" to cookieHeader,
        "User-Agent" to userAgent,
    )
    val reply = post(headers, "version=1&app_id=6287487")
    val body = JSONObject(reply.body)
    val type = body.optString("type")
    val error = body.optJSONObject("error")
    val code = error?.optInt("error_code")?.takeIf { it != 0 } ?: body.optInt("error_code").takeIf { it != 0 }
    val reason = loginRefusal(200, code, type) ?: loginRefusal(200, null, body.optString("error_info"))
    if (reason != null) throw LoginStopped(reason, reply.retry)
    if (type != "okay") return null
    val data = body.getJSONObject("data")
    val token = data.getString("access_token")
    if (token.length < 16) return null
    return Session(
        access_token = token,
        user_id = data.optLong("user_id").takeIf { it != 0L },
        expires_at = data.optLong("expires").takeIf { it > 0 }?.let { raw ->
            if (raw > 1_000_000_000) raw else System.currentTimeMillis() / 1000 + raw
        },
        api_user_agent = VkLoginActivity.API_USER_AGENT,
        refresh_cookie = mergeCookies(cookieHeader, reply.setCookies),
        web_user_agent = userAgent,
    )
}

private fun post(headers: Map<String, String>, body: String): WebReply {
    val connection = URL(VkLoginActivity.TOKEN_URL).openConnection() as HttpsURLConnection
    return try {
        connection.requestMethod = "POST"
        connection.instanceFollowRedirects = false
        connection.connectTimeout = 15_000
        connection.readTimeout = 30_000
        connection.doOutput = true
        connection.useCaches = false
        headers.forEach { (key, value) -> connection.setRequestProperty(key, value) }
        connection.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
        val status = connection.responseCode
        val retry = connection.getHeaderField("Retry-After")
        loginRefusal(status)?.let { throw LoginStopped(it, retry) }
        val text = connection.inputStream.use { readLoginBody(it, connection.contentLengthLong) }
        val cookies = connection.headerFields.entries
            .filter { it.key != null && it.key.equals("Set-Cookie", ignoreCase = true) }
            .flatMap { it.value ?: emptyList() }
        WebReply(text, cookies, retry)
    } finally {
        connection.disconnect()
    }
}

private fun mergeCookies(original: String, setCookies: List<String>): String {
    val values = LinkedHashMap<String, String>()
    (original.split(';') + setCookies.map { it.substringBefore(';') }).forEach { part ->
        val eq = part.indexOf('=')
        if (eq > 0) values[part.substring(0, eq).trim()] = part.substring(eq + 1).trim()
    }
    return values.entries.joinToString("; ") { "${it.key}=${it.value}" }
}
