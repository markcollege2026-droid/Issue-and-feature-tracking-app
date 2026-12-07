package dev.repositorytracker

import kotlinx.serialization.Serializable
import javax.inject.Inject

@Serializable internal enum class AuthMethod(val label: String) {
    LEGACY("GitHub App"), DEVICE("GitHub App · Device Flow"), BROWSER("GitHub App · Browser"), PAT("Personal access token")
}

/** Intentionally not a data class: its default string representation contains no credentials. */
@Serializable internal class Credential(val access: String, val method: AuthMethod = AuthMethod.LEGACY,
    val client: String = "", val refresh: String? = null, val expiresAt: Long? = null,
    val refreshExpiresAt: Long? = null, val publish: Boolean = false, val verified: Boolean = true,
    val brokerHost: String = "") {
    fun verified() = Credential(access, method, client, refresh, expiresAt, refreshExpiresAt, publish, true, brokerHost)
    fun publishing(enabled: Boolean) = Credential(access, method, client, refresh, expiresAt, refreshExpiresAt, enabled, verified, brokerHost)
}

internal fun issued(token: DeviceToken, method: AuthMethod, client: String, verified: Boolean = true, host: String = ""): Credential {
    val access = token.token?.takeIf { it.startsWith("ghu_") } ?: throw GitFailure(502)
    fun deadline(seconds: Long?) = seconds?.takeIf { it in 1..315_576_000 }?.let { now() + it * 1000 }
    val refresh = token.refresh?.takeIf { it.startsWith("ghr_") }
    return Credential(access, method, client, refresh, deadline(token.expires), deadline(token.refreshExpires),
        verified = verified, brokerHost = host)
}

internal class CredentialRefresh @Inject constructor(private val device: DeviceApi) {
    suspend fun rotate(current: Credential, write: Boolean): Credential {
        val refresh = current.refresh ?: throw GitFailure(401)
        if (current.refreshExpiresAt?.let { it <= now() } == true) throw GitFailure(401)
        val reply = when (current.method) {
            AuthMethod.DEVICE -> device.refresh(current.client, refresh).tokenResult()
            AuthMethod.BROWSER -> {
                if (current.brokerHost != BuildConfig.OAUTH_HOST || current.brokerHost.isBlank()) throw GitFailure(502)
                val response = brokerApi(current.brokerHost).refresh(BrokerRefresh(current.client, refresh, if (write) "write" else "read"))
                if (response.code() == 401) { response.errorBody()?.close(); throw GitFailure(401) }
                val token = response.checked()
                if (token.client != current.client) throw GitFailure(502)
                token.deviceToken()
            }
            else -> throw GitFailure(401)
        }
        if (reply.error == "bad_refresh_token") throw GitFailure(401)
        if (reply.error != null || reply.refresh == null || !reply.refresh.startsWith("ghr_") || reply.refresh == refresh) throw GitFailure(502)
        return issued(reply, current.method, current.client, verified = false, host = current.brokerHost)
    }
}
