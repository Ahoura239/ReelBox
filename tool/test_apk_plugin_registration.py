#!/usr/bin/env python3
"""Real archived-APK regression: the release gate must reject missing plugins.

Requires the preserved incident APKs and Android command-line tools. This checks
packaging, not Android startup. Pure source/host tests cannot replace this gate.
"""
from pathlib import Path
import os
import subprocess
import tempfile
import unittest
from unittest import mock
import verify_apk

ROOT = Path(__file__).resolve().parents[1]
SDK = Path(os.environ.get('ANDROID_SDK_ROOT', '/root/Android/Sdk'))
ARTIFACTS = Path(os.environ.get('REELBOX_INCIDENT_APKS', '/root/reelbox-delivery'))
GOOD = ARTIFACTS / 'reelbox-0.4.6-build10-original-arm64.apk'
BAD = ARTIFACTS / 'reelbox-0.5.1-build13-arm64.apk'

PLUGINS = (
    'com/alexmercerind/media_kit_libs_android_video/MediaKitLibsAndroidVideoPlugin',
    'com/alexmercerind/media_kit_video/MediaKitVideoPlugin',
    'com/github/dart_lang/jni/JniPlugin',
    'io/flutter/plugins/sharedpreferences/SharedPreferencesPlugin',
    'com/bbflight/background_downloader/BDPlugin',
)
ENGINE = 'Lio/flutter/embedding/engine/FlutterEngine;'
REGISTRY = 'Lio/flutter/embedding/engine/plugins/PluginRegistry;'
ADD = REGISTRY + '->add(Lio/flutter/embedding/engine/plugins/FlutterPlugin;)V'


def registration_body():
    return '\n'.join(
        f'    invoke-virtual {{p0}}, {ENGINE}->getPlugins(){REGISTRY}\n'
        '    move-result-object v1\n'
        f'    new-instance v2, L{plugin};\n'
        f'    invoke-direct {{v2}}, L{plugin};-><init>()V\n'
        f'    invoke-interface {{v1, v2}}, {ADD}' for plugin in PLUGINS)


def registrant(body, extra=''):
    return ('.class public final Lio/flutter/plugins/GeneratedPluginRegistrant;\n'
            f'.method public static registerWith({ENGINE})V\n'
            '    .registers 4\n' + body + '\n    return-void\n.end method\n' + extra)


class RegistrantMethodInspectionTest(unittest.TestCase):
    def verify(self, code):
        scratch = Path(os.environ.get('TMPDIR', '/root/.hermes/cache/scratch'))
        with tempfile.TemporaryDirectory(prefix='reelbox-method-gate-', dir=scratch) as folder:
            root = Path(folder)
            analyzer = root / 'cmdline-tools/latest/bin/apkanalyzer'
            analyzer.parent.mkdir(parents=True)
            analyzer.touch()
            result = subprocess.CompletedProcess([], 0, code, '')
            with mock.patch.object(verify_apk.subprocess, 'run', return_value=result):
                return verify_apk.verify_native_plugin_registrant(root / 'fixture.apk', root, root)

    def test_empty_register_with_cannot_borrow_allocations_from_unused_method(self):
        unused = '.method private static unused()V\n' + registration_body() + '\n.end method\n'
        with self.assertRaisesRegex(RuntimeError, 'Missing native Flutter plugin registration'):
            self.verify(registrant('', unused))

    def test_genuine_style_registration_dispatches_constructed_instances(self):
        self.assertEqual(len(self.verify(registrant(registration_body()))), 64)

    def test_allocations_without_add_dispatch_are_rejected(self):
        body = registration_body().replace(f'    invoke-interface {{v1, v2}}, {ADD}', '')
        with self.assertRaisesRegex(RuntimeError, 'Missing native Flutter plugin registration'):
            self.verify(registrant(body))

    def test_add_must_receive_the_constructed_instance_and_engine_registry(self):
        for changed in ('{v1, v3}', '{v3, v2}'):
            with self.subTest(changed=changed):
                with self.assertRaisesRegex(RuntimeError, 'Missing native Flutter plugin registration'):
                    self.verify(registrant(registration_body().replace('{v1, v2}', changed)))

    def test_clobber_between_construction_and_dispatch_is_rejected(self):
        body = registration_body().replace('    invoke-interface', '    const/4 v2, 0x0\n    invoke-interface')
        with self.assertRaisesRegex(RuntimeError, 'Missing native Flutter plugin registration'):
            self.verify(registrant(body))


@unittest.skipUnless(GOOD.is_file() and BAD.is_file() and (SDK / 'build-tools/36.0.0/aapt').is_file(),
                     'Archived incident APKs and Android build tools required')
class PackagedPluginRegistrationTest(unittest.TestCase):
    def verify(self, apk, version):
        scratch = Path(os.environ.get('TMPDIR', '/root/.hermes/cache/scratch'))
        with tempfile.TemporaryDirectory(prefix='reelbox-plugin-gate-', dir=scratch) as folder:
            root = Path(folder)
            (root / 'tool').mkdir()
            (root / 'tool/verify_apk.py').write_bytes((ROOT / 'tool/verify_apk.py').read_bytes())
            (root / 'pubspec.yaml').write_text('version: ' + version + '\n')
            return subprocess.run([
                'python3', str(root / 'tool/verify_apk.py'), str(apk),
                '--android-sdk', str(SDK), '--baseline-apk', str(GOOD),
                '--output-dir', str(root / 'evidence'),
            ], text=True, stdout=subprocess.PIPE, stderr=subprocess.STDOUT, timeout=120)

    def test_missing_native_registrant_rejects_formerly_accepted_release(self):
        result = self.verify(BAD, '0.5.1+13')
        self.assertNotEqual(result.returncode, 0, result.stdout)
        self.assertIn('Missing native Flutter plugin registrant', result.stdout)

    def test_original_working_apk_passes_packaged_plugin_gate(self):
        result = self.verify(GOOD, '0.4.6+10')
        self.assertEqual(result.returncode, 0, result.stdout)
        self.assertIn('"native_plugins_registered": true', result.stdout)


if __name__ == '__main__':
    unittest.main()
