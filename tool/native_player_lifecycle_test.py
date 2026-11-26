#!/usr/bin/env python3
"""Exercise the actual native activity + pinned LibVLC Java surface lifecycle.

JNI playback/time/track calls and VLC XML inflation are explicit host seams.
AWindow, VideoHelper, attach/detach and Android holder callbacks run for real.
No physical-device, MediaCodec, network or decoded-frame claim is made.
"""
import argparse
import sys
import hashlib
import json
import os
from pathlib import Path
import shutil
import zipfile

import player_overlay_android_test as harness
import native_player_timing_test as timing

ROOT = Path(__file__).resolve().parents[1]
SRC = ROOT / 'android/app/src/main/kotlin/org/reelbox/reelbox'
WORK = Path(os.environ.get('REELBOX_NATIVE_WORK', '/root/.hermes/cache/scratch/reelbox-native-lifecycle'))


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--test')
    parser.add_argument('--suite', choices=['lifecycle', 'levels', 'overlay', 'timing', 'audio', 'all'], default='lifecycle')
    args = parser.parse_args()
    if os.environ.get('REELBOX_NATIVE_LOCKED') != '1':
        os.execvp('flock', ['flock', '--close', '/root/reelbox/.tooling.lock',
            'env', 'REELBOX_NATIVE_LOCKED=1', sys.executable, str(Path(__file__).resolve()), *sys.argv[1:]])
    WORK.mkdir(parents=True, exist_ok=True)
    (WORK / 'tmp').mkdir(exist_ok=True)
    harness.WORK = timing.WORK = WORK
    android = harness.ANDROID
    # flock --close above owns the global lease; child JVMs receive only /dev/null,
    # never the actual lock descriptor (including dependency resolver daemons).
    with open(os.devnull) as lock:
        print('Holding global tooling lock via flock --close', flush=True)
        harness.LOCK_FD = lock.fileno()
        deps = harness.resolve()
        stdlib = harness.cached_jar('org.jetbrains.kotlin/kotlin-stdlib', '2.4.0')
        vlc = timing.aar_classes('org.videolan.android/libvlc-all', '3.7.7')
        core = timing.aar_classes('androidx.core/core', '1.16.0')
        sources = [SRC / name for name in ('NativeUrlPolicy.kt', 'NativePlayerPolicy.kt', 'NativeFileIntents.kt',
                                           'PlayerControlsState.kt', 'PlayerOverlayView.kt', 'VlcPlayerActivity.kt')]
        source_hashes = {str(p): hashlib.sha256(p.read_bytes()).hexdigest() for p in sources}
        compiled = WORK / 'kotlin-inputs.json'
        classes = WORK / 'classes'
        fresh = compiled.is_file() and json.loads(compiled.read_text()) == source_hashes and (classes / 'org/reelbox/reelbox/VlcPlayerActivity.class').is_file()
        if classes.exists() and not fresh:
            shutil.rmtree(classes)
        classes.mkdir(exist_ok=True)
        cp = os.pathsep.join(map(str, [classes, android, stdlib, vlc, core, *deps]))
        compiler = [harness.cached_jar('org.jetbrains.kotlin/kotlin-compiler-embeddable', '2.4.0'), stdlib,
                    harness.cached_jar('org.jetbrains.kotlin/kotlin-script-runtime', '2.4.0'),
                    harness.cached_jar('org.jetbrains.kotlin/kotlin-reflect'),
                    harness.cached_jar('org.jetbrains.kotlinx/kotlinx-coroutines-core-jvm'),
                    harness.cached_jar('org.jetbrains/annotations')]
        compiler += sorted((harness.CACHE / 'org.jetbrains.intellij.deps/trove4j').glob('*/*/*.jar'))[-1:]
        sources = [SRC / name for name in ('NativeUrlPolicy.kt', 'NativePlayerPolicy.kt', 'NativeFileIntents.kt',
                                           'PlayerControlsState.kt', 'PlayerOverlayView.kt', 'VlcPlayerActivity.kt')]
        suites = {'lifecycle': 'NativePlayerLifecycleAndroidTest', 'levels': 'NativePlayerLevelsAndroidTest',
                  'overlay': 'PlayerOverlayAndroidTest', 'timing': 'NativePlayerTimingAndroidTest',
                  'audio': 'NativePlayerAudioAndroidTest'}
        tests = [ROOT / f'android/app/src/test/java/org/reelbox/reelbox/{name}.java' for name in suites.values()]
        pinned = ROOT / 'third_party/libvlc/libvlc-all-3.7.7-sources.jar'
        hashes = {str(p): hashlib.sha256(p.read_bytes()).hexdigest() for p in
                  [*sources, *tests, pinned, Path(__file__), Path(harness.__file__), Path(timing.__file__)]}
        (WORK / 'tested-inputs.json').write_text(json.dumps(hashes, indent=2) + '\n')
        if not fresh:
            harness.run([str(harness.JDK / 'bin/java'), '-Xmx256m', '-XX:+UseSerialGC', f'-Djava.io.tmpdir={WORK / "tmp"}',
                         '-cp', os.pathsep.join(map(str, compiler)), 'org.jetbrains.kotlin.cli.jvm.K2JVMCompiler',
                         '-jvm-target', '17', '-no-stdlib', '-no-reflect', '-classpath', cp,
                         '-d', str(classes), *map(str, sources)], log='kotlin-compile.log')
            assert source_hashes == {str(p): hashlib.sha256(p.read_bytes()).hexdigest() for p in sources}, 'Source changed while compiling'
            compiled.write_text(json.dumps(source_hashes, indent=2) + '\n')
        else:
            print('Kotlin classes match every current production-source SHA-256 (including overlay)', flush=True)
        # Host-only generated resource identifiers, not replacement VLC logic.
        # The real VideoHelper finds an equivalent programmatically built layout.
        aar = sorted((harness.CACHE / 'org.videolan.android/libvlc-all/3.7.7').glob('*/*.aar'))[-1]
        with zipfile.ZipFile(aar) as archive:
            entries = [line.split() for line in archive.read('R.txt').decode().splitlines()]
        groups = {}
        for index, (_, kind, name, _) in enumerate(entries, 1):
            groups.setdefault(kind, []).append(f'public static final int {name} = {0x7f000000 + index};')
        resource = WORK / 'R.java'
        resource.write_text('package org.videolan; public final class R {\n' + '\n'.join(
            'public static final class ' + kind + ' { ' + ' '.join(values) + ' }' for kind, values in groups.items()) + '\n}\n')
        (WORK / 'OverlayHostRunner.java').write_text(harness.RUNNER)
        (WORK / 'OverlayHarnessSmokeTest.java').write_text(harness.SMOKE)
        harness.run([str(harness.JDK / 'bin/javac'), '-J-Xmx192m', '--release', '17', '-cp', cp, '-d', str(classes),
                     str(resource), str(WORK / 'OverlayHostRunner.java'), str(WORK / 'OverlayHarnessSmokeTest.java'), *map(str, tests)], log='javac-lifecycle.log')
        opens = ['java.base/java.lang', 'java.base/java.util', 'java.base/java.io', 'java.base/java.net',
                 'java.base/java.security', 'java.base/java.text', 'java.base/jdk.internal.access',
                 'java.desktop/java.awt.font', 'jdk.compiler/com.sun.tools.javac.api']
        java = [str(harness.JDK / 'bin/java'), '-Xmx320m', '-XX:MaxMetaspaceSize=192m', '-XX:+UseSerialGC',
                f'-Djava.io.tmpdir={WORK / "tmp"}', '-Drobolectric.dependency.repo.url=https://repo.maven.apache.org/maven2',
                f'-Dmaven.repo.local={ROOT.parent / ".hermes/cache/scratch/reelbox-overlay-android-tests/m2"}', '-Drobolectric.graphicsMode=LEGACY',
                *['--add-opens=' + p + '=ALL-UNNAMED' for p in opens], '-cp', cp,
                'org.reelbox.reelbox.OverlayHostRunner']
        harness.run([*java, 'org.reelbox.reelbox.OverlayHarnessSmokeTest', str(WORK / 'smoke-results.xml')], log='smoke.log')
        for suite in suites if args.suite == 'all' else [args.suite]:
            command = [*java, 'org.reelbox.reelbox.' + suites[suite], str(WORK / f'{suite}-results.xml')]
            if args.test:
                command.append(args.test)
            harness.run(command, log=f'{suite}.log')
        assert all(hashlib.sha256(Path(p).read_bytes()).hexdigest() == digest for p, digest in hashes.items()), 'Inputs changed during tests; rerun'
        print('PASS: real activity + AWindow/VideoHelper Java lifecycle; shadow JNI/XML only; no decoder/device claims')


if __name__ == '__main__':
    main()
