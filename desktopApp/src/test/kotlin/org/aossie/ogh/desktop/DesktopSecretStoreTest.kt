package org.aossie.ogh.desktop

import com.ogh.shared.domain.Destination
import com.ogh.shared.domain.DestinationType
import com.ogh.shared.domain.ProviderAccount
import com.ogh.shared.domain.StreamingProvider
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.aossie.ogh.desktop.platform.DesktopOs
import org.aossie.ogh.desktop.platform.DesktopPaths
import org.aossie.ogh.desktop.security.DesktopDestinationStorage
import org.aossie.ogh.desktop.security.DesktopTokenStore
import org.aossie.ogh.desktop.security.OsKeyringSecretStorage
import org.aossie.ogh.desktop.security.ProcessResult
import org.aossie.ogh.desktop.security.ProcessRunner
import org.aossie.ogh.desktop.security.SecretStorage
import org.aossie.ogh.desktop.security.TimedProcessRunner

class DesktopSecretStoreTest {

    private lateinit var tempDir: Path

    @BeforeTest
    fun setUp() {
        tempDir = Files.createTempDirectory("ogh-secret-test")
    }

    @AfterTest
    fun tearDown() {
        tempDir.toFile().deleteRecursively()
    }

    @Test
    fun desktopPaths_resolvePerOs() {
        assertEquals(
            Path.of("/home/alice/.config/ogh"),
            DesktopPaths.configDirectory(DesktopOs.LINUX, emptyMap(), "/home/alice"),
        )
        assertEquals(
            Path.of("/tmp/xdg/ogh"),
            DesktopPaths.configDirectory(DesktopOs.LINUX, mapOf("XDG_CONFIG_HOME" to "/tmp/xdg"), "/home/alice"),
        )
        assertEquals(
            Path.of("/Users/alice/Library/Application Support/ogh"),
            DesktopPaths.configDirectory(DesktopOs.MACOS, emptyMap(), "/Users/alice"),
        )
        assertEquals(
            Path.of("C:/Users/alice/AppData/Roaming/ogh"),
            DesktopPaths.configDirectory(DesktopOs.WINDOWS, mapOf("APPDATA" to "C:/Users/alice/AppData/Roaming"), "C:/Users/alice"),
        )
    }

    @Test
    fun destinationStorage_failsClosedWhenSecretStorageUnavailable() {
        val unavailable = InMemorySecretStorage(isAvailable = false)
        val storage = DesktopDestinationStorage(unavailable)
        val manual = Destination("1", "Primary", "rtmps://example.com/live", "secret-key")

        assertFalse(storage.isAvailable)
        assertFalse(storage.save(listOf(manual)))
        assertTrue(unavailable.entries.isEmpty())
        assertTrue(storage.load().isEmpty())
    }

    @Test
    fun destinationStorage_savesOnlyManualDestinationsWhenAvailable() {
        val backing = InMemorySecretStorage(isAvailable = true)
        val storage = DesktopDestinationStorage(backing)
        val manual = Destination("1", "Primary", "rtmps://example.com/live", "secret-key")
        val provider = Destination("p1", "Twitch", "Managed", "", type = DestinationType.TWITCH_OAUTH)

        assertTrue(storage.save(listOf(manual, provider)))
        assertEquals(listOf(manual), storage.load())
    }

    @Test
    fun tokenStore_savesLoadsAndRemovesProviderAccounts() {
        val backing = InMemorySecretStorage(isAvailable = true)
        val store = DesktopTokenStore(backing)
        val account = ProviderAccount(
            provider = StreamingProvider.TWITCH,
            accessToken = "access-123",
            refreshToken = "refresh-456",
            expiresAtMs = 999_999L,
            userName = "broadcaster",
            channelId = "chan-1",
        )

        assertTrue(store.saveAccount(account))
        assertEquals(1, backing.entries.size)
        assertEquals(account, DesktopTokenStore(backing).getAccount(StreamingProvider.TWITCH))

        store.removeAccount(StreamingProvider.TWITCH)
        assertNull(DesktopTokenStore(backing).getAccount(StreamingProvider.TWITCH))
    }

