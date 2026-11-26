#!/usr/bin/env python3
"""Regression tests for native harness SDK discovery (no JVM needed)."""
import os
from pathlib import Path
import tempfile
import unittest
from unittest.mock import patch

import player_overlay_android_test as harness


class AndroidSdkDiscoveryTest(unittest.TestCase):
    def test_local_properties_resolves_compile_jar_without_environment(self):
        with tempfile.TemporaryDirectory(dir='/root/.hermes/cache/scratch') as d:
            root = Path(d)
            sdk = root / 'sdk'
            jar = sdk / 'platforms/android-36/android.jar'
            jar.parent.mkdir(parents=True)
            jar.touch()
            (root / 'android').mkdir()
            (root / 'android/local.properties').write_text(f'sdk.dir={sdk}\n')
            with patch.dict(os.environ, {}, clear=True):
                self.assertEqual(jar, harness.android_compile_jar(root))

    def test_explicit_environment_and_jar_override_have_precedence(self):
        with patch.dict(os.environ, {'ANDROID_HOME': '/chosen/home', 'ANDROID_SDK_ROOT': '/chosen/root'}, clear=True):
            self.assertEqual(Path('/chosen/home/platforms/android-36/android.jar'), harness.android_compile_jar())
        with patch.dict(os.environ, {'OVERLAY_TEST_ANDROID_JAR': '/exact/compile.jar', 'ANDROID_HOME': '/chosen/home'}, clear=True):
            self.assertEqual(Path('/exact/compile.jar'), harness.android_compile_jar())


if __name__ == '__main__':
    unittest.main()
