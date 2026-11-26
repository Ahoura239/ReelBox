#!/usr/bin/env python3
"""Run native audio configuration/focus policy probes using verified cached app classes.

No Flutter, Gradle, Kotlin or native compilation. Only this Java test is compiled.
First prime the existing native-lifecycle harness under the compiler owner's control:
    python3 tool/native_player_lifecycle_test.py
Then run:
    python3 tool/native_player_audio_test.py [--test METHOD]
The shared .tooling.lock covers hash verification, javac and the test JVM.
JNI is shadowed; this is not decoded-PCM or physical-device evidence.
"""
import argparse
import fcntl
import hashlib
import json
import os
from pathlib import Path
import subprocess

import player_overlay_android_test as harness

ROOT = Path(__file__).resolve().parents[1]
CACHE = Path('/root/.hermes/cache/scratch/reelbox-native-lifecycle')
WORK = Path('/root/.hermes/cache/scratch/reelbox-native-audio')
TEST = ROOT / 'android/app/src/test/java/org/reelbox/reelbox/NativePlayerAudioAndroidTest.java'


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--test')
    args = parser.parse_args()
    with (ROOT / '.tooling.lock').open('a') as lock:
        print('Acquiring shared tooling lock (Java-only audio policy probe)', flush=True)
        fcntl.flock(lock, fcntl.LOCK_EX)
        stamp = CACHE / 'kotlin-inputs.json'
        if not stamp.is_file():
            raise RuntimeError('Parent must prime native lifecycle classes first; this probe never compiles production')
        hashes = json.loads(stamp.read_text())
        if not all(Path(p).is_file() and hashlib.sha256(Path(p).read_bytes()).hexdigest() == digest
                   for p, digest in hashes.items()):
            raise RuntimeError('Cached production classes do not match current source; ask compiler owner to refresh them')
        dependency_stamp = CACHE / 'dependency-fingerprint'
        if not dependency_stamp.is_file() or dependency_stamp.read_text() != hashlib.sha256(harness.BUILD.encode()).hexdigest():
            raise RuntimeError('Parent must prime matching harness dependencies; this probe never invokes Gradle')
        if not all(Path(p).is_file() for p in (CACHE / 'classpath.txt').read_text().splitlines()):
            raise RuntimeError('Cached harness dependencies are incomplete')
        if not (CACHE / 'classes/org/reelbox/reelbox/OverlayHostRunner.class').is_file():
            raise RuntimeError('Parent must prime the native lifecycle host runner')
        WORK.mkdir(parents=True, exist_ok=True)
        (WORK / 'tmp').mkdir(exist_ok=True)
        classes = WORK / 'classes'
        classes.mkdir(exist_ok=True)
        harness.WORK = CACHE
        deps = harness.resolve()  # Guarded above: cache-only; cannot invoke Gradle.
        cp = os.pathsep.join(map(str, [classes, CACHE / 'classes', harness.ANDROID,
            harness.cached_jar('org.jetbrains.kotlin/kotlin-stdlib', '2.4.0'),
            CACHE / 'libvlc-all-3.7.7-classes.jar', CACHE / 'core-1.16.0-classes.jar', *deps]))
        test_hash = hashlib.sha256(TEST.read_bytes()).hexdigest()
        subprocess.run([str(harness.JDK / 'bin/javac'), '-J-Xmx96m', '--release', '17',
            '-cp', cp, '-d', str(classes), str(TEST)], cwd=ROOT, check=True, timeout=90)
        opens = ['java.base/java.lang', 'java.base/java.util', 'java.base/java.io',
            'java.base/java.net', 'java.base/java.security', 'java.base/java.text',
            'java.base/jdk.internal.access', 'java.desktop/java.awt.font',
            'jdk.compiler/com.sun.tools.javac.api']
        command = [str(harness.JDK / 'bin/java'), '-Xmx256m', '-XX:MaxMetaspaceSize=128m', '-XX:+UseSerialGC',
            f'-Djava.io.tmpdir={WORK / "tmp"}', '-Drobolectric.dependency.repo.url=https://repo.maven.apache.org/maven2',
            f'-Dmaven.repo.local={CACHE.parent / "reelbox-overlay-android-tests/m2"}',
            '-Drobolectric.graphicsMode=LEGACY', *['--add-opens=' + p + '=ALL-UNNAMED' for p in opens],
            '-cp', cp, 'org.reelbox.reelbox.OverlayHostRunner',
            'org.reelbox.reelbox.NativePlayerAudioAndroidTest', str(WORK / 'audio-results.xml')]
        if args.test:
            command.append(args.test)
        result = subprocess.run(command, cwd=ROOT, stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True, timeout=120)
        print(result.stdout, end='')
        (WORK / 'audio.log').write_text(result.stdout)
        assert hashlib.sha256(TEST.read_bytes()).hexdigest() == test_hash, 'Test drifted during execution'
        assert all(hashlib.sha256(Path(p).read_bytes()).hexdigest() == digest for p, digest in hashes.items()), 'Production drifted during execution'
        (WORK / 'tested-inputs.json').write_text(json.dumps({**hashes, str(TEST): test_hash}, indent=2) + '\n')
        return result.returncode


if __name__ == '__main__':
    raise SystemExit(main())
