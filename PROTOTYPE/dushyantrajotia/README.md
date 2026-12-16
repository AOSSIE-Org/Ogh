# Ogh — GSoC 2027 Prototype Submission (`dushyantrajotia`)

Consolidated GSoC 2027 MVP submission extending Ogh's Kotlin Multiplatform + Android codebase (`upstream/master` at `f9de847`) with:

1. **Cross-Platform Desktop Application Foundation (`#17`, `ADR-019`)** — `:desktopApp` Compose Multiplatform (JVM) module sharing `shared/` screens, `OghNavigationState`, `SettingsJsonCodec`, `DestinationJsonCodec`, `PlatformCapabilities`, and `PlatformMediaBackend`, with atomic non-secret config persistence (`DesktopSettingsStore`), unreadable-file overwrite protection, surfaced save/load failure warnings, session-only in-memory RTMP keys (`DesktopDestinationStore`), and headless `--smoke-test` CI verification.
2. **Windows Native Capture & Single-Encode Multi-Destination RTMP/RTMPS Streaming (`#20`, `ADR-020`)** — `WindowsMediaBackend`, `WindowsDeviceCatalog`, `WindowsCaptureProducers`, `DesktopPreviewFrame`, `DesktopPauseSlate`, `FfmpegCommandBuilder`, `FfmpegLogRedactor`, and `FfmpegSingleEncodeSession` encoding one H.264/AAC stream and fanning out via `ffmpeg -f tee` (`[f=flv:onfail=ignore]`), with secret redaction and explicit capability gating when `ffmpeg.exe` or loopback audio devices are absent.
3. **Unified Live Chat Feasibility Verdict & Native `ChatPanel` (`#26`, `ADR-021`)** — Platform-by-platform feasibility analysis (YouTube Live, Twitch, Kick, TikTok LIVE, Instagram Live, Facebook Live) placing multi-platform unified chat under the Cloud Services Interface (`chat.unified`), plus `ChatTransport`, `UnifiedChatController` (chronological merge, bounded history, explicit single-destination writable reply routing, reconnect/error isolation from `StreamState`), and floating `ChatPanel` wired into both `MainActivity` (Android) and `DesktopApp` (Desktop).

---

## Visual Showcase

* **Walkthrough video (`30.8s`, `1040×740`, H.264 MP4):** [`assets/ogh-prototype-mvp-showcase.mp4`](./assets/ogh-prototype-mvp-showcase.mp4)
* **Video highlights:** Fresh desktop onboarding (`Settings`, `Stream` tab locked, OAuth buttons disabled) → configuring video quality (`1080p`, `60 fps`, `6 Mbps`) → **Platforms** disabled state → **Destinations** session-only notice → **Add Destination** → **Preview** with capability gating, destination chip, and floating **Live Chat** (`ChatPanel`) toggle → **About** (`Desktop JVM`, sanitized repo links, privacy card) → restart transition proving settings persisted to `app_settings.json` while session-only manual RTMP credentials cleared cleanly.

| Screen / State | Screenshot |
|---|---|
| **1. Fresh launch (`Set up Ogh`, `Stream` tab & OAuth disabled)** | <img src="./assets/photos/01-settings-onboarding.png" width="440"> |
| **2. Platforms (explicitly unavailable on desktop foundation)** | <img src="./assets/photos/02-accounts-disabled.png" width="440"> |
| **3. Destinations (empty + session-only RTMP memory notice)** | <img src="./assets/photos/03-destinations-empty-notice.png" width="440"> |
| **4. Add Destination (validated manual RTMP form)** | <img src="./assets/photos/04-add-destination-form.png" width="440"> |
| **5. Destinations populated (`Stream` bottom tab enabled)** | <img src="./assets/photos/05-destinations-populated.png" width="440"> |
| **6. Preview (capability notice, disabled controls, destination chip)** | <img src="./assets/photos/06-preview-desktop-gated.png" width="440"> |
| **7. Preview with Unified Live Chat panel (`ChatPanel`)** | <img src="./assets/photos/06b-preview-unified-chat.png" width="440"> |
| **8. Settings configured (`1080p`, `60 fps`, `6 Mbps`)** | <img src="./assets/photos/07-settings-configured.png" width="440"> |
| **9. About (`Desktop JVM`, build/OS info, links, desktop privacy)** | <img src="./assets/photos/08-about-desktop.png" width="440"> |
| **10. After restart (preferences retained, session destinations cleared)** | <img src="./assets/photos/09-after-restart-persisted.png" width="440"> |

