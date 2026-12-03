#!/usr/bin/env python3
"""CI configuration, security hygiene, and centralization checks for Ogh."""

from __future__ import annotations

import re
import sys
import xml.etree.ElementTree as ET
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
ANDROID_NS = "{http://schemas.android.com/apk/res/android}"

PRODUCTION_SOURCE_ROOTS = (
    ROOT / "shared" / "src" / "commonMain",
    ROOT / "shared" / "src" / "androidMain",
    ROOT / "androidApp" / "src" / "main",
)

GRADLE_BUILD_FILES = (
    ROOT / "shared" / "build.gradle.kts",
    ROOT / "androidApp" / "build.gradle.kts",
)

RUNTIME_CONFIG_PATH = (
    ROOT
    / "shared"
    / "src"
    / "commonMain"
    / "kotlin"
    / "com"
    / "ogh"
    / "shared"
    / "domain"
    / "RuntimeConfig.kt"
)

FORBIDDEN_PROD_PATTERNS = (
    (
        re.compile(
            r"\bmockwebserver\b|\bMockWebServer\b|\bMockResponse\b"
            r"|\borg\.mockito\b|\bio\.mockk\b"
        ),
        "test-only mock library leaked into production sources",
    ),
    (
        re.compile(r"\bclient_secret\b", re.IGNORECASE),
        "client_secret reference found in production sources",
    ),
    (
        re.compile(r"-----BEGIN [A-Z ]*PRIVATE KEY-----"),
        "private key material found in production sources",
    ),
    (
        re.compile(
            r"\bya29\.[0-9A-Za-z_-]{10,}|\bAIza[0-9A-Za-z_-]{35}|\bghp_[0-9A-Za-z]{20,}"
        ),
        "hardcoded secret or access token found",
    ),
    (
        re.compile(r"http://(?!schemas\.android\.com/|www\.w3\.org/)"),
        "insecure http:// endpoint found in production sources",
    ),
)

PLACEHOLDER_PATTERNS = re.compile(
    r"^(?:YOUR_|TODO|CHANGEME|REPLACE_ME|example)", re.IGNORECASE
)

PROVIDER_FILES = (
    ROOT
    / "androidApp"
    / "src"
    / "main"
    / "kotlin"
    / "com"
    / "ogh"
    / "app"
    / "oauth"
    / "OAuthConfig.kt",
    ROOT
    / "androidApp"
    / "src"
    / "main"
    / "kotlin"
    / "com"
    / "ogh"
    / "app"
    / "oauth"
    / "GoogleTokenRevoker.kt",
    ROOT
    / "androidApp"
    / "src"
    / "main"
    / "kotlin"
    / "com"
    / "ogh"
    / "app"
    / "oauth"
    / "TwitchDeviceAuthClient.kt",
    ROOT
    / "androidApp"
    / "src"
    / "main"
    / "kotlin"
    / "com"
    / "ogh"
    / "app"
    / "oauth"
    / "YouTubeApiClient.kt",
)

HARDCODED_PROVIDER_DOMAINS = (
    "accounts.google.com",
    "oauth2.googleapis.com",
    "www.googleapis.com/youtube",
    "id.twitch.tv",
    "api.twitch.tv",
    "live.twitch.tv",
    "oauth2callback",
)

TEST_DEP_PATTERN = re.compile(
    r"\b(mockwebserver|mockito|mockk|junit|kotlin-test|kotlinx-coroutines-test)\b"
    r'|kotlin\(\s*"test"\s*\)',
    re.IGNORECASE,
)

TEST_ONLY_CONFIG_NAMES = (
    "testImplementation",
    "testApi",
    "testCompileOnly",
    "testRuntimeOnly",
    "androidTestImplementation",
    "androidTestApi",
    "androidTestCompileOnly",
    "androidTestRuntimeOnly",
)

TEST_SOURCE_SET_NAMES = (
    "commonTest",
    "jvmTest",
    "androidUnitTest",
    "androidInstrumentedTest",
)


