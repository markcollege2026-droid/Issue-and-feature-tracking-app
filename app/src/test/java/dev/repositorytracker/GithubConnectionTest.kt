package dev.repositorytracker

import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.*
import org.junit.Test
import retrofit2.Response

class GithubConnectionTest {
    @Test fun acceptsPublicGitHubAppClientIdsButNotTokensOrOtherIds() {
        assertTrue(isGithubAppClientId(" Iv23abcdefghij " ))
        assertTrue(isGithubAppClientId("Iv1.abc123456789"))
        assertFalse(isGithubAppClientId("12345678"))
        assertFalse(isGithubAppClientId("Ov23abcdefghij"))
        assertFalse(isGithubAppClientId("github_pat_example"))
        assertFalse(isGithubAppClientId("Iv23abc\n123456"))
    }

    @Test fun promptsOnlyForAGenuineGitHubDeviceVerificationUrl() {
        val challenge = DeviceChallenge("example-device", "ABCD-1234", GITHUB_DEVICE_PAGE, 900)
        assertEquals("ABCD-1234", challenge.prompt().code)
        assertEquals(GITHUB_DEVICE_PAGE, challenge.prompt().verificationUrl)
        assertThrows(UserError::class.java) { DeviceChallenge("example-device", "ABCD-1234", "https://example.com/login/device", 900).prompt() }
        assertThrows(UserError::class.java) { DeviceChallenge(code = "ABCD-1234", url = GITHUB_DEVICE_PAGE).prompt() }
    }

    @Test fun suggestsEnablingDeviceFlowInsteadOfShowingAGenericHttpError() {
        for (response in listOf(Response.success(DeviceChallenge(error = "device_flow_disabled")),
            Response.error<DeviceChallenge>(400, """{"error":"device_flow_disabled"}""".toResponseBody()))) {
            val error = assertThrows(UserError::class.java) { response.challengeResult().prompt() }
            assertTrue(error.message.orEmpty().contains("Enable Device Flow"))
        }
    }

    @Test fun honorsTheServerSpecifiedPollingBackoff() {
        val result = Response.error<DeviceToken>(400, """{"error":"slow_down","interval":20}""".toResponseBody()).tokenResult()
        assertEquals("slow_down", result.error)
        assertEquals(20L, devicePollInterval(5, result.interval))
        assertEquals(10L, devicePollInterval(5, null))
    }
}