    @Test
    fun storages_doNotWipeCredentialsOnTransientReadError() {
        val backing = InMemorySecretStorage(isAvailable = true)
        val destStorage = DesktopDestinationStorage(backing)
        val tokenStore = DesktopTokenStore(backing)
        val manual = Destination("1", "Primary", "rtmps://example.com/live", "secret-key")
        val account = ProviderAccount(StreamingProvider.TWITCH, "access-123", "refresh-456", 999_999L)
        assertTrue(destStorage.save(listOf(manual)))
        assertTrue(tokenStore.saveAccount(account))

        backing.failNextReads = true
        val reloadDest = DesktopDestinationStorage(backing)
        val reloadTokens = DesktopTokenStore(backing)
        assertTrue(reloadDest.load().isEmpty())
        assertTrue(reloadTokens.accounts.value.isEmpty())
        assertNotNull(reloadDest.lastReadError)
        assertNotNull(reloadTokens.lastReadError)
        assertEquals(2, backing.entries.size)

        backing.failNextReads = false
        val recoveredDest = DesktopDestinationStorage(backing)
        assertEquals(listOf(manual), recoveredDest.load())
        assertNull(recoveredDest.lastReadError)
        val recoveredTokens = DesktopTokenStore(backing)
        assertEquals(account, recoveredTokens.getAccount(StreamingProvider.TWITCH))
        assertNull(recoveredTokens.lastReadError)
    }

    @Test
    fun osKeyring_linuxWithoutDbus_failsClosed() {
        val keyring = OsKeyringSecretStorage(
            os = DesktopOs.LINUX,
            dpapiFile = tempDir.resolve("secrets.dpapi.json"),
            runner = ProcessRunner { _, _ -> ProcessResult(0, "", "") },
            env = emptyMap(),
        )
        assertFalse(keyring.isAvailable)
    }

    @Test
    fun osKeyring_linuxSecretTool_pipesSecretViaStdin() {
        val recordedStdin = mutableListOf<String?>()
        val stored = mutableMapOf<String, String>()
        val runner = ProcessRunner { cmd, stdin ->
            recordedStdin += stdin
            when {
                cmd.getOrNull(1) == "lookup" && cmd.last() == "__probe__" -> ProcessResult(1, "", "")
                cmd.getOrNull(1) == "store" -> {
                    stored[cmd.last()] = stdin.orEmpty()
                    ProcessResult(0, "", "")
                }
                cmd.getOrNull(1) == "lookup" -> {
                    val value = stored[cmd.last()]
                    if (value != null) ProcessResult(0, value, "") else ProcessResult(1, "", "")
                }
                cmd.getOrNull(1) == "clear" -> {
                    stored.remove(cmd.last())
                    ProcessResult(0, "", "")
                }
                else -> ProcessResult(1, "", "unknown")
            }
        }
        val keyring = OsKeyringSecretStorage(
            os = DesktopOs.LINUX,
            dpapiFile = tempDir.resolve("secrets.dpapi.json"),
            runner = runner,
            env = mapOf("DBUS_SESSION_BUS_ADDRESS" to "unix:path=/run/user/1000/bus"),
        )

        assertTrue(keyring.isAvailable)
        keyring.write("manual_destinations_v1", "top-secret-payload")
        assertEquals("top-secret-payload", keyring.read("manual_destinations_v1"))
        assertTrue("top-secret-payload" in recordedStdin)
        keyring.remove("manual_destinations_v1")
        assertNull(keyring.read("manual_destinations_v1"))
    }

    @Test
    fun timedProcessRunner_timesOutHungChildProcess() {
        val runner = TimedProcessRunner(timeoutMs = 150L)
        val result = runner.run(listOf("sh", "-c", "sleep 10"), null)
        assertEquals(-1, result.exitCode)
        assertEquals("Timed out", result.stderr)
    }

