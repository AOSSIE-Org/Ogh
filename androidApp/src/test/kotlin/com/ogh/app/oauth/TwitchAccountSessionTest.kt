package org.aossie.ogh.oauth

import com.ogh.shared.domain.ProviderAccount
import com.ogh.shared.domain.StreamingProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Before
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

class TwitchAccountSessionTest {

    private lateinit var server: MockWebServer
    private lateinit var twitch: FakeTwitch
    private lateinit var session: TwitchAccountSession

    @Volatile
    private var stored: ProviderAccount? = null

    @Volatile
    private var storageAvailable = true

    @Before
    fun setUp() {
        twitch = FakeTwitch()
        server = MockWebServer()
        server.dispatcher = twitch
        server.start()
        val baseUrl = server.url("/").toString().removeSuffix("/")
        session = TwitchAccountSession(
            client = TwitchDeviceAuthClient(
                nowMs = { NOW_MS },
                identityBaseUrl = baseUrl,
                helixBaseUrl = baseUrl,
            ),
            loadAccount = { stored },
            saveAccount = { account ->
                if (storageAvailable) stored = account
                storageAvailable
            },
            removeAccount = { stored = null },
            nowMs = { NOW_MS },
        )
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    @Test
    fun disconnect_repeatedTapsRevokeOnce() = runBlocking {
        stored = expiredAccount()

        val results = List(2) { async(Dispatchers.Default) { session.disconnect(CLIENT_ID) } }.awaitAll()

        assertEquals(listOf(false, true), results.sorted())
        assertNull(stored)
        assertEquals(listOf("refresh-0"), twitch.refreshTokensReceived)
        assertTrue(twitch.liveAccessTokens.isEmpty())
    }

    @Test
    fun disconnect_overlappingAGoLiveRefreshNeverReusesTheRefreshToken() = runBlocking {
        stored = expiredAccount()

        val goLive = async(Dispatchers.Default) { runCatching { session.validAccount(CLIENT_ID, 0) } }
        val disconnect = async(Dispatchers.Default) { session.disconnect(CLIENT_ID) }
        goLive.await()

        assertTrue(disconnect.await())
        assertNull(stored)
        assertEquals(twitch.refreshTokensReceived.distinct(), twitch.refreshTokensReceived)
        assertTrue(twitch.liveAccessTokens.isEmpty())
    }

    @Test
    fun validAccount_overlappingRefreshesShareOneRenewal() = runBlocking {
        stored = expiredAccount()

        val accounts = List(2) {
            async(Dispatchers.Default) { session.validAccount(CLIENT_ID, 0) }
        }.awaitAll()

        assertEquals(listOf("access-1", "access-1"), accounts.map { it.accessToken })
        assertEquals(listOf("refresh-0"), twitch.refreshTokensReceived)
        assertEquals("refresh-1", stored?.refreshToken)
    }

    @Test
    fun connect_duringADisconnectKeepsTheNewCredentials() = runBlocking {
        stored = expiredAccount()
        val newAccount = expiredAccount().copy(accessToken = "new-access", refreshToken = "new-refresh")

        val disconnect = async(Dispatchers.Default) { session.disconnect(CLIENT_ID) }
        assertTrue(twitch.requestStarted.await(5, TimeUnit.SECONDS))
        session.connect(newAccount)
        disconnect.await()

        assertEquals(newAccount, stored)
    }

    @Test
    fun disconnect_revokesTheReplacementWhenItCannotBeSaved() = runBlocking {
        val original = expiredAccount()
        stored = original
        storageAvailable = false

        val error = assertFailsWith<TwitchAuthException> { session.disconnect(CLIENT_ID) }

        assertEquals("Secure token storage is unavailable", error.message)
        assertEquals(original, stored)
        assertTrue(twitch.liveAccessTokens.isEmpty())

        assertTrue(session.disconnect(CLIENT_ID))
        assertNull(stored)
    }

    @Test
    fun disconnect_retryUsesTheSavedReplacementAfterAFailedSecondRevocation() = runBlocking {
        stored = expiredAccount()
        twitch.failingRevocations = setOf("access-1")

        assertFailsWith<TwitchAuthException> { session.disconnect(CLIENT_ID) }
        assertEquals("access-1", stored?.accessToken)
        assertEquals("refresh-1", stored?.refreshToken)

        twitch.failingRevocations = emptySet()
        assertTrue(session.disconnect(CLIENT_ID))

        assertNull(stored)
        assertEquals(listOf("access-0", "access-1", "access-1"), twitch.revocationsReceived)
        assertEquals(listOf("refresh-0"), twitch.refreshTokensReceived)
        assertTrue(twitch.liveAccessTokens.isEmpty())
    }

    private fun expiredAccount() = ProviderAccount(
        provider = StreamingProvider.TWITCH,
        accessToken = "access-0",
        refreshToken = "refresh-0",
        expiresAtMs = 0L,
    )

    /** Twitch's token endpoints, with an expired first access token and single-use refresh tokens. */
    private class FakeTwitch : Dispatcher() {
        val requestStarted = CountDownLatch(1)
        val refreshTokensReceived = mutableListOf<String>()
        val revocationsReceived = mutableListOf<String>()
        val liveAccessTokens = mutableSetOf<String>()

        @Volatile
        var failingRevocations = emptySet<String>()
        private var generation = 0

        override fun dispatch(request: RecordedRequest): MockResponse {
            requestStarted.countDown()
            val form = request.body.readUtf8().split("&").associate {
                it.substringBefore("=") to it.substringAfter("=")
            }
            // Delay each answer so that operations without a lock would overlap.
            return answer(request.path, form).setBodyDelay(100, TimeUnit.MILLISECONDS)
        }

        @Synchronized
        private fun answer(path: String?, form: Map<String, String>): MockResponse = when (path) {
            "/revoke" -> revoke(form.getValue("token"))
            "/token" -> refresh(form.getValue("refresh_token"))
            else -> MockResponse().setResponseCode(404)
        }

        private fun revoke(token: String): MockResponse {
            revocationsReceived += token
            return when {
                token in failingRevocations -> MockResponse().setResponseCode(503).setBody("{}")
                liveAccessTokens.remove(token) -> MockResponse().setBody("{}")
                else -> rejected("Invalid token")
            }
        }

        private fun refresh(token: String): MockResponse {
            refreshTokensReceived += token
            if (token != "refresh-$generation") return rejected("Invalid refresh token")
            generation++
            liveAccessTokens += "access-$generation"
            return MockResponse().setBody(
                """{"access_token":"access-$generation","refresh_token":"refresh-$generation","expires_in":14400}""",
            )
        }

        private fun rejected(message: String) = MockResponse()
            .setResponseCode(400)
            .setBody("""{"status":400,"message":"$message"}""")
    }

    private companion object {
        const val CLIENT_ID = "public-client"
        const val NOW_MS = 1_000L
    }
}
