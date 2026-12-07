package org.aossie.ogh.desktop.oauth

import com.ogh.shared.domain.ProviderAccount
import com.ogh.shared.domain.ProviderCapability
import com.ogh.shared.domain.StreamMetadata
import com.ogh.shared.domain.StreamingProvider

interface DesktopProviderAuth {
    fun capabilityFor(provider: StreamingProvider): ProviderCapability

    suspend fun connect(
        provider: StreamingProvider,
        onStatus: (String) -> Unit = {},
    ): Result<ProviderAccount>

    suspend fun disconnect(
        provider: StreamingProvider,
        account: ProviderAccount,
    ): Result<Unit>

    suspend fun resolveIngestEndpoint(
        provider: StreamingProvider,
        account: ProviderAccount,
        metadata: StreamMetadata,
    ): Result<String>
}

class FoundationDesktopProviderAuth(
    private val secureStorageAvailable: Boolean,
) : DesktopProviderAuth {

    override fun capabilityFor(provider: StreamingProvider): ProviderCapability {
        if (!secureStorageAvailable) {
            return ProviderCapability(
                supported = false,
                reason = "Requires OS credential storage to save tokens securely",
            )
        }
        return when (provider) {
            StreamingProvider.YOUTUBE -> ProviderCapability(
                supported = false,
                reason = "YouTube on desktop requires a desktop OAuth client configuration",
            )
            StreamingProvider.TWITCH -> ProviderCapability(
                supported = false,
                reason = "Twitch desktop authentication is not attached in this foundation build",
            )
        }
    }

    override suspend fun connect(
        provider: StreamingProvider,
        onStatus: (String) -> Unit,
    ): Result<ProviderAccount> = Result.failure(
        IllegalStateException(capabilityFor(provider).reason ?: "${provider.displayName} is unavailable"),
    )

    override suspend fun disconnect(
        provider: StreamingProvider,
        account: ProviderAccount,
    ): Result<Unit> = Result.success(Unit)

    override suspend fun resolveIngestEndpoint(
        provider: StreamingProvider,
        account: ProviderAccount,
        metadata: StreamMetadata,
    ): Result<String> = Result.failure(
        IllegalStateException(capabilityFor(provider).reason ?: "${provider.displayName} is unavailable"),
    )
}
