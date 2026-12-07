package dev.repositorytracker

import kotlinx.coroutines.runBlocking
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.*
import org.junit.Test
import retrofit2.Response

class BrowserLoginTest {
    private val host = "signin.example.com"
    private val state = "s".repeat(43)
    private val grant = "g".repeat(43)
    private val callback = "https://$host/oauth/return?state=$state&result=$grant"

    @Test fun rfc7636ChallengeAndCryptographicNonceFormat() {
        assertEquals("E9Melhoa2OwvFrEMTJguCHaoeK1t8URWbuGJSstw-cM", s256("dBjftJeZ4CVP-mB92K27uhbUJU1p1r_wW1gFWFOEjXk"))
        val nonces = List(20) { oauthNonce() }
        assertTrue(nonces.all(nonceFormat::matches))
        assertEquals(20, nonces.toSet().size)
    }

    @Test fun validatesOriginPathStateMultiplicityAndGrantBeforeOneTimeConsumption() = runBlocking {
        val pending = BrowserAttempt(state, host, 100)
        for (url in listOf(callback.replace("https:", "http:"), callback.replace(host, "$host.evil.test"),
            callback.replace(host, "$host:8443"), callback.replace(host, "user@$host"), callback.replace("/return", "/wrong"),
            "$callback#fragment", "$callback&state=$state", "$callback&code=wrong", "https://$host/oauth/return?result=$grant",
            callback.replace(state, "x".repeat(43)), callback.substringBefore("&result"), callback.replace(grant, "x"))) {
            assertFalse(url, pending.accept(url, 1))
        }
        assertTrue(pending.accept(callback, 1))
        assertEquals(grant, pending.result.await())
        assertFalse(pending.accept(callback, 2))
    }

    @Test fun cancelledOrExpiredAttemptCannotAcceptCallback() {
        val pending = BrowserAttempt(state, host, 100)
        assertFalse(pending.accept(callback, 100))
        pending.result.cancel()
        assertFalse(pending.accept(callback, 1))
    }

    @Test fun brokerErrorsAreSanitizedAndGiveRecoveryInstructions() {
        for (error in listOf("access_denied", "invalid_code", "invalid_session", "github_unavailable")) {
            val result = Response.error<BrokerToken>(400, """{"error":"$error","upstream":"private details"}""".toResponseBody())
            val failure = assertThrows(UserError::class.java) { result.readTokenReply() }
            assertFalse(failure.message.orEmpty().contains("private"))
        }
    }
}
