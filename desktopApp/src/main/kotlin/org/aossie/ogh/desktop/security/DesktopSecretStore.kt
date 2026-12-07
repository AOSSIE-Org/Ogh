package org.aossie.ogh.desktop.security

import com.ogh.shared.data.DestinationJsonCodec
import com.ogh.shared.domain.Destination
import com.ogh.shared.domain.DestinationType
import com.ogh.shared.domain.ProviderAccount
import com.ogh.shared.domain.StreamingProvider
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.util.Base64
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.aossie.ogh.desktop.platform.DesktopOs
import org.aossie.ogh.desktop.platform.DesktopPaths
import org.json.JSONObject

interface SecretStorage {
    val isAvailable: Boolean
    val backendDescription: String

    fun write(name: String, value: String?)
    fun read(name: String): String?
    fun remove(vararg names: String)
}

class OsKeyringSecretStorage(
    private val os: DesktopOs = DesktopPaths.currentOs(),
    private val dpapiFile: Path = DesktopPaths.dpapiSecretsFile(),
    private val runner: ProcessRunner = DefaultProcessRunner,
    private val env: Map<String, String> = System.getenv(),
    private val macOsSecurityAvailable: () -> Boolean = { Files.isExecutable(Path.of("/usr/bin/security")) },
) : SecretStorage {

    override val isAvailable: Boolean by lazy { probeAvailability() }

    override val backendDescription: String
        get() = when (os) {
            DesktopOs.LINUX -> "Freedesktop Secret Service"
            DesktopOs.MACOS -> "macOS Keychain"
            DesktopOs.WINDOWS -> "Windows DPAPI"
            DesktopOs.OTHER -> "Unsupported OS keyring"
        }

    override fun write(name: String, value: String?) {
        check(isAvailable) { "$backendDescription is unavailable" }
        if (value == null) {
            remove(name)
            return
        }
        when (os) {
            DesktopOs.LINUX -> {
                val res = runner.run(
                    command = listOf(
                        "secret-tool",
                        "store",
                        "--label=Ogh ($name)",
                        ATTR_SERVICE,
                        SERVICE_NAME,
                        ATTR_KEY,
                        name,
                    ),
                    stdin = value,
                )
                check(res.exitCode == 0) { "Failed to store credential in Secret Service" }
            }
            DesktopOs.MACOS -> {
                val encodedValue = Base64.getEncoder()
                    .encodeToString(value.toByteArray(StandardCharsets.UTF_8))
                val script = "add-generic-password -U -s $SERVICE_NAME -a ${sanitizeKey(name)} -w $encodedValue\n"
                val res = runner.run(listOf("/usr/bin/security", "-i"), stdin = script)
                check(res.exitCode == 0) { "Failed to store credential in macOS Keychain" }
            }
            DesktopOs.WINDOWS -> writeDpapi(name, value)
            DesktopOs.OTHER -> error("OS credential storage is unsupported")
        }
    }

    override fun read(name: String): String? {
        if (!isAvailable) return null
        return when (os) {
            DesktopOs.LINUX -> {
                val res = runner.run(
                    command = listOf(
                        "secret-tool",
                        "lookup",
                        ATTR_SERVICE,
                        SERVICE_NAME,
                        ATTR_KEY,
                        name,
                    ),
                )
                when (res.exitCode) {
                    0 -> res.stdout
                    1 -> null
                    else -> throw IllegalStateException("Failed to read credential from Secret Service")
                }
            }
            DesktopOs.MACOS -> {
                val res = runner.run(
                    command = listOf(
                        "/usr/bin/security",
                        "find-generic-password",
                        "-s",
                        SERVICE_NAME,
                        "-a",
                        sanitizeKey(name),
                        "-w",
                    ),
                )
                if (res.exitCode == 0) {
                    String(Base64.getDecoder().decode(res.stdout.trim()), StandardCharsets.UTF_8)
                } else {
                    null
                }
            }
            DesktopOs.WINDOWS -> readDpapi(name)
            DesktopOs.OTHER -> null
        }
    }

    override fun remove(vararg names: String) {
        if (!isAvailable) return
        names.forEach { name ->
            when (os) {
                DesktopOs.LINUX -> runner.run(
                    listOf("secret-tool", "clear", ATTR_SERVICE, SERVICE_NAME, ATTR_KEY, name),
                )
                DesktopOs.MACOS -> runner.run(
                    listOf("/usr/bin/security", "delete-generic-password", "-s", SERVICE_NAME, "-a", sanitizeKey(name)),
                )
                DesktopOs.WINDOWS -> removeDpapi(name)
                DesktopOs.OTHER -> Unit
            }
        }
    }

    private fun probeAvailability(): Boolean = when (os) {
        DesktopOs.LINUX -> {
            val hasDbus = !env["DBUS_SESSION_BUS_ADDRESS"].isNullOrBlank()
            if (!hasDbus) {
                false
            } else {
                val probe = runCatching {
                    runner.run(
                        listOf(
                            "secret-tool",
                            "lookup",
                            ATTR_SERVICE,
                            SERVICE_NAME,
                            ATTR_KEY,
                            "__probe__",
                        ),
                    )
                }.getOrNull()
                probe != null && (probe.exitCode == 0 || probe.exitCode == 1)
            }
        }
        DesktopOs.MACOS -> macOsSecurityAvailable()
        DesktopOs.WINDOWS -> {
            val probe = runCatching {
                runner.run(
                    listOf(
                        "powershell",
                        "-NoProfile",
                        "-NonInteractive",
                        "-Command",
                        "Add-Type -AssemblyName System.Security; [System.Security.Cryptography.ProtectedData] | Out-Null",
                    ),
                )
            }.getOrNull()
            probe?.exitCode == 0
        }
        DesktopOs.OTHER -> false
    }

    private fun writeDpapi(name: String, value: String) {
        val plainBase64 = Base64.getEncoder().encodeToString(value.toByteArray(StandardCharsets.UTF_8))
        val psCommand = """
            Add-Type -AssemblyName System.Security
            ${'$'}b64 = [Console]::In.ReadToEnd().Trim()
            ${'$'}bytes = [Convert]::FromBase64String(${'$'}b64)
            ${'$'}protected = [System.Security.Cryptography.ProtectedData]::Protect(${'$'}bytes, ${'$'}null, [System.Security.Cryptography.DataProtectionScope]::CurrentUser)
            [Console]::Out.Write([Convert]::ToBase64String(${'$'}protected))
        """.trimIndent()
        val res = runner.run(
            listOf("powershell", "-NoProfile", "-NonInteractive", "-Command", psCommand),
            stdin = plainBase64,
        )
        check(res.exitCode == 0 && res.stdout.isNotBlank()) { "Windows DPAPI encryption failed" }
        val json = loadDpapiJson()
        json.put(name, res.stdout.trim())
        saveDpapiJson(json)
    }

    private fun readDpapi(name: String): String? {
        val json = loadDpapiJson()
        if (!json.has(name)) return null
        val protectedBase64 = json.getString(name)
        val psCommand = """
            Add-Type -AssemblyName System.Security
            ${'$'}b64 = [Console]::In.ReadToEnd().Trim()
            ${'$'}protected = [Convert]::FromBase64String(${'$'}b64)
            ${'$'}bytes = [System.Security.Cryptography.ProtectedData]::Unprotect(${'$'}protected, ${'$'}null, [System.Security.Cryptography.DataProtectionScope]::CurrentUser)
            [Console]::Out.Write([Convert]::ToBase64String(${'$'}bytes))
        """.trimIndent()
        val res = runner.run(
            listOf("powershell", "-NoProfile", "-NonInteractive", "-Command", psCommand),
            stdin = protectedBase64,
        )
        check(res.exitCode == 0) { "Windows DPAPI decryption failed" }
        return String(Base64.getDecoder().decode(res.stdout.trim()), StandardCharsets.UTF_8)
    }

    private fun removeDpapi(name: String) {
        if (!Files.exists(dpapiFile)) return
        val json = loadDpapiJson()
        json.remove(name)
        saveDpapiJson(json)
    }

    private fun loadDpapiJson(): JSONObject {
        if (!Files.exists(dpapiFile)) return JSONObject()
        val content = Files.readString(dpapiFile, StandardCharsets.UTF_8)
        return JSONObject(content.ifBlank { "{}" })
    }

    private fun saveDpapiJson(json: JSONObject) {
        DesktopPaths.writeStringAtomically(dpapiFile, json.toString())
    }

    private fun sanitizeKey(name: String): String = name.replace(Regex("[^A-Za-z0-9._-]"), "_")

    private companion object {
        const val SERVICE_NAME = "org.aossie.ogh.desktop"
        const val ATTR_SERVICE = "service"
        const val ATTR_KEY = "key"
    }
}

