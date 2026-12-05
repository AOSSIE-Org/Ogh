package org.aossie.ogh.testing

import android.Manifest
import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.rule.GrantPermissionRule
import androidx.test.uiautomator.By
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.UiObject2
import com.ogh.shared.domain.AppSettings
import com.ogh.shared.domain.AudioSettings
import com.ogh.shared.domain.Destination
import com.ogh.shared.domain.Resolution
import com.ogh.shared.domain.StreamingProvider
import com.ogh.shared.domain.VideoSettings
import com.ogh.shared.domain.VideoSource
import java.util.regex.Pattern
import kotlinx.coroutines.runBlocking
import org.aossie.ogh.MainActivity
import org.aossie.ogh.ScreenCaptureService
import org.aossie.ogh.data.SecureDestinationStorage
import org.aossie.ogh.data.SettingsRepository
import org.aossie.ogh.oauth.TokenManager
import org.junit.rules.ExternalResource
import org.junit.rules.RuleChain
import org.junit.rules.TestRule
import org.junit.runner.Description
import org.junit.runners.model.MultipleFailureException
import org.junit.runners.model.Statement

/**
 * JUnit rule that grants required media permissions, initializes [OghDeviceDriver],
 * and runs every teardown step independently so one cleanup failure never skips another.
 */
class OghTestRule : TestRule {

    internal lateinit var driver: OghDeviceDriver
        private set
    var scenario: ActivityScenario<MainActivity>? = null

    private val permissionRule: GrantPermissionRule =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            GrantPermissionRule.grant(Manifest.permission.CAMERA, Manifest.permission.POST_NOTIFICATIONS)
        } else {
            GrantPermissionRule.grant(Manifest.permission.CAMERA)
        }

    private val lifecycleRule = object : ExternalResource() {
        override fun before() {
            driver = OghDeviceDriver()
            driver.removeProviderAccounts()
        }

        override fun after() {
            val errors = mutableListOf<Throwable>()
            runCatching { scenario?.close() }.onFailure(errors::add)
            scenario = null
            if (::driver.isInitialized) {
                runCatching { driver.stopStreamingService() }.onFailure(errors::add)
                runCatching { driver.clearTestData() }.onFailure(errors::add)
                runCatching { driver.restoreRotation() }.onFailure(errors::add)
            }
            MultipleFailureException.assertEmpty(errors)
        }
    }

    override fun apply(base: Statement, description: Description): Statement =
        RuleChain.outerRule(permissionRule).around(lifecycleRule).apply(base, description)
}

/**
 * Instrumented end-to-end driver that seeds app persistence, inspects service state,
 * and interacts with app and OS UI via UiAutomator.
 */
internal class OghDeviceDriver {

    data class RotationState(val accelerometerRotation: String?, val userRotation: String?)

    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val device = UiDevice.getInstance(instrumentation)
    private val targetContext: Context = instrumentation.targetContext.applicationContext
    private var initialRotation: RotationState? = null
    private var rotationChanged = false

    fun removeProviderAccounts() {
        val tokenManager = TokenManager(targetContext)
        StreamingProvider.entries.forEach(tokenManager::removeAccount)
    }

    /** Seeds silent settings (audio off avoids RECORD_AUDIO / extra projection prompts). */
    fun seedSettings(source: VideoSource, lockOrientation: Boolean = true) {
        runBlocking {
            SettingsRepository(targetContext).save(
                AppSettings(
                    videoSettings = VideoSettings(
                        source = source,
                        resolution = Resolution.HD_720,
                        fps = 30,
                        bitrate = 2_000_000,
                        lockOrientation = lockOrientation,
                        keepScreenAwake = true,
                        pauseImageUri = null,
                    ),
                    audioSettings = AudioSettings(
                        enableMicrophone = false,
                        enableSystemAudio = false,
                        bitrate = 128_000,
                        sampleRate = 44_100,
                        stereo = false,
                    ),
                ),
            )
        }
    }

