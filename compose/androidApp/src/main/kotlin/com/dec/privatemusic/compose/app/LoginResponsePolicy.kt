package com.dec.privatemusic.compose.app

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter

internal const val MAX_LOGIN_BODY = 64 * 1024
internal enum class LoginRefusal { THROTTLED, TEMPORARY, CHALLENGE, DENIED, INVALID }
internal enum class LoginAttempt { ALLOW, WAIT, STOP, MANUAL_ONLY }
internal class LoginAttemptPolicy {
    private var manualOnly = false
    private var refused = false

    fun decision(manual: Boolean, now: Long, notBefore: Long): LoginAttempt = when {
        refused -> LoginAttempt.STOP
        now < notBefore -> LoginAttempt.WAIT
        !manual && manualOnly -> LoginAttempt.MANUAL_ONLY
        else -> LoginAttempt.ALLOW
    }

    fun fail(reason: LoginRefusal?) {
        manualOnly = true
        if (reason == LoginRefusal.CHALLENGE || reason == LoginRefusal.DENIED) refused = true
    }
}

/** Shared across screen recreation. A shorter concurrent server response cannot lift an existing wait. */
internal class LoginCooldown {
    @Volatile var until = 0L
        private set
    @Synchronized fun hold(deadline: Long) { until = maxOf(until, deadline) }
}

internal class LoginStopped(val reason: LoginRefusal, val retry: String? = null) : IOException("Sign-in request stopped")

/** An uncertain identity must stay unknown until a valid profile is hydrated. */
internal fun exactLoginUserId(value: Any?): Long? = when (value) {
    is Long -> value
    is Int -> value.toLong()
    is String -> value.trim().toLongOrNull()
    else -> null
}?.takeIf { it > 0 }

/** Decisions only restrict the original request. Never refresh, solve a challenge, or change identity here. */
internal fun loginRefusal(status: Int, code: Int? = null, type: String? = null): LoginRefusal? = when {
    status == 429 || code in setOf(6, 9, 29) -> LoginRefusal.THROTTLED
    status in 500..599 || status == 408 -> LoginRefusal.TEMPORARY
    code in setOf(14, 17) || type?.lowercase() in setOf("need_captcha", "captcha", "need_validation", "validation_required", "need_confirmation") ->
        LoginRefusal.CHALLENGE
    status == 401 || status == 403 || code in setOf(5, 7, 15, 27, 28) -> LoginRefusal.DENIED
    status !in 200..299 -> LoginRefusal.INVALID
    else -> null
}

/** RFC 9110 §10.2.3: delta seconds or HTTP date. Compute a monotonic deadline; never truncate a long server wait. */
internal fun loginRetryDeadline(retry: String?, wallMs: Long, elapsedMs: Long, fallbackMs: Long): Long {
    val value = retry?.trim().orEmpty()
    val wait = if (value.isNotEmpty() && value.all { it in '0'..'9' }) {
        val seconds = value.toLongOrNull() ?: return Long.MAX_VALUE
        if (seconds > Long.MAX_VALUE / 1000) return Long.MAX_VALUE
        seconds * 1000
    } else {
        value.takeIf { it.isNotEmpty() && it.length <= 128 }?.let {
            runCatching { ZonedDateTime.parse(it, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant().toEpochMilli() }
                .getOrNull()?.let { timestamp -> if (timestamp <= wallMs) 0L else timestamp - wallMs }
        } ?: fallbackMs
    }.coerceAtLeast(0)
    return if (wait > Long.MAX_VALUE - elapsedMs) Long.MAX_VALUE else elapsedMs + wait
}

internal fun readLoginBody(input: InputStream, declaredSize: Long): String {
    if (declaredSize > MAX_LOGIN_BODY) throw LoginStopped(LoginRefusal.INVALID)
    val bytes = ByteArrayOutputStream()
    val chunk = ByteArray(4096)
    while (true) {
        val n = input.read(chunk)
        if (n < 0) break
        if (n == 0 || n > MAX_LOGIN_BODY - bytes.size()) throw LoginStopped(LoginRefusal.INVALID)
        bytes.write(chunk, 0, n)
    }
    return bytes.toString(Charsets.UTF_8.name())
}