data class ProcessResult(
    val exitCode: Int,
    val stdout: String,
    val stderr: String,
)

fun interface ProcessRunner {
    fun run(command: List<String>, stdin: String?): ProcessResult
}

private fun ProcessRunner.run(command: List<String>): ProcessResult = run(command, null)

class TimedProcessRunner(
    private val timeoutMs: Long = 15_000L,
) : ProcessRunner {
    override fun run(command: List<String>, stdin: String?): ProcessResult {
        val process = ProcessBuilder(command).start()
        if (stdin != null) {
            runCatching {
                process.outputStream.bufferedWriter(StandardCharsets.UTF_8).use { writer ->
                    writer.write(stdin)
                }
            }
        } else {
            runCatching { process.outputStream.close() }
        }
        val stdoutFuture = CompletableFuture.supplyAsync {
            runCatching { process.inputStream.bufferedReader(StandardCharsets.UTF_8).readText() }.getOrDefault("")
        }
        val stderrFuture = CompletableFuture.supplyAsync {
            runCatching { process.errorStream.bufferedReader(StandardCharsets.UTF_8).readText() }.getOrDefault("")
        }
        val finished = process.waitFor(timeoutMs, TimeUnit.MILLISECONDS)
        if (!finished) {
            process.destroyForcibly()
            stdoutFuture.cancel(true)
            stderrFuture.cancel(true)
            runCatching { process.inputStream.close() }
            runCatching { process.errorStream.close() }
            return ProcessResult(exitCode = -1, stdout = "", stderr = "Timed out")
        }
        val stdout = runCatching { stdoutFuture.get(1, TimeUnit.SECONDS) }.getOrDefault("")
        val stderr = runCatching { stderrFuture.get(1, TimeUnit.SECONDS) }.getOrDefault("")
        return ProcessResult(exitCode = process.exitValue(), stdout = stdout, stderr = stderr)
    }
}