    @Test
    fun osKeyring_macosSecurity_encodesAndDecodesBase64ViaStdin() {
        var storedScript: String? = null
        val secrets = mutableMapOf<String, String>()
        val runner = ProcessRunner { cmd, stdin ->
            when {
                cmd.contains("-i") -> {
                    storedScript = stdin
                    val token = stdin.orEmpty().trim().substringAfterLast("-w ")
                    val account = stdin.orEmpty().trim().substringAfter("-a ").substringBefore(" -w")
                    secrets[account] = token
                    ProcessResult(0, "", "")
                }
                cmd.contains("find-generic-password") -> {
                    val account = cmd[cmd.indexOf("-a") + 1]
                    val value = secrets[account]
                    if (value != null) ProcessResult(0, "$value\n", "") else ProcessResult(44, "", "")
                }
                cmd.contains("delete-generic-password") -> {
                    val account = cmd[cmd.indexOf("-a") + 1]
                    secrets.remove(account)
                    ProcessResult(0, "", "")
                }
                else -> ProcessResult(1, "", "unsupported")
            }
        }
        val keyring = OsKeyringSecretStorage(
            os = DesktopOs.MACOS,
            dpapiFile = tempDir.resolve("secrets.dpapi.json"),
            runner = runner,
            macOsSecurityAvailable = { true },
        )

        assertTrue(keyring.isAvailable)
        keyring.write("manual_destinations_v1", "mac-secret")
        assertTrue(storedScript.orEmpty().contains("add-generic-password -U"))
        assertEquals("mac-secret", keyring.read("manual_destinations_v1"))
        keyring.remove("manual_destinations_v1")
        assertNull(keyring.read("manual_destinations_v1"))
    }

    @Test
    fun osKeyring_windowsDpapi_roundTripsAndPreservesCorruptStore() {
        val dpapiFile = tempDir.resolve("secrets.dpapi.json")
        val runner = ProcessRunner { cmd, stdin ->
            val script = cmd.lastOrNull().orEmpty()
            when {
                script.contains("::Protect(") -> ProcessResult(0, "dpapi:${stdin.orEmpty()}", "")
                script.contains("::Unprotect(") -> {
                    val value = stdin.orEmpty().removePrefix("dpapi:")
                    ProcessResult(0, value, "")
                }
                script.contains("[System.Security.Cryptography.ProtectedData]") -> ProcessResult(0, "", "")
                else -> ProcessResult(1, "", "unsupported")
            }
        }
        val keyring = OsKeyringSecretStorage(
            os = DesktopOs.WINDOWS,
            dpapiFile = dpapiFile,
            runner = runner,
        )

        assertTrue(keyring.isAvailable)
        keyring.write("manual_destinations_v1", "win-secret")
        assertEquals("win-secret", keyring.read("manual_destinations_v1"))
        keyring.remove("manual_destinations_v1")
        assertNull(keyring.read("manual_destinations_v1"))

        Files.writeString(dpapiFile, "{corrupt json")
        assertFailsWith<Exception> { keyring.read("manual_destinations_v1") }
        assertFailsWith<Exception> { keyring.write("manual_destinations_v1", "new-secret") }
        assertEquals("{corrupt json", Files.readString(dpapiFile))
    }
}

internal class InMemorySecretStorage(
    override val isAvailable: Boolean,
) : SecretStorage {
    override val backendDescription: String = "InMemoryTest"
    val entries = mutableMapOf<String, String>()
    var failNextReads = false
    var writeCount = 0

    override fun write(name: String, value: String?) {
        check(isAvailable) { "Unavailable" }
        writeCount += 1
        if (value == null) entries.remove(name) else entries[name] = value
    }

    override fun read(name: String): String? {
        if (!isAvailable) return null
        if (failNextReads) error("Transient keyring IPC error")
        return entries[name]
    }

    override fun remove(vararg names: String) {
        names.forEach(entries::remove)
    }
}
