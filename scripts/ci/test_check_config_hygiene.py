"""Regression tests for scripts/ci/check_config_hygiene.py."""

from __future__ import annotations

import shutil
import tempfile
import unittest
from pathlib import Path

import check_config_hygiene as hygiene


class CheckConfigHygieneTest(unittest.TestCase):
    """Verify positive and negative behavior of the CI hygiene checks."""

    def _copy_minimal_repo(self, dest: Path) -> None:
        """Create an isolated copy of the checked files under `dest`."""
        rel_files = [
            "androidApp/build.gradle.kts",
            "shared/build.gradle.kts",
            "androidApp/src/main/AndroidManifest.xml",
            "androidApp/src/main/res/values/strings.xml",
            "androidApp/src/main/kotlin/com/ogh/app/data/SettingsRepository.kt",
            "androidApp/src/main/kotlin/com/ogh/app/oauth/OAuthConfig.kt",
            "androidApp/src/main/kotlin/com/ogh/app/oauth/GoogleTokenRevoker.kt",
            "androidApp/src/main/kotlin/com/ogh/app/oauth/TwitchDeviceAuthClient.kt",
            "androidApp/src/main/kotlin/com/ogh/app/oauth/YouTubeApiClient.kt",
            "shared/src/commonMain/kotlin/com/ogh/shared/domain/AppSettings.kt",
            "shared/src/commonMain/kotlin/com/ogh/shared/domain/StreamingProvider.kt",
            "shared/src/commonMain/kotlin/com/ogh/shared/domain/RuntimeConfig.kt",
        ]
        for rel in rel_files:
            src = hygiene.ROOT / rel
            target = dest / rel
            target.parent.mkdir(parents=True, exist_ok=True)
            shutil.copy2(src, target)

    def test_repository_passes_all_checks(self) -> None:
        self.assertEqual([], hygiene.run_all_checks(hygiene.ROOT))

    def test_strip_comments_preserves_urls_inside_string_literals(self) -> None:
        src = (
            "// comment http://ignored.example\n"
            'val a = "http://accounts.google.com/o/oauth2/v2/auth"\n'
            'val b = """rtmp://live.twitch.tv/app"""\n'
            'val c = "escaped \\" // still in string"\n'
            "/* outer /* nested */ comment */\n"
            "val ok = 1\n"
        )
        stripped = hygiene.strip_comments(src, ".kt")
        self.assertNotIn("ignored.example", stripped)
        self.assertNotIn("nested", stripped)
        self.assertIn("http://accounts.google.com/o/oauth2/v2/auth", stripped)
        self.assertIn("rtmp://live.twitch.tv/app", stripped)
        self.assertIn("still in string", stripped)
        self.assertIn("val ok = 1", stripped)

    def test_fails_on_insecure_http_url_in_kotlin_string_literal(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            self._copy_minimal_repo(root)
            target = (
                root / "shared/src/commonMain/kotlin/com/ogh/shared/domain/Leaked.kt"
            )
            target.write_text(
                'package com.ogh.shared.domain\nval bad = "http://evil.example/api"\n',
                encoding="utf-8",
            )
            errors = hygiene.run_all_checks(root)
            self.assertTrue(any("insecure http:// endpoint" in e for e in errors))

    def test_fails_on_hardcoded_provider_url_in_any_production_kt_file(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            self._copy_minimal_repo(root)
            oauth_file = (
                root / "androidApp/src/main/kotlin/com/ogh/app/oauth/OAuthConfig.kt"
            )
            oauth_file.write_text(
                oauth_file.read_text(encoding="utf-8")
                + '\nprivate const val LEAK = "https://accounts.google.com/o/oauth2/v2/auth"\n',
                encoding="utf-8",
            )
            other_file = root / "androidApp/src/main/kotlin/com/ogh/app/OtherLeak.kt"
            other_file.write_text(
                'package org.aossie.ogh\nconst val TW = "rtmp://live.twitch.tv/app"\n',
                encoding="utf-8",
            )
            errors = hygiene.run_all_checks(root)
            self.assertTrue(any("accounts.google.com" in e for e in errors))
            self.assertTrue(any("live.twitch.tv" in e for e in errors))

    def test_gradle_allows_android_test_implementation_and_rejects_prod_test_dep(
        self,
    ) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            self._copy_minimal_repo(root)
            gradle = root / "androidApp/build.gradle.kts"
            text = gradle.read_text(encoding="utf-8")
            gradle.write_text(
                text
                + '\ndependencies {\n    androidTestImplementation("junit:junit:4.13.2")\n}\n',
                encoding="utf-8",
            )
            self.assertEqual([], hygiene.run_all_checks(root))

            gradle.write_text(
                text
                + '\ndependencies {\n    implementation(\n        "com.squareup.okhttp3:mockwebserver:5.4.0"\n    )\n}\n',
                encoding="utf-8",
            )
            errors = hygiene.run_all_checks(root)
            self.assertTrue(
                any("test-only dependency used outside test scope" in e for e in errors)
            )

    def test_fails_on_placeholder_client_id_and_insecure_manifest(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            self._copy_minimal_repo(root)
            strings = root / "androidApp/src/main/res/values/strings.xml"
            strings.write_text(
                strings.read_text(encoding="utf-8").replace(
                    "0ierwbtq6sams93ds7kpsrr5mkd6vv", "YOUR_TWITCH_ID"
                ),
                encoding="utf-8",
            )
            manifest = root / "androidApp/src/main/AndroidManifest.xml"
            manifest.write_text(
                manifest.read_text(encoding="utf-8").replace(
                    'android:allowBackup="false"', 'android:allowBackup="true"'
                ),
                encoding="utf-8",
            )
            errors = hygiene.run_all_checks(root)
            self.assertTrue(any("Placeholder value found" in e for e in errors))
            self.assertTrue(any("allowBackup" in e for e in errors))

    def test_fails_when_settings_persistence_misses_field(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            self._copy_minimal_repo(root)
            repo = (
                root
                / "androidApp/src/main/kotlin/com/ogh/app/data/SettingsRepository.kt"
            )
            repo.write_text(
                repo.read_text(encoding="utf-8").replace(
                    'put("stereo", settings.audioSettings.stereo)', ""
                ),
                encoding="utf-8",
            )
            errors = hygiene.run_all_checks(root)
            self.assertTrue(any('missing key "stereo"' in e for e in errors))


if __name__ == "__main__":
    unittest.main()