def _strip_kotlin_comments(text: str) -> str:
    """Strip Kotlin // and /* */ comments while preserving string/char literals and newlines."""
    out: list[str] = []
    i = 0
    n = len(text)
    while i < n:
        ch = text[i]
        # Raw triple-quoted string literal: preserve verbatim
        if text.startswith('"""', i):
            end = text.find('"""', i + 3)
            if end == -1:
                out.append(text[i:])
                break
            # Consume trailing extra quotes in e.g. """foo""""
            end += 3
            while end < n and text[end] == '"':
                end += 1
            out.append(text[i:end])
            i = end
        # Standard string literal: preserve verbatim
        elif ch == '"':
            j = i + 1
            while j < n:
                if text[j] == "\\":
                    j += 2
                    continue
                if text[j] == '"':
                    j += 1
                    break
                j += 1
            out.append(text[i:j])
            i = j
        # Char literal: preserve verbatim
        elif ch == "'":
            j = i + 1
            while j < n:
                if text[j] == "\\":
                    j += 2
                    continue
                if text[j] == "'":
                    j += 1
                    break
                j += 1
            out.append(text[i:j])
            i = j
        # Line comment: strip up to newline (keep newline so line numbers stay accurate)
        elif text.startswith("//", i):
            nl = text.find("\n", i + 2)
            if nl == -1:
                break
            out.append("\n")
            i = nl + 1
        # Block comment (supports Kotlin nested /* /* */ */): replace non-newlines with spaces
        elif text.startswith("/*", i):
            depth = 1
            j = i + 2
            while j < n and depth > 0:
                if text.startswith("/*", j):
                    depth += 1
                    j += 2
                elif text.startswith("*/", j):
                    depth -= 1
                    j += 2
                else:
                    if text[j] == "\n":
                        out.append("\n")
                    j += 1
            i = j
        else:
            out.append(ch)
            i += 1
    return "".join(out)


def strip_comments(text: str, suffix: str) -> str:
    """Remove comments before scanning so documentation warnings do not false-positive."""
    if suffix == ".xml":
        return re.sub(r"<!--.*?-->", "", text, flags=re.DOTALL)
    return _strip_kotlin_comments(text)


def read_oauth_redirect_scheme(errors: list[str], root: Path = ROOT) -> str | None:
    """Extract the configured OAuth redirect scheme from RuntimeConfig.kt."""
    runtime_config = root / RUNTIME_CONFIG_PATH.relative_to(ROOT)
    if not runtime_config.exists():
        errors.append("Missing RuntimeConfig.kt")
        return None
    text = strip_comments(runtime_config.read_text(encoding="utf-8"), ".kt")
    match = re.search(r'oauthRedirectUri\s*:\s*String\s*=\s*"([^"]+)"', text)
    if not match:
        errors.append("RuntimeConfig.kt is missing oauthRedirectUri default")
        return None
    uri = match.group(1)
    if ":/" not in uri:
        errors.append(f"Invalid oauthRedirectUri in RuntimeConfig.kt: {uri}")
        return None
    return uri.split(":/", 1)[0]


def check_strings_xml(errors: list[str], root: Path = ROOT) -> None:
    """Verify required app and OAuth public client identifiers are present and non-placeholder."""
    strings_path = (
        root / "androidApp" / "src" / "main" / "res" / "values" / "strings.xml"
    )
    if not strings_path.exists():
        errors.append(f"Missing required config file: {strings_path.relative_to(root)}")
        return

    tree = ET.parse(strings_path)
    values = {
        elem.attrib.get("name", ""): (elem.text or "").strip()
        for elem in tree.getroot().findall("string")
    }
    for key in ("app_name", "youtube_client_id", "twitch_client_id"):
        value = values.get(key, "")
        if not value:
            errors.append(
                f'Missing or blank required <string name="{key}"> in strings.xml'
            )
        elif PLACEHOLDER_PATTERNS.search(value):
            errors.append(
                f'Placeholder value found for <string name="{key}"> in strings.xml'
            )


def check_manifest(errors: list[str], root: Path = ROOT) -> None:
    """Validate backup, cleartext, service export/types, and OAuth redirect scheme consistency."""
    manifest_path = root / "androidApp" / "src" / "main" / "AndroidManifest.xml"
    if not manifest_path.exists():
        errors.append("Missing AndroidManifest.xml")
        return

    root_elem = ET.parse(manifest_path).getroot()
    app = root_elem.find("application")
    if app is None:
        errors.append("Missing <application> in AndroidManifest.xml")
        return

    if app.attrib.get(f"{ANDROID_NS}allowBackup") != "false":
        errors.append('AndroidManifest.xml must set android:allowBackup="false"')
    if app.attrib.get(f"{ANDROID_NS}usesCleartextTraffic") == "true":
        errors.append(
            "AndroidManifest.xml must not enable android:usesCleartextTraffic"
        )

    found_service = False
    for service in app.findall("service"):
        if service.attrib.get(f"{ANDROID_NS}name") == ".ScreenCaptureService":
            found_service = True
            if service.attrib.get(f"{ANDROID_NS}exported") != "false":
                errors.append('ScreenCaptureService must set android:exported="false"')
            fgs_types = set(
                (service.attrib.get(f"{ANDROID_NS}foregroundServiceType") or "").split(
                    "|"
                )
            )
            for required_type in ("mediaProjection", "microphone", "camera"):
                if required_type not in fgs_types:
                    errors.append(
                        f"ScreenCaptureService foregroundServiceType is missing {required_type}"
                    )
    if not found_service:
        errors.append("AndroidManifest.xml must declare .ScreenCaptureService")

    expected_scheme = read_oauth_redirect_scheme(errors, root=root)
    if expected_scheme:
        redirect_schemes = {
            data.attrib.get(f"{ANDROID_NS}scheme")
            for activity in app.findall("activity")
            if activity.attrib.get(f"{ANDROID_NS}name")
            == "net.openid.appauth.RedirectUriReceiverActivity"
            for intent_filter in activity.findall("intent-filter")
            for data in intent_filter.findall("data")
        }
        if expected_scheme not in redirect_schemes:
            errors.append(
                f"RedirectUriReceiverActivity scheme {sorted(redirect_schemes)} does not match "
                f'RuntimeConfig oauthRedirectUri scheme "{expected_scheme}"'
            )


