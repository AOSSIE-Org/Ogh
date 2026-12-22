package org.aossie.ogh.oauth

import com.ogh.shared.domain.ProviderAccount
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Runs every operation that reads, rotates or removes the stored Twitch account one at a time.
 *
 * Twitch refresh tokens for public clients can be used once. Two overlapping operations
 * would send the same token, and the loser could remove or overwrite newer credentials.
 * Each operation therefore reads the account only after it holds the lock.
 */
class TwitchAccountSession(
    private val client: TwitchDeviceAuthClient,
    private val loadAccount: () -> ProviderAccount?,
    private val saveAccount: (ProviderAccount) -> Boolean,
    private val removeAccount: () -> Unit,
    private val nowMs: () -> Long = System::currentTimeMillis,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) {
    private val mutex = Mutex()

    /** Stores a newly connected account. */
    suspend fun connect(account: ProviderAccount) = mutex.withLock { store(account) }

    /** Returns the stored account, renewed first when it expires within [expirySkewMs]. */
    suspend fun validAccount(clientId: String, expirySkewMs: Long): ProviderAccount = mutex.withLock {
        val account = loadAccount() ?: throw TwitchAuthException("Reconnect Twitch before going live")
        if (account.expiresAtMs > nowMs() + expirySkewMs) return@withLock account
        withContext(ioDispatcher) {
            client.refreshAccount(clientId, account).also(::store)
        }
    }

    /**
     * Revokes and removes the stored account. Returns false when there is none, for
     * example because an earlier tap already disconnected it. Throws, and keeps the
     * account, when Twitch access could not be revoked.
     */
    suspend fun disconnect(clientId: String): Boolean = mutex.withLock {
        val account = loadAccount() ?: return@withLock false
        withContext(ioDispatcher) { client.revokeAccount(clientId, account, ::store) }
        removeAccount()
        true
    }

    private fun store(account: ProviderAccount) {
        if (!saveAccount(account)) throw TwitchAuthException("Secure token storage is unavailable")
    }
}
