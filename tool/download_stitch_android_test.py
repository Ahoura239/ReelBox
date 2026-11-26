#!/usr/bin/env python3
"""Recompile Android multipart stitching and exercise real files/paths on SDK28.

Uses cached plugin classes only for unchanged surrounding plugin dependencies.
No WorkManager, network transfer, APK packaging, or physical-device claim.
Run after an Android build has populated build/background_downloader.
"""
import fcntl
import hashlib
import json
import os
from pathlib import Path
import shutil
import zipfile

import player_overlay_android_test as harness

ROOT = Path(__file__).resolve().parents[1]
WORK = Path('/root/.hermes/cache/scratch/reelbox-download-stitch-android')
SRC = ROOT / 'third_party/background_downloader/android/src/main/kotlin/com/bbflight/background_downloader'


def main():
    WORK.mkdir(parents=True, exist_ok=True)
    (WORK / 'tmp').mkdir(exist_ok=True)
    with (ROOT / '.tooling.lock').open('a') as lock:
        fcntl.flock(lock, fcntl.LOCK_EX)
        harness.LOCK_FD = lock.fileno()
        # Reuse the existing dependency manifest; all outputs use this test's directory.
        deps = harness.resolve()
        harness.WORK = WORK
        plugin = ROOT / 'build/background_downloader/tmp/kotlin-classes/release'
        if not (plugin / 'com/bbflight/background_downloader/TaskRunner.class').is_file():
            raise RuntimeError('Build the Android plugin first; unchanged dependency classes are absent')
        stdlib = harness.cached_jar('org.jetbrains.kotlin/kotlin-stdlib', '2.4.0')
        coroutines = harness.cached_jar('org.jetbrains.kotlinx/kotlinx-coroutines-core-jvm', '1.11.0')
        serialization = [harness.cached_jar('org.jetbrains.kotlinx/kotlinx-serialization-' + kind + '-jvm', '1.9.0') for kind in ('core', 'json')]
        # Runtime path resolution reads preferences; use real AndroidX implementations.
        for artifact, version in [('androidx.preference/preference', '1.2.1'),
                                  ('androidx.core/core', '1.17.0'),
                                  ('androidx.work/work-runtime', '2.11.0')]:
            aar = sorted((harness.CACHE / artifact / version).glob('*/*.aar'))[-1]
            target = WORK / (aar.stem + '-classes.jar')
            with zipfile.ZipFile(aar) as archive:
                target.write_bytes(archive.read('classes.jar'))
            deps.append(target)
        flutter = Path('/root/developer-tools/flutter/bin/cache/artifacts/engine/android-arm64-release/flutter.jar')
        classes = WORK / 'classes'
        if classes.exists():
            shutil.rmtree(classes)
        classes.mkdir()
        cp = os.pathsep.join(map(str, [classes, plugin, harness.ANDROID, stdlib, coroutines, *serialization, flutter, *deps]))
        compiler = [harness.cached_jar('org.jetbrains.kotlin/kotlin-compiler-embeddable', '2.4.0'), stdlib,
                    harness.cached_jar('org.jetbrains.kotlin/kotlin-script-runtime', '2.4.0'),
                    harness.cached_jar('org.jetbrains.kotlin/kotlin-reflect'), coroutines,
                    harness.cached_jar('org.jetbrains/annotations')]
        compiler += sorted((harness.CACHE / 'org.jetbrains.intellij.deps/trove4j').glob('*/*/*.jar'))[-1:]
        source = SRC / 'ParallelDownloadTaskRunner.kt'
        test = ROOT / 'tool/android/DownloadStitchAndroidTest.kt'
        inputs = [source, test, Path(__file__), *plugin.rglob('*.class'), *compiler, *serialization, flutter, *deps]
        hashes = {str(p): hashlib.sha256(p.read_bytes()).hexdigest() for p in inputs}
        serial_plugin = harness.cached_jar('org.jetbrains.kotlin/kotlin-serialization-compiler-plugin-embeddable', '2.4.0')
        harness.run([str(harness.JDK / 'bin/java'), '-Xmx256m', '-XX:+UseSerialGC', f'-Djava.io.tmpdir={WORK / "tmp"}',
                     '-cp', os.pathsep.join(map(str, compiler)), 'org.jetbrains.kotlin.cli.jvm.K2JVMCompiler',
                     '-jvm-target', '17', '-no-stdlib', '-no-reflect', '-classpath', cp,
                     '-Xplugin=' + str(serial_plugin), '-d', str(classes), str(source), str(test)], log='kotlin-compile.log')
        (WORK / 'OverlayHostRunner.java').write_text(harness.RUNNER)
        harness.run([str(harness.JDK / 'bin/javac'), '-J-Xmx128m', '--release', '17', '-cp', cp, '-d', str(classes),
                     str(WORK / 'OverlayHostRunner.java')], log='javac.log')
        opens = ['java.base/java.lang', 'java.base/java.util', 'java.base/java.io', 'java.base/java.net',
                 'java.base/java.security', 'java.base/java.text', 'java.base/jdk.internal.access',
                 'java.desktop/java.awt.font', 'jdk.compiler/com.sun.tools.javac.api']
        harness.run([str(harness.JDK / 'bin/java'), '-Xmx256m', '-XX:MaxMetaspaceSize=192m', '-XX:+UseSerialGC',
                     f'-Djava.io.tmpdir={WORK / "tmp"}', '-Drobolectric.dependency.repo.url=https://repo.maven.apache.org/maven2',
                     '-Dmaven.repo.local=/root/.hermes/cache/scratch/reelbox-overlay-android-tests/m2',
                     '-Drobolectric.graphicsMode=LEGACY', *['--add-opens=' + p + '=ALL-UNNAMED' for p in opens],
                     '-cp', cp, 'org.reelbox.reelbox.OverlayHostRunner',
                     'com.bbflight.background_downloader.DownloadStitchAndroidTest', str(WORK / 'results.xml')], log='stitch.log')
        assert all(hashlib.sha256(Path(p).read_bytes()).hexdigest() == digest for p, digest in hashes.items()), 'Inputs changed during tests'
        (WORK / 'tested-inputs.json').write_text(json.dumps(hashes, indent=2) + '\n')
        print('PASS: freshly compiled production Android stitching, real SDK28 paths/files; surrounding plugin dependencies cached; no network/device/APK claim')


if __name__ == '__main__':
    main()
