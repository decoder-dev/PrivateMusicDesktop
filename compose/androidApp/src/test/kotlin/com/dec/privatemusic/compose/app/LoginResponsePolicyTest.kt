package com.dec.privatemusic.compose.app

import java.io.ByteArrayInputStream
import java.time.Instant
import org.junit.Assert.*
import org.junit.Test

class LoginResponsePolicyTest {
    @Test fun onlyAnExactPositiveIdentityMaySelectAnAccountScope() {
        assertEquals(42L, exactLoginUserId(42))
        assertEquals(42L, exactLoginUserId("42"))
        for (invalid in listOf(42.6, 0, -9L, "9223372036854775808", null)) assertNull(exactLoginUserId(invalid))
    }

    @Test fun serverDelaysAreNotShortenedOrRoundedDownToAShortLocalRetry() {
        val wall = Instant.parse("2026-03-07T19:00:00Z").toEpochMilli()
        assertEquals(120_500L, loginRetryDeadline("120", wall, 500, 60_000))
        assertEquals(20_500L, loginRetryDeadline("Sat, 7 Mar 2026 19:00:20 GMT", wall, 500, 60_000))
        assertEquals(500L, loginRetryDeadline("Sat, 7 Mar 2026 18:59:59 GMT", wall, 500, 60_000))
        assertEquals(60_500L, loginRetryDeadline("n/a", wall, 500, 60_000))
        assertEquals(Long.MAX_VALUE, loginRetryDeadline("9999999999999999999999", wall, 500, 60_000))
    }

    @Test fun anExchangeIsNeverAutomaticallyRepeatedAfterItsFirstFailure() {
        val attempts = LoginAttemptPolicy()
        val cooldown = LoginCooldown()
        assertEquals(LoginAttempt.ALLOW, attempts.decision(false, 0, cooldown.until))
        attempts.fail(LoginRefusal.THROTTLED)
        cooldown.hold(120_000); cooldown.hold(1_000)
        assertEquals(LoginAttempt.WAIT, attempts.decision(true, 119_999, cooldown.until))
        assertEquals(LoginAttempt.MANUAL_ONLY, attempts.decision(false, 120_000, cooldown.until))
        assertEquals(LoginAttempt.ALLOW, attempts.decision(true, 120_000, cooldown.until))
        attempts.fail(LoginRefusal.CHALLENGE)
        assertEquals(LoginAttempt.STOP, attempts.decision(true, Long.MAX_VALUE, cooldown.until))
    }

    @Test fun explicitDenialsAndChallengesNeverFallThroughToSessionParsing() {
        assertEquals(LoginRefusal.THROTTLED, loginRefusal(429))
        assertEquals(LoginRefusal.TEMPORARY, loginRefusal(503))
        assertEquals(LoginRefusal.CHALLENGE, loginRefusal(200, 14))
        assertEquals(LoginRefusal.CHALLENGE, loginRefusal(200, 17))
        assertEquals(LoginRefusal.CHALLENGE, loginRefusal(200, null, "need_validation"))
        assertEquals(LoginRefusal.DENIED, loginRefusal(403))
        assertEquals(LoginRefusal.INVALID, loginRefusal(302))
        assertNull(loginRefusal(200, null, "okay"))
    }

    @Test fun untrustedLengthsAndBodiesAreBoundedEvenWithoutContentLength() {
        assertEquals("{}", readLoginBody("{}".byteInputStream(), -1))
        assertEquals(MAX_LOGIN_BODY, readLoginBody(ByteArrayInputStream(ByteArray(MAX_LOGIN_BODY)), -1).length)
        assertThrows(LoginStopped::class.java) { readLoginBody("{}".byteInputStream(), MAX_LOGIN_BODY + 1L) }
        assertThrows(LoginStopped::class.java) { readLoginBody(ByteArrayInputStream(ByteArray(MAX_LOGIN_BODY + 1)), -1) }
    }
}
