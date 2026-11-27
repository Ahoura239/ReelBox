#!/usr/bin/env python3
"""Verify a ReelBox F-Droid candidate APK, before signing."""
import argparse
import re
import subprocess
import zipfile

p = argparse.ArgumentParser(description=__doc__)
p.add_argument('edition', choices=['phone', 'tv'])
p.add_argument('apk')
p.add_argument('--aapt', default='aapt')
p.add_argument('--apksigner', default='apksigner')
a = p.parse_args()
app_id, version, code, abi, bits, machine = {
    'phone': ('org.reelbox.app', '0.5.5', 21, 'arm64-v8a', 2, 183),
    'tv': ('org.reelbox.tv', '0.5.1', 14, 'armeabi-v7a', 1, 40),
}[a.edition]

def require(condition, message):
    if not condition:
        raise SystemExit(message)

badging = subprocess.check_output([a.aapt, 'dump', 'badging', a.apk], text=True)
require(f"package: name='{app_id}' versionCode='{code}' versionName='{version}'" in badging,
        'Wrong application ID or version')
require("sdkVersion:'24'" in badging, 'Wrong minimum SDK')
require(f"native-code: '{abi}'" in badging, 'Wrong APK ABI')
manifest = subprocess.check_output([a.aapt, 'dump', 'xmltree', a.apk, 'AndroidManifest.xml'], text=True)
require(('android.intent.category.LEANBACK_LAUNCHER' in manifest) == (a.edition == 'tv'),
        'Wrong Android TV launcher configuration')
require(('android.permission.REQUEST_INSTALL_PACKAGES' in manifest) == (a.edition == 'phone'),
        'Wrong updater permission for this edition')
for value in ['android.permission.INSTALL_PACKAGES', 'android.permission.UPDATE_PACKAGES_WITHOUT_USER_ACTION',
              'com.google.android.gms.cast', 'CastPickerActivity']:
    require(value not in manifest, f'Unexpected manifest entry: {value}')

with zipfile.ZipFile(a.apk) as z:
    require(z.testzip() is None, 'APK failed ZIP integrity check')
    native = [name for name in z.namelist() if name.startswith('lib/') and name.endswith('.so')]
    require({name.split('/')[1] for name in native} == {abi}, 'Mixed or missing native ABIs')
    for lib in ['libapp.so', 'libflutter.so', 'libvlc.so', 'libvlcjni.so']:
        require(f'lib/{abi}/{lib}' in native, f'Missing {lib}')
    for name in native:
        with z.open(name) as f:
            head = f.read(20)
        require(head[:4] == b'\x7fELF' and head[4] == bits and head[5] == 1
                and int.from_bytes(head[18:20], 'little') == machine, f'Wrong ELF format: {name}')
        require(not any(value in name for value in ['libmpv', 'MediaKitAndroidHelper']),
                f'Unexpected bundled Android player library: {name}')
    dex = b'\x00'.join(z.read(n) for n in z.namelist() if re.fullmatch(r'classes\d*\.dex', n))
    require(b'Lorg/reelbox/reelbox/VlcPlayerActivity;' in dex, 'Native VLC activity not compiled')
    require((b'/AppUpdateInstaller;' in dex) == (a.edition == 'phone'),
            'Wrong updater implementation for this edition')
    for value in [b'Lcom/google/android/gms/', b'/AndroidUsage;',
                  b'Lcom/google/android/play/core/', b'/FlutterPlayStoreSplitApplication;',
                  b'/PlayStoreDeferredComponentManager;', b'/UsageReporter;',
                  b'/MediaKitLibsAndroidVideoPlugin;']:
        require(value not in dex, f'Unexpected DEX identifier: {value.decode()}')
    with z.open(f'lib/{abi}/libapp.so') as f:
        aot = f.read()
    for value in [b'installUpdate', b'canUseWebsiteUpdates', b'openFDroid']:
        require((value in aot) == (a.edition == 'phone'), f'Wrong updater wiring: {value.decode()}')
    for value in [b'Cast to device', b'Advertisement']:
        require(value not in aot, f'Unexpected app code string: {value.decode()}')

sign = subprocess.run([a.apksigner, 'verify', a.apk], capture_output=True, text=True)
require(sign.returncode != 0 and any(message in sign.stderr for message in
        ('No META-INF/MANIFEST.MF', 'Missing META-INF/MANIFEST.MF')),
        'APK is not confirmed unsigned')
print(f'{app_id} {version} ({code}) {abi}: unsigned APK verified')
