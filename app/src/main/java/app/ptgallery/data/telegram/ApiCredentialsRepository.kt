package app.ptgallery.data.telegram

import app.ptgallery.common.error.AppException
import app.ptgallery.common.telegram.TelegramCredentials
import app.ptgallery.data.security.SecretStore

enum class CredentialSource { ENTERED_IN_APP, BUILD_CONFIGURATION, NONE }

interface CredentialStore {
    fun load(): TelegramCredentials?
    fun source(): CredentialSource
    fun save(credentials: TelegramCredentials)
    fun clear()
}

/**
 * The developer's own Telegram API credentials: typed into the setup screen (stored sealed
 * by the device key) or supplied at build time from the non-committed local.properties.
 */
class ApiCredentialsRepository(
    private val secrets: SecretStore,
    private val buildApiId: Int,
    private val buildApiHash: String,
) : CredentialStore {
    override fun load(): TelegramCredentials? = stored() ?: fromBuild()

    override fun source(): CredentialSource = when {
        stored() != null -> CredentialSource.ENTERED_IN_APP
        fromBuild() != null -> CredentialSource.BUILD_CONFIGURATION
        else -> CredentialSource.NONE
    }

    override fun save(credentials: TelegramCredentials) {
        require(credentials.isWellFormed)
        secrets.write(NAME, "${credentials.apiId}:${credentials.apiHash}".toByteArray())
    }

    override fun clear() = secrets.delete(NAME)

    private fun fromBuild() = TelegramCredentials(buildApiId, buildApiHash).takeIf { it.isWellFormed }

    private fun stored(): TelegramCredentials? {
        val text = try {
            secrets.read(NAME)?.toString(Charsets.UTF_8)
        } catch (_: AppException) {
            null
        } ?: return null
        val id = text.substringBefore(':').toIntOrNull() ?: return null
        return TelegramCredentials(id, text.substringAfter(':')).takeIf { it.isWellFormed }
    }

    private companion object {
        const val NAME = "api_credentials"
    }
}