def _check_gradle_build_file(
    gradle_file: Path, errors: list[str], root: Path = ROOT
) -> None:
    """Scan a Gradle Kotlin script for test-only dependencies in non-test scopes."""
    cleaned = strip_comments(gradle_file.read_text(encoding="utf-8"), ".kts")
    rel = gradle_file.relative_to(root)

    # Track brace-scoped test blocks (commonTest/jvmTest/etc.) and multi-line test* calls.
    brace_depth = 0
    test_block_depths: list[int] = []
    pending_test_source_set = False
    paren_depth = 0
    in_test_dep_call = False
    test_dep_call_paren_depth = 0

    test_block_re = re.compile(r"\b(?:" + "|".join(TEST_SOURCE_SET_NAMES) + r")\b")
    test_config_re = re.compile(r"\b(?:" + "|".join(TEST_ONLY_CONFIG_NAMES) + r")\s*\(")

    for lineno, line in enumerate(cleaned.splitlines(), start=1):
        if test_block_re.search(line):
            pending_test_source_set = True

        line_is_test_call = bool(test_config_re.search(line))
        in_test_scope = bool(test_block_depths) or in_test_dep_call or line_is_test_call

        if not in_test_scope and TEST_DEP_PATTERN.search(line):
            errors.append(
                f"{rel}:{lineno}: test-only dependency used outside test scope"
            )

        # Update brace and paren tracking character-by-character outside comments.
        for ch in line:
            if ch == "{":
                brace_depth += 1
                if pending_test_source_set:
                    test_block_depths.append(brace_depth)
                    pending_test_source_set = False
            elif ch == "}":
                if test_block_depths and brace_depth == test_block_depths[-1]:
                    test_block_depths.pop()
                brace_depth = max(0, brace_depth - 1)
                pending_test_source_set = False
            elif ch == "(":
                if line_is_test_call and not in_test_dep_call:
                    in_test_dep_call = True
                    test_dep_call_paren_depth = paren_depth + 1
                paren_depth += 1
            elif ch == ")":
                paren_depth = max(0, paren_depth - 1)
                if in_test_dep_call and paren_depth < test_dep_call_paren_depth:
                    in_test_dep_call = False
                    test_dep_call_paren_depth = 0

        if not line.strip():
            continue


def check_production_sources(errors: list[str], root: Path = ROOT) -> None:
    """Scan production sources and non-test Gradle dependencies for leaked mocks/secrets."""
    for rel_root in PRODUCTION_SOURCE_ROOTS:
        src_root = root / rel_root.relative_to(ROOT)
        if not src_root.exists():
            continue
        for file_path in sorted(src_root.rglob("*")):
            if not file_path.is_file() or file_path.suffix not in {
                ".kt",
                ".kts",
                ".xml",
            }:
                continue
            raw_text = file_path.read_text(encoding="utf-8")
            text = strip_comments(raw_text, file_path.suffix)
            rel = file_path.relative_to(root)
            for pattern, message in FORBIDDEN_PROD_PATTERNS:
                if pattern.search(text):
                    errors.append(f"{rel}: {message}")

    for rel_gradle in GRADLE_BUILD_FILES:
        gradle_file = root / rel_gradle.relative_to(ROOT)
        if gradle_file.exists():
            _check_gradle_build_file(gradle_file, errors, root=root)


def _extract_braced_function_body(text: str, func_name: str) -> str | None:
    """Extract a Kotlin function definition by brace balancing after `fun <func_name>`."""
    match = re.search(rf"\bfun\s+{re.escape(func_name)}\b", text)
    if not match:
        return None
    brace_start = text.find("{", match.end())
    if brace_start == -1:
        return None
    depth = 0
    for idx in range(brace_start, len(text)):
        ch = text[idx]
        if ch == "{":
            depth += 1
        elif ch == "}":
            depth -= 1
            if depth == 0:
                return text[match.start() : idx + 1]
    return None


