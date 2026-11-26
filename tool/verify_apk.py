#!/usr/bin/env python3
"""Verify Reelbox's signed ARM64 release APK without reading signing secrets."""
import argparse
import hashlib
import json
import os
from pathlib import Path
import re
import subprocess
import zipfile


def digest(path):
    value = hashlib.sha256()
    with path.open('rb') as stream:
        for chunk in iter(lambda: stream.read(1024 * 1024), b''):
            value.update(chunk)
    return value.hexdigest()


def verified_signer(signature, expected_sha256=None):
    signer = re.search(r'Signer #1 certificate SHA-256 digest: ([0-9a-fA-F]{64})\b', signature)
    subject = re.search(r'^Signer #1 certificate DN: (.+)$', signature, re.M)
    assert signer and subject, 'No release certificate identity'
    assert 'Android Debug' not in subject.group(1), 'Debug certificate is not a release signer'
    fingerprint = signer.group(1).lower()
    if expected_sha256:
        assert fingerprint == expected_sha256.lower(), 'Wrong release certificate fingerprint'
    return fingerprint, subject.group(1)


def verify_native_plugin_registrant(apk, android_sdk, output_dir):
    """Check actual DEX definitions/registration, not class-name string presence.

    A transferred source tree omits ignored GeneratedPluginRegistrant.java.
    Building it with --no-pub can still succeed but omit native plugin startup.
    MediaKit then waits for the JavaVM pointer its native plugin should set.
    """
    candidates = list((android_sdk / 'cmdline-tools').glob('*/bin/apkanalyzer'))
    candidates.sort(key=lambda path: tuple(int(n) for n in re.findall(r'\d+', path.parent.parent.name)), reverse=True)
    latest = android_sdk / 'cmdline-tools/latest/bin/apkanalyzer'
    analyzer = latest if latest.is_file() else next((p for p in candidates if p.is_file()), None)
    if analyzer is None:
        raise RuntimeError('Android apkanalyzer required for native plugin registration gate')
    result = subprocess.run([
        str(analyzer), 'dex', 'code', '--class',
        'io.flutter.plugins.GeneratedPluginRegistrant', str(apk),
    ], capture_output=True, text=True, timeout=90, check=False)
    disassembly = result.stdout + result.stderr
    (output_dir / 'apk-native-plugin-registrant.log').write_text(disassembly)
    if result.returncode:
        if 'not found' in disassembly and 'GeneratedPluginRegistrant' in disassembly:
            raise RuntimeError('Missing native Flutter plugin registrant; reject APK before delivery')
        raise RuntimeError('Native plugin registrar analysis failed: ' + disassembly[-1500:])
    if not re.search(r'^\.class .*Lio/flutter/plugins/GeneratedPluginRegistrant;', disassembly, re.M):
        raise RuntimeError('Missing native Flutter plugin registrant class definition')
    methods = re.findall(
        r'^\.method public static registerWith\(Lio/flutter/embedding/engine/FlutterEngine;\)V[ \t]*\n'
        r'(.*?)^\.end method[ \t]*$', disassembly, re.M | re.S)
    if len(methods) != 1 or '.method ' in methods[0]:
        raise RuntimeError('Missing native Flutter plugin registerWith entry point')
    # Deliberately fail closed on anything except the R8-disabled Java pattern.
    # Keep instructions/labels intact: no wildcard may hide a register clobber,
    # branch, or unrelated allocation between getPlugins, construction and add.
    method = '\n'.join(line.strip() for line in methods[0].splitlines()
                       if line.strip() and not line.strip().startswith(('.line ', '#')))
    registry = r'Lio/flutter/embedding/engine/plugins/PluginRegistry;'
    required = [
        'com/alexmercerind/media_kit_libs_android_video/MediaKitLibsAndroidVideoPlugin',
        'com/alexmercerind/media_kit_video/MediaKitVideoPlugin',
        'com/github/dart_lang/jni/JniPlugin',
        'io/flutter/plugins/sharedpreferences/SharedPreferencesPlugin',
        'com/bbflight/background_downloader/BDPlugin',
    ]
    for plugin in required:
        plugin_type = re.escape('L' + plugin + ';')
        registration = re.search(
            r'^invoke-virtual \{p0\}, Lio/flutter/embedding/engine/FlutterEngine;->getPlugins\(\)' + registry + r'\n'
            r'move-result-object (?P<registry>v\d+)\n'
            r'new-instance (?P<instance>v\d+), ' + plugin_type + r'\n'
            r'invoke-direct \{(?P=instance)\}, ' + plugin_type + r'-><init>\(\)V\n'
            r'invoke-interface \{(?P=registry), (?P=instance)\}, ' + registry +
            r'->add\(Lio/flutter/embedding/engine/plugins/FlutterPlugin;\)V$', method, re.M)
        if not registration or registration['registry'] == registration['instance']:
            raise RuntimeError('Missing native Flutter plugin registration: ' + plugin)
    return hashlib.sha256(disassembly.encode()).hexdigest()


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('apk', type=Path)
    parser.add_argument('--android-sdk', type=Path, default=Path(os.environ.get('ANDROID_HOME', '/root/developer-tools/android')))
    parser.add_argument('--build-tools', default='36.0.0')
    parser.add_argument('--baseline-apk', type=Path)
    parser.add_argument('--expected-signer-sha256', help='Pin the authorized release certificate, including a replacement key')
    parser.add_argument('--output-dir', type=Path, required=True)
    args = parser.parse_args()
    source_version = re.search(r'^version:\s*([^+\s]+)\+(\d+)\s*$',
                               (Path(__file__).resolve().parents[1] / 'pubspec.yaml').read_text(), re.M)
    assert source_version, 'Source version must include an explicit release name and code'
    expected_name, expected_code = source_version.groups()
    args.output_dir.mkdir(parents=True, exist_ok=True)
    tools = args.android_sdk / 'build-tools' / args.build_tools

    def run(tool, *arguments):
        result = subprocess.run([str(tools / tool), *map(str, arguments)], capture_output=True, text=True, check=True)
        return result.stdout + result.stderr

    badging = run('aapt', 'dump', 'badging', args.apk)
    signature = run('apksigner', 'verify', '--verbose', '--print-certs', args.apk)
    (args.output_dir / 'apk-badging.log').write_text(badging)
    (args.output_dir / 'apk-signature.log').write_text(signature)
    package = re.search(r"package: name='([^']+)' versionCode='([^']+)' versionName='([^']+)'", badging)
    assert package and package.groups() == ('org.reelbox.app', expected_code, expected_name), 'Wrong package/version; never deliver a stale APK'
    assert 'application-debuggable' not in badging, 'Debuggable APK'
    minimum = re.search(r"^sdkVersion:'(\d+)'", badging, re.M)
    target = re.search(r"^targetSdkVersion:'(\d+)'", badging, re.M)
    assert minimum and minimum.group(1) == '24'
    assert target and target.group(1) == '36'
    signer_sha256, signer_subject = verified_signer(signature, args.expected_signer_sha256)
    with zipfile.ZipFile(args.apk) as archive:
        assert archive.testzip() is None, 'APK ZIP corruption'
        names = archive.namelist()
        abis = sorted({name.split('/')[1] for name in names if name.startswith('lib/') and name.endswith('.so')})
        assert abis == ['arm64-v8a'], 'Unsupported or dependency-only ABI advertised'
        for library in ['libapp.so', 'libflutter.so', 'libmpv.so']:
            assert 'lib/arm64-v8a/' + library in names, 'Missing ' + library
        assert 'assets/flutter_assets/kernel_blob.bin' not in names, 'Debug kernel found'
    registrar_sha256 = verify_native_plugin_registrant(args.apk, args.android_sdk, args.output_dir)
    baseline_matches = None
    if args.baseline_apk:
        baseline = run('apksigner', 'verify', '--print-certs', args.baseline_apk)
        old = re.search(r'Signer #1 certificate SHA-256 digest: ([0-9a-fA-F]+)', baseline)
        assert old and old.group(1).lower() == signer_sha256, 'Cannot upgrade the delivered beta: signer mismatch'
        baseline_matches = True
    report = {
        'passed': True, 'apk': str(args.apk.resolve()), 'bytes': args.apk.stat().st_size,
        'sha256': digest(args.apk), 'package': package.group(1), 'version_code': int(package.group(2)),
        'version_name': package.group(3), 'min_sdk': 24, 'target_sdk': 36, 'abis': abis,
        'release_signer': signer_subject, 'signer_sha256': signer_sha256,
        'same_signer_as_delivered_beta': baseline_matches, 'zip_integrity': True,
        'core_native_libraries_present': True, 'debuggable': False,
        'native_plugins_registered': True, 'native_plugin_registrant_disassembly_sha256': registrar_sha256,
        'android_hardware_verified': False,
    }
    (args.output_dir / 'apk-verification.json').write_text(json.dumps(report, indent=2) + '\n')
    print(json.dumps(report, indent=2))


if __name__ == '__main__':
    main()
