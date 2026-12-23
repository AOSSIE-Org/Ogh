# Ogh

Ogh is a local-first Android broadcasting app. It captures a screen or camera,
combines the selected audio, encodes once, and publishes to one or more enabled
RTMP destinations. It has no ads, analytics, watermarks, Ogh account, hosted
media relay, or embedded client secret.

Ogh is meant to work without Google Play Services: manual RTMP is fully local,
YouTube authorization uses the system browser with PKCE, and Twitch uses its
public device flow. A capable browser is still required for provider sign-in.

The name **Ogh** comes from Sanskrit *ogha* (ओघ): a stream, current, torrent, or
continuous flow. It is pronounced approximately “ohg.”

<h3 align="center">A collaborative effort by</h3>

<table align="center">
  <tr>
    <td align="center" width="150">
      <a href="https://github.com/everhush">
        <img src="https://avatars.githubusercontent.com/u/361989997" width="90" alt="Everhush">
        <br>
        <strong>Everhush</strong>
      </a>
    </td>
    <td align="center" width="150">
      <a href="https://github.com/AOSSIE-Org">
        <img src="https://avatars.githubusercontent.com/u/38881995" width="90" alt="AOSSIE">
        <br>
        <strong>AOSSIE</strong>
      </a>
    </td>
  </tr>
</table>

## Showcase :

