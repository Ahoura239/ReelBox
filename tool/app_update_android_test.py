#!/usr/bin/env python3
"""Compile/test Android update validation and installer intents, without installing.

APK PackageManager metadata/signatures are explicit fixture seams. No physical
Android installation, unknown-source settings UI, or decoder claim is made.
"""
import fcntl
import hashlib
import json
import os
from pathlib import Path

import player_overlay_android_test as harness
import native_player_timing_test as timing

ROOT = Path(__file__).resolve().parents[1]
WORK = Path('/root/.hermes/cache/scratch/reelbox-update-android')


def main():
    WORK.mkdir(parents=True, exist_ok=True)
    (WORK / 'tmp').mkdir(exist_ok=True)
    with (ROOT / '.tooling.lock').open('a') as lock:
        fcntl.flock(lock, fcntl.LOCK_EX)
        harness.LOCK_FD = lock.fileno()
        deps = harness.resolve()
        harness.WORK = timing.WORK = WORK
        stdlib = harness.cached_jar('org.jetbrains.kotlin/kotlin-stdlib', '2.4.0')
        core = timing.aar_classes('androidx.core/core', '1.16.0')
        classes = WORK / 'classes'
        classes.mkdir(exist_ok=True)
        cp = os.pathsep.join(map(str, [classes, harness.android_compile_jar(), stdlib, core, *deps]))
        compiler = [harness.cached_jar('org.jetbrains.kotlin/kotlin-compiler-embeddable', '2.4.0'), stdlib,
                    harness.cached_jar('org.jetbrains.kotlin/kotlin-script-runtime', '2.4.0'),
                    harness.cached_jar('org.jetbrains.kotlin/kotlin-reflect'),
                    harness.cached_jar('org.jetbrains.kotlinx/kotlinx-coroutines-core-jvm'),
                    harness.cached_jar('org.jetbrains/annotations')]
        compiler += sorted((harness.CACHE / 'org.jetbrains.intellij.deps/trove4j').glob('*/*/*.jar'))[-1:]
        source = ROOT / 'android/app/src/main/kotlin/org/reelbox/reelbox/AppUpdateInstaller.kt'
        test = ROOT / 'android/app/src/test/java/org/reelbox/reelbox/AppUpdateAndroidTest.java'
        hashes = {str(p): hashlib.sha256(p.read_bytes()).hexdigest() for p in [test, Path(__file__)] + ([source] if source.exists() else [])}
        (WORK / 'tested-inputs.json').write_text(json.dumps(hashes, indent=2) + '\n')
        if source.exists():
            harness.run([str(harness.JDK / 'bin/java'), '-Xmx256m', '-XX:+UseSerialGC',
                         '-cp', os.pathsep.join(map(str, compiler)), 'org.jetbrains.kotlin.cli.jvm.K2JVMCompiler',
                         '-jvm-target', '17', '-no-stdlib', '-no-reflect', '-classpath', cp,
                         '-d', str(classes), str(source)], log='kotlin-compile.log')
        (WORK / 'OverlayHostRunner.java').write_text(harness.RUNNER)
        harness.run([str(harness.JDK / 'bin/javac'), '-J-Xmx192m', '--release', '17', '-cp', cp, '-d', str(classes),
                     str(WORK / 'OverlayHostRunner.java'), str(test)], log='javac-update.log')
        opens = ['java.base/java.lang', 'java.base/java.util', 'java.base/java.io', 'java.base/java.net',
                 'java.base/java.security', 'java.base/java.text', 'java.base/jdk.internal.access',
                 'java.desktop/java.awt.font', 'jdk.compiler/com.sun.tools.javac.api']
        harness.run([str(harness.JDK / 'bin/java'), '-Xmx320m', '-XX:MaxMetaspaceSize=192m', '-XX:+UseSerialGC',
                     f'-Djava.io.tmpdir={WORK / "tmp"}', '-Drobolectric.dependency.repo.url=https://repo.maven.apache.org/maven2',
                     f'-Dmaven.repo.local={ROOT.parent / ".hermes/cache/scratch/reelbox-overlay-android-tests/m2"}',
                     '-Drobolectric.graphicsMode=LEGACY', *['--add-opens=' + p + '=ALL-UNNAMED' for p in opens], '-cp', cp,
                     'org.reelbox.reelbox.OverlayHostRunner', 'org.reelbox.reelbox.AppUpdateAndroidTest',
                     str(WORK / 'update-results.xml')], log='update.log')
        assert all(hashlib.sha256(Path(p).read_bytes()).hexdigest() == digest for p, digest in hashes.items()), 'Inputs changed during tests'
        print('PASS: actual Android update verifier/intents; fixture archive metadata; no install/device claim')


if __name__ == '__main__':
    main()