    fun seedDestinations(vararg sinks: LocalRtmpSink) {
        require(sinks.isNotEmpty())
        val storage = SecureDestinationStorage(targetContext)
        val expected = sinks.mapIndexed { i, sink ->
            Destination(
                id = "instrumented-$i",
                name = "Test ${i + 1}",
                rtmpUrl = sink.url,
                streamKey = sink.streamKey,
                enabled = true,
                colorHex = Destination.DEFAULT_COLOR_HEX,
            )
        }
        storage.save(expected)
        val persisted = storage.load()
        check(
            persisted.map { Triple(it.rtmpUrl, it.streamKey, it.enabled) } ==
                expected.map { Triple(it.rtmpUrl, it.streamKey, it.enabled) },
        ) {
            "Persisted test destinations mismatch: expected=${expected.map { it.rtmpUrl }} got=${persisted.map { it.rtmpUrl }}"
        }
    }

    /** Removes seeded test destinations and resets settings to defaults after a test run. */
    fun clearTestData() {
        val errors = mutableListOf<Throwable>()
        runCatching { SecureDestinationStorage(targetContext).save(emptyList()) }.onFailure(errors::add)
        runCatching { runBlocking { SettingsRepository(targetContext).save(AppSettings()) } }.onFailure(errors::add)
        MultipleFailureException.assertEmpty(errors)
    }

    fun launchMainActivity(): ActivityScenario<MainActivity> =
        ActivityScenario.launch(MainActivity::class.java)

    fun hasText(text: String, ignoreCase: Boolean = false): Boolean =
        findObject(text, ignoreCase) != null

    fun waitForText(text: String, timeoutMs: Long = 30_000): Boolean =
        awaitUntil(timeoutMs, pollMs = 100) { hasText(text) }

    /** Retries Go Live until persisted settings finish loading and active UI appears. */
    fun startStream(timeoutMs: Long = 30_000, requireClick: Boolean = false) =
        tapGoLiveUntil(timeoutMs, "active UI", requireClick) { hasActiveUi() }

    /** Retries Go Live for screen capture until the OS MediaProjection dialog appears. */
    fun openScreenConsentDialog(timeoutMs: Long = 30_000) =
        tapGoLiveUntil(timeoutMs, "screen consent dialog", requireClick = false) {
            hasText("Cancel", ignoreCase = true)
        }

    private inline fun tapGoLiveUntil(
        timeoutMs: Long,
        target: String,
        requireClick: Boolean,
        ready: () -> Boolean,
    ) {
        var clicked = false
        val deadline = System.nanoTime() + timeoutMs * 1_000_000L
        while (System.nanoTime() < deadline) {
            if ((!requireClick || clicked) && ready()) return
            if (hasText("Go Live")) {
                if (runCatching { clickText("Go Live", timeoutMs = 2_000) }.isSuccess) clicked = true
            }
            repeat(8) {
                if ((!requireClick || clicked) && ready()) return
                Thread.sleep(100)
            }
        }
        throw AssertionError("Stream never reached $target (clicked=$clicked). Visible: ${visibleTexts()}")
    }

    private fun hasActiveUi(): Boolean =
        hasText("Preparing…") || hasText("Stop") || hasText("Hide Video")

    fun stopStream(timeoutMs: Long = 30_000) {
        clickText("Stop", timeoutMs = timeoutMs)
        clickText("End Stream", timeoutMs = timeoutMs)
        assertAwait(waitForText("Go Live", timeoutMs = timeoutMs)) {
            "Go Live did not return after Stop. Visible: ${visibleTexts()}"
        }
    }

    fun waitUntilIdle() = instrumentation.waitForIdleSync()

    fun isServiceStreaming(): Boolean {
        var streaming = false
        instrumentation.runOnMainSync { streaming = ScreenCaptureService.instance?.isStreaming() == true }
        return streaming
    }