val DefaultProcessRunner: ProcessRunner = TimedProcessRunner()

/** Persists manual RTMP destinations through fail-closed desktop [SecretStorage]. */
class DesktopDestinationStorage(
    private val secretStorage: SecretStorage,
) {
    val isAvailable: Boolean
        get() = secretStorage.isAvailable

    @Volatile
    var lastReadError: String? = null
        private set

    fun load(): List<Destination> {
        lastReadError = null
        if (!secretStorage.isAvailable) return emptyList()
        val encoded = runCatching { secretStorage.read(STORAGE_KEY) }
            .onFailure {
                lastReadError = "Could not read saved destinations from ${secretStorage.backendDescription}"
            }
            .getOrNull() ?: return emptyList()
        return runCatching {
            DestinationJsonCodec.decode(encoded)
        }.onFailure {
            secretStorage.remove(STORAGE_KEY)
        }.getOrDefault(emptyList())
    }

    fun save(destinations: List<Destination>): Boolean {
        if (!secretStorage.isAvailable) return false
        val manual = destinations.filter { it.type == DestinationType.RTMP_MANUAL }
        return runCatching {
            secretStorage.write(STORAGE_KEY, DestinationJsonCodec.encode(manual))
        }.isSuccess
    }

    private companion object {
        const val STORAGE_KEY = "manual_destinations_v1"
    }
}

class DesktopTokenStore(
    private val secretStorage: SecretStorage,
) {
    val isAvailable: Boolean
        get() = secretStorage.isAvailable

    @Volatile
    var lastReadError: String? = null
        private set

    private val _accounts = MutableStateFlow<Map<StreamingProvider, ProviderAccount>>(emptyMap())
    val accounts: StateFlow<Map<StreamingProvider, ProviderAccount>> = _accounts.asStateFlow()

    init {
        loadAll()
    }

    fun saveAccount(account: ProviderAccount): Boolean {
        if (!secretStorage.isAvailable) return false
        val encoded = encodeAccount(account)
        val stored = runCatching {
            secretStorage.write(accountKey(account.provider), encoded)
        }.isSuccess
        if (!stored) return false

        val updated = _accounts.value.toMutableMap()
        updated[account.provider] = account
        _accounts.value = updated
        return true
    }

    fun removeAccount(provider: StreamingProvider) {
        runCatching { secretStorage.remove(accountKey(provider)) }
        val updated = _accounts.value.toMutableMap()
        updated.remove(provider)
        _accounts.value = updated
    }

    fun getAccount(provider: StreamingProvider): ProviderAccount? = _accounts.value[provider]

    private fun loadAll() {
        lastReadError = null
        if (!secretStorage.isAvailable) return
        val loaded = mutableMapOf<StreamingProvider, ProviderAccount>()
        for (provider in StreamingProvider.entries) {
            val raw = runCatching { secretStorage.read(accountKey(provider)) }
                .onFailure {
                    lastReadError = "Could not read saved accounts from ${secretStorage.backendDescription}"
                }
                .getOrNull() ?: continue
            runCatching {
                decodeAccount(provider, raw)
            }.onSuccess { account ->
                loaded[provider] = account
            }.onFailure {
                removeAccount(provider)
            }
        }
        _accounts.value = loaded
    }

    private fun accountKey(provider: StreamingProvider): String = "${provider.name}_account_v1"

    private fun encodeAccount(account: ProviderAccount): String = JSONObject().apply {
        put("accessToken", account.accessToken)
        put("refreshToken", account.refreshToken)
        put("expiresAtMs", account.expiresAtMs)
        put("userName", account.userName)
        put("channelId", account.channelId)
    }.toString()

    private fun decodeAccount(provider: StreamingProvider, raw: String): ProviderAccount {
        val json = JSONObject(raw)
        val accessToken = json.getString("accessToken")
        require(accessToken.isNotBlank()) { "Blank access token" }
        val refreshToken = if (json.has("refreshToken") && !json.isNull("refreshToken")) {
            json.getString("refreshToken").takeIf(String::isNotBlank)
        } else {
            null
        }
        return ProviderAccount(
            provider = provider,
            accessToken = accessToken,
            refreshToken = refreshToken,
            expiresAtMs = json.optLong("expiresAtMs", 0L),
            userName = json.optString("userName", ""),
            channelId = json.optString("channelId", ""),
        )
    }
}