---

## Key Files & Documentation

* **Project documentation:** [`PROJECT_README.md`](./PROJECT_README.md), [`SPECIFICATION.md`](./SPECIFICATION.md) (§16–§17), [`DECISIONS.md`](./DECISIONS.md) (`ADR-019`, `ADR-020`, `ADR-021`), [`PRIVACY.md`](./PRIVACY.md), [`CHANGELOG.md`](./CHANGELOG.md), [`AGENTS.md`](./AGENTS.md)
* **Shared platform & chat contracts (`shared/src/commonMain/kotlin/com/ogh/shared/`):**
  * `domain/PlatformCapabilities.kt`, `media/PlatformMediaBackend.kt`, `data/AppSettingsStore.kt`, `ui/navigation/OghNavigator.kt`
  * `chat/ChatModels.kt`, `chat/UnifiedChatController.kt`, `ui/ChatPanel.kt`
* **Desktop & Windows capture/encoding (`desktopApp/src/main/kotlin/org/aossie/ogh/desktop/`):**
  * `DesktopApp.kt`, `DesktopAppController.kt`, `DesktopPaths.kt`, `DesktopSettingsStore.kt`, `DesktopDestinationStore.kt`, `Main.kt`
  * `media/FfmpegSingleEncodeSession.kt`, `media/FfmpegCommandBuilder.kt`, `media/FfmpegExecutable.kt`, `media/DesktopPauseSlate.kt`, `media/DesktopPreviewBackend.kt`
  * `media/windows/WindowsMediaBackend.kt`, `media/windows/WindowsDeviceCatalog.kt`, `media/windows/WindowsCaptureProducers.kt`
* **Android preservation (`androidApp/`):**
  * Existing `ScreenCaptureService`, `OutputSessionTracker`, `DestinationStatusRouter`, `StreamViewModel`, Android Keystore encryption, and `TokenManager` are preserved; `MainActivity`, `SettingsRepository`, and `SecureDestinationStorage` delegate navigation, JSON codecs, and `ChatPanel` to `shared/`.

---

## Reproducible Setup & Verification

Run from inside this submission folder (`PROTOTYPE/dushyantrajotia/`) using the Nix dev shell (`flake.nix`, JDK 17, Android SDK, FFmpeg 8.1.2, Gradle):

```bash
cd PROTOTYPE/dushyantrajotia
nix develop --command ./gradlew \
  :shared:jvmTest \
  :desktopApp:test \
  :androidApp:testDebugUnitTest \
  :androidApp:lintDebug \
  :androidApp:assembleDebug \
  :desktopApp:createDistributable \
  :desktopApp:run --args="--smoke-test" \
  --console=plain
```

### Verification status & known limitations
* **Verified locally in `nix develop` (with pinned Gradle `8.14.4`):**
  * `:shared:jvmTest` (including `JsonCodecsTest`, `OghNavigatorAndMediaTest`, `UnifiedChatControllerTest`, `SessionDestinationSummaryTest`) — passed.
  * `:desktopApp:test` (including `DesktopAppControllerTest`, `DesktopSettingsStoreTest`, `FfmpegCommandBuilderTest`, `DesktopFfmpegPipelineTest` real FFmpeg encode pipeline test, `WindowsDeviceCatalogTest`, `WindowsMediaBackendTest`) — passed.
  * `:androidApp:testDebugUnitTest`, `:androidApp:lintDebug` (0 errors), `:androidApp:assembleDebug`, `:desktopApp:createDistributable`, and `:desktopApp:run --args="--smoke-test"` — passed.
* **Not executed in this environment / hardware caveats:**
  * `./gradlew` (`8.14.5` wrapper download) failed locally due to `release-assets.githubusercontent.com` TLS resets from this network; CI runs the wrapper directly.
  * Live physical Windows host `gdigrab`/`dshow` webcam/loopback capture and Android emulator `maestro test .maestro` / `:androidApp:connectedDebugAndroidTest` were not run on physical Windows hardware or a local emulator here (the Windows backend runs FFmpeg `-f tee` tests via synthetic frames in `DesktopFfmpegPipelineTest` and unit-tested command/device parsing).
  * Unified Chat currently ships wired to `UnconfiguredChatTransport`; multi-platform provider delivery depends on Cloud-OGH's Cloud Services Interface (`chat.unified`, `#25`).