    fun clickText(text: String, timeoutMs: Long = 20_000, ignoreCase: Boolean = false) {
        val ok = awaitUntil(timeoutMs, pollMs = 100) {
            val obj = findObject(text, ignoreCase) ?: return@awaitUntil false
            runCatching {
                obj.click()
                true
            }.getOrDefault(false)
        }
        if (!ok) throw AssertionError("Could not click '$text'. Visible: ${visibleTexts()}")
    }

    fun shell(command: String): String = device.executeShellCommand(command)

    fun requestLandscapeRotation(timeoutMs: Long = 5_000) {
        if (initialRotation == null) {
            initialRotation = readRotationState()
        }
        rotationChanged = true // Arm before writing so partial setup is reverted in teardown.
        shell("settings put system accelerometer_rotation 0")
        shell("settings put system user_rotation 1")
        var accel = ""
        var user = ""
        val ok = awaitUntil(timeoutMs, pollMs = 100) {
            accel = shell("settings get system accelerometer_rotation").trim()
            user = shell("settings get system user_rotation").trim()
            accel == "0" && user == "1"
        }
        if (!ok) throw AssertionError("Landscape rotation did not apply (accel=$accel, user=$user)")
        waitUntilIdle()
    }

    fun restoreRotation() {
        if (!rotationChanged) return
        val state = initialRotation ?: return
        applySetting("user_rotation", state.userRotation)
        applySetting("accelerometer_rotation", state.accelerometerRotation)
        val actualUser = readSystemSetting("user_rotation")
        val actualAccel = readSystemSetting("accelerometer_rotation")
        check(actualUser == state.userRotation && actualAccel == state.accelerometerRotation) {
            "Rotation restore mismatch (expected=${state.userRotation}/${state.accelerometerRotation}, got=$actualUser/$actualAccel)"
        }
        rotationChanged = false
    }

    private fun applySetting(key: String, value: String?) {
        if (value == null) shell("settings delete system $key")
        else shell("settings put system $key $value")
    }

    fun stopStreamingService() {
        val errors = mutableListOf<Throwable>()
        runCatching { instrumentation.runOnMainSync { ScreenCaptureService.instance?.finishSession() } }.onFailure(errors::add)
        runCatching { targetContext.stopService(Intent(targetContext, ScreenCaptureService::class.java)) }.onFailure(errors::add)
        MultipleFailureException.assertEmpty(errors)
    }

    private fun readRotationState(): RotationState = RotationState(
        accelerometerRotation = readSystemSetting("accelerometer_rotation"),
        userRotation = readSystemSetting("user_rotation"),
    )

    private fun readSystemSetting(key: String): String? =
        shell("settings get system $key").trim().takeUnless { it.isEmpty() || it == "null" }

    private fun findObject(text: String, ignoreCase: Boolean = false): UiObject2? {
        val pattern = if (ignoreCase) Pattern.compile(Pattern.quote(text), Pattern.CASE_INSENSITIVE) else null
        return device.findObject(pattern?.let(By::text) ?: By.text(text))
            ?: device.findObject(pattern?.let(By::desc) ?: By.desc(text))
    }

    private fun visibleTexts(): List<String> = runCatching {
        val anyNonEmpty = Pattern.compile(".+", Pattern.DOTALL)
        val texts = device.findObjects(By.text(anyNonEmpty)).mapNotNull { runCatching { it.text }.getOrNull() }
        val descs = device.findObjects(By.desc(anyNonEmpty)).mapNotNull { runCatching { it.contentDescription }.getOrNull() }
        (texts + descs).filter(String::isNotBlank).distinct().take(80)
    }.getOrDefault(emptyList())
}

internal inline fun awaitUntil(
    timeoutMs: Long,
    pollMs: Long = 50,
    check: () -> Boolean,
): Boolean {
    val deadline = System.nanoTime() + timeoutMs * 1_000_000L
    while (System.nanoTime() < deadline) {
        if (check()) return true
        Thread.sleep(pollMs)
    }
    return check()
}

internal inline fun assertAwait(condition: Boolean, lazyMessage: () -> String) {
    if (!condition) throw AssertionError(lazyMessage())
}
