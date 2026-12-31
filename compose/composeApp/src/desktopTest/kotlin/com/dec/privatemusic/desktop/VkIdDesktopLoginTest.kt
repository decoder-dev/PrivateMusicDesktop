package com.dec.privatemusic.desktop

import java.net.InetAddress
import java.net.ServerSocket
import java.net.URI
import java.net.URLDecoder
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import kotlin.test.*
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

class VkIdDesktopLoginTest {
    private fun config(port: Int = 32160) = checkNotNull(VkIdDesktopConfig.parse("123", "http://127.0.0.1:$port/vkid/callback", ""))
    private fun freePort(): Int = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { it.localPort }
    private fun params(uri: URI) = uri.rawQuery.split('&').associate {
        val (key, value) = it.split('=', limit = 2)
        URLDecoder.decode(key, Charsets.UTF_8) to URLDecoder.decode(value, Charsets.UTF_8)
    }
    private fun fixture(attempt: VkIdAttempt) = """{"state":"${attempt.state}","user_id":42,"expires_in":3600,"access_token":"fake-access-token-123","refresh_token":"fake-refresh-token-123"}"""

    @Test fun noForeignOrUnregisteredCallbackTarget() {
        assertNull(VkIdDesktopConfig.parse(null, VkIdDesktopConfig.CALLBACK_EXAMPLE, ""))
        for (redirect in listOf("https://example.org/cb","http://0.0.0.0:32160/cb","http://127.0.0.1:32160/cb?x=1",
            "http://127.0.0.1:32160/cb#x","http://127.0.0.1:32160/","http://user@127.0.0.1:32160/cb")) {
            assertNull(VkIdDesktopConfig.parse("123", redirect, ""))
        }
        assertEquals("127.0.0.1", config().redirect.host)
    }

    @Test fun usesFreshPkceAndRejectsDuplicateOrForeignState() {
        val attempt = VkIdAttempt(config())
        val next = VkIdAttempt(config())
        val uri = attempt.authorizationUri()
        val p = params(uri)
        assertEquals("id.vk.ru", uri.host)
        assertEquals("code", p["response_type"])
        assertEquals("s256", p["code_challenge_method"])
        assertEquals(attempt.challenge, p["code_challenge"])
        assertNotEquals(attempt.challenge, next.challenge)
        assertNotEquals(attempt.state, next.state)
        val query = "state=${attempt.state}&code=fake-code&device_id=fake-device"
        assertNull(attempt.callback("/other", query))
        assertNull(attempt.callback("/vkid/callback", query + "&state=duplicate"))
        assertNull(attempt.callback("/vkid/callback", query.replace(attempt.state, next.state)))
        assertNull(attempt.callback("/vkid/callback", "state=${attempt.state}&code=fake-code"))
        assertEquals("fake-code", attempt.callback("/vkid/callback", query)?.getOrThrow()?.code)
        assertTrue(attempt.callback("/vkid/callback", "state=${attempt.state}&error=access_denied")!!.isFailure)
    }

    @Test fun tokenParsingRequiresProviderIdentityAndSeparatesRenewalFromCookies() {
        val attempt = VkIdAttempt(config())
        val session = attempt.decode(fixture(attempt), "device", now = 100)
        assertEquals(42L, session.user_id)
        assertEquals(3700L, session.expires_at)
        assertEquals("", session.refresh_cookie)
        assertEquals("fake-refresh-token-123", session.vkid?.refresh_token)
        assertFalse(session.toString().contains("fake-access-token"))
        assertFalse(session.vkid.toString().contains("fake-refresh-token"))
        assertFailsWith<VkIdLoginProblem> { attempt.decode(fixture(attempt).replace(attempt.state, "wrong"), "device") }
        assertFailsWith<VkIdLoginProblem> { attempt.decode(fixture(attempt).replace("\"user_id\":42", "\"user_id\":0"), "device") }
    }

    @Test fun realLoopbackReturnsOnlyAfterMatchingCallbackAndClosesListener() = runBlocking {
        val config = config(freePort())
        var exchanges = 0
        val client = HttpClient.newHttpClient()
        val session = withTimeout(10_000) {
            signInWithVkId(config, open = { uri ->
                val state = params(uri).getValue("state")
                fun get(query: String) = client.send(
                    HttpRequest.newBuilder(URI(config.redirect.toString() + "?" + query)).GET().build(),
                    HttpResponse.BodyHandlers.ofString(),
                )
                assertEquals(400, get("state=wrong&code=fake-code&device_id=fake-device").statusCode())
                val accepted = get("state=$state&code=fake-code&device_id=fake-device")
                assertEquals(200, accepted.statusCode())
                assertEquals("no-store", accepted.headers().firstValue("Cache-Control").orElse(""))
                assertFalse(accepted.body().contains("fake-code"))
            }, exchange = { attempt, callback ->
                exchanges++
                assertEquals("fake-code", callback.code)
                attempt.decode(fixture(attempt), callback.deviceId, now = 100)
            })
        }
        assertEquals(1, exchanges)
        assertEquals(42L, session.user_id)
        assertFails { client.send(HttpRequest.newBuilder(config.redirect).GET().build(), HttpResponse.BodyHandlers.discarding()) }
        Unit
    }

    @Test fun cancelClosesTheListenerWithoutExchangingAnything() = runBlocking {
        val config = config(freePort())
        val opened = CompletableDeferred<Unit>()
        val pending = async {
            signInWithVkId(config, open = { opened.complete(Unit) }, exchange = { _, _ -> error("must not exchange") })
        }
        withTimeout(5_000) { opened.await() }
        pending.cancelAndJoin()
        ServerSocket(config.redirect.port, 1, InetAddress.getByName("127.0.0.1")).close()
    }
}