> By [Manul Sahu](https://github.com/manulsahu)


<div align="center">

https://github.com/user-attachments/assets/9e8a16a1-34c3-4eb8-af97-001fa7e13671

</div>

## Features

- Full-screen camera preview plus screen, back-camera, or front-camera video.
- Natural-aspect camera preview whose viewport follows the preview surface and
  whose camera image remains physically upright independently of Android
  auto-rotate.
- Camera streams use a stable landscape encoder canvas. Physical device
  orientation keeps the encoded camera image upright, while preview orientation
  is corrected independently so the local viewfinder remains stable.
- Screen/camera and front/back camera switching during a live session without
  rebuilding healthy RTMP outputs.
- Microphone and system-audio controls may be changed while live. Enabling a
  new capture capability may request RECORD_AUDIO permission or MediaProjection
  consent. A denied or failed change leaves the previous audio source active.
- Simultaneous manual RTMP, YouTube, and Twitch destinations through one encode
  pipeline. Use RTMPS whenever the destination supports it. RTMP does not encrypt the
  stream or stream key while they travel across the network.
- **Hide Video** without ending the broadcast or its audio: Ogh shows its logo
  or a selected local image until video is shown again.
- Scenes: named, reusable setups that each keep their own source and up to
  five image or text layers drawn into the stream, switchable from Preview
  before or during a broadcast. Layers are placed, resized, rotated, cropped,
  and locked on an editor canvas that previews the output.
- Persistent video, audio, pause-image, scene, and stream-metadata settings.
- Dropdown presets from 360p through 2160p, 15–60 fps, and 0.8–35 Mbps.
- Android Keystore encryption for OAuth tokens and manual stream keys.
- Foreground streaming with explicit Android capture indicators.

Playback audio requires Android 10 or newer and the source app must permit
capture. Ogh supports Android 7.0 (API 24) and newer.

## Install

Tagged releases publish a signed APK and SHA-256 checksum on GitHub Releases.
Normal CI runs also upload their tested debug APK as a workflow artifact. To
build a debug APK locally:

```bash
nix develop --command ./gradlew :androidApp:assembleDebug
```

The APK is written under `androidApp/build/outputs/apk/debug/`.
Maintainers can create a release from **GitHub Actions → Release → Run
workflow** after configuring the signing secrets described in
[Tagged releases](#tagged-releases).

## Configure and use

Manual RTMP needs the server URL and stream key supplied by the destination.
Maintainers enabling built-in account connections must register the tracked
public client IDs described in [OAUTH_SETUP.md](OAUTH_SETUP.md). End users do not
provide an application client secret.

1. A fresh install opens Settings. Connect YouTube or Twitch, or add a manual
   RTMP target; Preview becomes available once a destination exists.
2. In Settings, enter stream details and choose quality, orientation, and the
   optional pause image.
   Choose stream quality and whether the app interface stays in portrait.
   The orientation lock affects the interface only, not camera-frame orientation.
3. Open Preview, choose **Screen** or **Camera**, select **Microphone** and/or
   **System Audio**, then tap **Go Live** and grant the permissions Android
   requests.
4. Optionally open **Settings → Scenes** to add scenes and give each one image
   or text layers from its **Layers** menu, then drag, resize, rotate, crop,
   or lock them on the layer editor's canvas. With more than one scene, Preview
   shows a row of scene chips for switching.
5. While live, use the scene chips, **Screen**, **Camera**/**Flip Camera**,
   **Hide Video**/**Show Video**, or **Stop**. Preview lists the enabled destinations above the stream
   controls, and **Stop** asks for confirmation before ending the broadcast.

The Settings hierarchy is hidden from preparation until the session stops.
Accounts, destinations, metadata, encoders, pre-live audio selections, and
pause-image settings, scenes, and layers do not change mid-session; only the
dedicated full-frame source controls and scene selection remain available.

When Screen is live, Preview shows the captured feed normally; selecting Ogh's
own window can therefore produce the familiar recursive screen-share view.

## Develop

Nix is the supported project environment. Use the repository's Nix flake for
all project commands. It supplies JDK 17, the Android SDK, FFmpeg, emulator
tooling, and Maestro. The Gradle wrapper remains the source of truth for Gradle
itself.

```bash
nix develop
./gradlew :shared:jvmTest :androidApp:testDebugUnitTest
./gradlew :androidApp:lintDebug :androidApp:assembleDebug
```

For the end-to-end suite, start an emulator or connect a device, install the
debug APK, and run:

```bash
maestro test .maestro
```

The suite exercises initial setup, Preview/Settings navigation, destination
CRUD, settings persistence, and provider authorization-page loading. It does
not grant account consent or start a public broadcast; those checks require
dedicated test accounts and an appropriately configured device.

### Before changing code

Read [AGENTS.md](AGENTS.md), [SPECIFICATION.md](SPECIFICATION.md), and the
relevant entries in [DECISIONS.md](DECISIONS.md). Preserve unrelated worktree
changes. Keep Android APIs in `androidApp/`; `shared/` must remain
platform-independent. Put reusable Compose screens, theme tokens, and in-app
icons in `shared/src/commonMain`; expose Android behavior through values and
callbacks supplied by the application entry point.

Do not add speculative abstractions or future-feature models. A new dependency
must solve a current requirement, be actively maintained, and be pinned to an
exact version compatible with the existing Android build toolchain.

### Validation

Run the full local checks:

```bash
nix develop --command bash -lc \
  './gradlew :shared:jvmTest :androidApp:testDebugUnitTest :androidApp:lintDebug :androidApp:assembleDebug'
```

For UI or permission-flow changes, also install the APK on an emulator/device
and run:

```bash
nix develop --command maestro test .maestro
```

A preview-only test is insufficient. Contributors must inspect the actual
encoded RTMP output for camera-orientation changes.

| Device position       | Encoded canvas | Expected camera output                            |
| --------------------- | -------------: | ------------------------------------------------- |
| Portrait 0°           |      landscape | upright, portrait content inside landscape canvas |
| Landscape 90°         |      landscape | upright and fills landscape width                 |
| Reverse portrait 180° |      landscape | upright                                           |
| Landscape 270°        |      landscape | upright and fills landscape width                 |

Tests that complete OAuth consent or publish media must use dedicated test
accounts and must never place credentials in source control.

### Review checklist

- The change has a focused purpose and handles failure paths.
- Tests cover new domain, persistence, parsing, or state behavior.
- Stream keys, authorization URLs, tokens, PKCE values, and personal data are
  absent from logs and fixtures.
- Runtime permissions and foreground-service types are no broader than the
  selected feature requires.
- Public behavior and architectural decisions are documented where applicable.
- Unit tests, lint, APK assembly, and relevant Maestro flows pass.

### Secrets

Public OAuth client IDs may be tracked. OAuth access/refresh tokens, stream
keys, client secrets, signing material, passwords, and private certificates may
not be committed.

### Tagged releases

GitHub releases are created only from semantic-version tags such as `v1.0.0`.
The workflow derives `versionName` from the tag and a monotonically increasing
`versionCode` from the workflow run number. It builds, verifies, and publishes
one signed APK plus its SHA-256 checksum; there is no debug-signed fallback.

After configuring the signing secrets below, a maintainer can release entirely
from the GitHub page: open **Actions**, select **Release**, choose **Run
workflow**, select the commit branch, enter a new tag such as `v1.0.0`, and run
it. The workflow creates the tag and GitHub Release only after all gates pass.
Pushing the same `vX.Y.Z` tag from Git remains supported and runs the identical
gate.

Create and securely back up one long-lived Android release keystore outside the
repository. Losing it prevents future APKs from updating existing installs.
Configure these GitHub Actions repository secrets:

- `ANDROID_RELEASE_KEYSTORE_BASE64`: base64-encoded keystore contents;
- `ANDROID_RELEASE_STORE_PASSWORD`: keystore password;
- `ANDROID_RELEASE_KEY_ALIAS`: signing-key alias; and
- `ANDROID_RELEASE_KEY_PASSWORD`: signing-key password.

For example, on Linux, encode the keystore without line wrapping:

```bash
base64 -w 0 /secure/path/ogh-release.jks
```

The workflow decodes it only into the runner's temporary directory and passes
signing values through environment variables. Never place the keystore or its
passwords in Gradle files, commits, workflow variables, artifacts, or logs.
Before tagging, make sure the same release certificate is registered for the
Google OAuth Android client and complete all manual device/provider checks in
the pull-request template.

## Architecture

Ogh has two Gradle modules:

- `shared/`: Compose Multiplatform screens, theme, navigation model, in-app
  brand mark, domain models, destination state, endpoint planning, and RTMP
  validation. Its common code imports no Android APIs and is compiled for both
  Android and JVM.
- `androidApp/`: the Android entry point and lifecycle-aware UI adapter, capture
  service, permissions, persistence, OAuth, provider clients, and launcher or
  notification resources.

The bound capture service uses one RootEncoder pipeline for camera preview and
live encoding; `MultiStream` publishes that one feed to each enabled
destination. Android DataStore persists non-secret settings.
Sensitive local records are encrypted with AES-256-GCM keys held by Android
Keystore.

The CI build creates the debug APK once; the emulator job downloads and tests
that exact artifact. Tag releases require repository signing secrets and fail
instead of publishing an unsigned or debug-signed fallback.

## Documentation

| Document | Purpose |
|---|---|
| [AGENTS.md](AGENTS.md) | Repository engineering and documentation rules |
| [SPECIFICATION.md](SPECIFICATION.md) | Current product and architecture contract |
| [DECISIONS.md](DECISIONS.md) | Significant technical decisions and tradeoffs |
| [OAUTH_SETUP.md](OAUTH_SETUP.md) | Maintainer registration for provider clients |
| [PRIVACY.md](PRIVACY.md) | User-facing data and retention policy |
| [CONTRIBUTING.md](CONTRIBUTING.md) | AOSSIE contribution guide |
| [CHANGELOG.md](CHANGELOG.md) | User-visible release changes |

## Frequently asked questions

### Are OAuth client IDs secrets?

No. Native/public client IDs identify Ogh and are recoverable from every APK.
Client secrets, user tokens, stream keys, and signing keys are secrets and must
not be tracked or embedded.

### Does Ogh need application-owned secrets?

It needs no confidential runtime/API credential in the APK. A capability that
requires one is outside the APK-only architecture. Maintainers do need a
private Android signing key to publish updateable APKs, but that build-time key
stays outside the repository and is not embedded in the installed application.

### Where does media go?

Directly from the Android device to the destinations the user enables. Ogh does
not run an intermediary server.

## Contributing

Working pull requests are preferred over feature-request-only issues. Keep a PR
focused, follow [CONTRIBUTING.md](CONTRIBUTING.md), and complete the repository's
full regression checklist, marking an item not applicable only with a reason.
Bug reports with reproducible steps remain welcome.

Discuss changes first only when they alter security/privacy, provider scopes,
the capture architecture, or a public compatibility contract. Use the
pull-request template and do not delete unperformed checks.

### Pull-request scope and independence

- Prefer one coherent, independently reviewable scope per pull request. A PR may be
  large when the work is genuinely related and the rationale, design, and
  validation justify keeping it together.
- Keep changes that are necessary parts of the same outcome in one PR (for
  example, an implementation and its directly related tests/documentation).
  Do not bundle unrelated features, refactors, visual redesigns, or cleanup just
  because they touch nearby files.
- Keep independent work in separate PRs. For example, a UI-only redesign should
  be submitted independently from a streaming lifecycle fix, even when both
  affect the same screen or feature area.
- Do not stack dependent PRs or submit a set of dependent PRs in parallel.
  Start independent PRs from the current target branch. If one change truly
  depends on another, wait for the prerequisite PR to be merged before opening
  the dependent PR, unless maintainers explicitly agree on another review plan.
- A PR should build and be reviewable on its own against its target branch; it
  should not require reviewers to mentally combine unmerged branches to
  understand or validate it.
- Describe the single intended outcome, explain why the scope belongs together,
  identify any user-visible or architectural impact, and list the tests and
  manual checks performed. For UI changes, include screenshots or a recording
  when they materially help reviewers assess the result.
- If review identifies unrelated work, split that work into a separate
  independent PR rather than expanding the current PR's scope.

## License

[Apache License 2.0](LICENSE.txt)