def _extract_data_class_properties(text: str, class_name: str) -> list[str]:
    """Extract primary constructor property names from a Kotlin `data class`."""
    match = re.search(rf"\bdata\s+class\s+{re.escape(class_name)}\s*\(", text)
    if not match:
        return []
    start = match.end()
    depth = 1
    end = start
    while end < len(text) and depth > 0:
        if text[end] == "(":
            depth += 1
        elif text[end] == ")":
            depth -= 1
        end += 1
    params = text[start : max(start, end - 1)]
    return re.findall(r"\bval\s+([A-Za-z_][A-Za-z0-9_]*)\s*:", params)


def check_settings_persistence(errors: list[str], root: Path = ROOT) -> None:
    """Verify every AppSettings field key is handled in both encode and decode."""
    repo_path = (
        root
        / "androidApp"
        / "src"
        / "main"
        / "kotlin"
        / "com"
        / "ogh"
        / "app"
        / "data"
        / "SettingsRepository.kt"
    )
    if not repo_path.exists():
        errors.append("Missing SettingsRepository.kt")
        return

    text = strip_comments(repo_path.read_text(encoding="utf-8"), ".kt")
    encode_body = _extract_braced_function_body(text, "encode")
    decode_body = _extract_braced_function_body(text, "decode")
    if not encode_body or not decode_body:
        errors.append("SettingsRepository.kt must define both encode() and decode()")
        return

    app_settings_path = (
        root
        / "shared"
        / "src"
        / "commonMain"
        / "kotlin"
        / "com"
        / "ogh"
        / "shared"
        / "domain"
        / "AppSettings.kt"
    )
    provider_path = (
        root
        / "shared"
        / "src"
        / "commonMain"
        / "kotlin"
        / "com"
        / "ogh"
        / "shared"
        / "domain"
        / "StreamingProvider.kt"
    )

    required_keys: list[str] = ["schemaVersion"]
    if app_settings_path.exists() and provider_path.exists():
        app_text = strip_comments(app_settings_path.read_text(encoding="utf-8"), ".kt")
        provider_text = strip_comments(provider_path.read_text(encoding="utf-8"), ".kt")
        required_keys.extend(_extract_data_class_properties(app_text, "VideoSettings"))
        required_keys.extend(_extract_data_class_properties(app_text, "AudioSettings"))
        required_keys.extend(
            _extract_data_class_properties(provider_text, "StreamMetadata")
        )
    else:
        required_keys.extend(
            (
                "source",
                "resolution",
                "fps",
                "bitrate",
                "lockOrientation",
                "keepScreenAwake",
                "pauseImageUri",
                "enableMicrophone",
                "enableSystemAudio",
                "sampleRate",
                "stereo",
                "title",
                "description",
                "privacyStatus",
                "latencyMode",
            )
        )

    for key in dict.fromkeys(required_keys):
        if f'"{key}"' not in encode_body:
            errors.append(f'SettingsRepository.kt encode() is missing key "{key}"')
        if f'"{key}"' not in decode_body:
            errors.append(f'SettingsRepository.kt decode() is missing key "{key}"')


def check_runtime_config_centralization(errors: list[str], root: Path = ROOT) -> None:
    """Ensure provider endpoints are centralized in RuntimeConfig across production sources."""
    for rel_provider in PROVIDER_FILES:
        provider_file = root / rel_provider.relative_to(ROOT)
        if not provider_file.exists():
            continue
        text = strip_comments(provider_file.read_text(encoding="utf-8"), ".kt")
        rel = provider_file.relative_to(root)
        if "RuntimeConfig" not in text:
            errors.append(f"{rel}: must reference RuntimeConfig for provider settings")

    runtime_config_rel = RUNTIME_CONFIG_PATH.relative_to(ROOT)
    for rel_root in PRODUCTION_SOURCE_ROOTS:
        src_root = root / rel_root.relative_to(ROOT)
        if not src_root.exists():
            continue
        for file_path in sorted(src_root.rglob("*.kt")):
            rel = file_path.relative_to(root)
            if rel == runtime_config_rel:
                continue
            text = strip_comments(file_path.read_text(encoding="utf-8"), ".kt")
            for domain in HARDCODED_PROVIDER_DOMAINS:
                if domain in text:
                    errors.append(
                        f"{rel}: hardcoded provider literal '{domain}' must live in RuntimeConfig"
                    )


def run_all_checks(root: Path = ROOT) -> list[str]:
    """Execute all configuration and security hygiene checks against `root`."""
    errors: list[str] = []
    check_strings_xml(errors, root=root)
    check_manifest(errors, root=root)
    check_production_sources(errors, root=root)
    check_settings_persistence(errors, root=root)
    check_runtime_config_centralization(errors, root=root)
    return errors


def main() -> int:
    """Run all configuration and security hygiene checks."""
    errors = run_all_checks()

    if errors:
        for err in errors:
            print(f"ERROR: {err}", file=sys.stderr)
        return 1

    print("Ogh configuration and security hygiene checks passed.")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
