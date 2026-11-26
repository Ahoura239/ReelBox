"""Validate the native compiler's dependency routing without compiling code."""
import contextlib
import io
from pathlib import Path
import unittest
from unittest.mock import patch
import zipfile

import player_controls_test as controls


class NativeDependencyTests(unittest.TestCase):
    def test_native_compilation_receives_real_pinned_libvlc_classes(self):
        checked = []

        def inspect_compile(jars, sources, classpath, destination):
            if len(sources) < 3:
                return
            self.assertIn(controls.SRC / 'AppUpdateInstaller.kt', sources,
                          'MainActivity must compile with its new updater dependency')
            available = []
            for item in classpath:
                path = Path(item)
                if path.is_file() and zipfile.is_zipfile(path):
                    with zipfile.ZipFile(path) as archive:
                        if 'org/videolan/libvlc/MediaPlayer.class' in archive.namelist():
                            available.append(path)
            self.assertEqual(len(available), 1, 'Native compile needs exactly one real pinned LibVLC classes jar')
            checked.extend(available)

        with contextlib.redirect_stdout(io.StringIO()), \
             patch('sys.argv', ['player_controls_test.py', '--native']), \
             patch.object(controls.fcntl, 'flock'), \
             patch.object(controls, 'compile_sources', side_effect=inspect_compile), \
             patch.object(controls.subprocess, 'run'):
            controls.main()
        self.assertEqual(len(checked), 1)


if __name__ == '__main__':
    unittest.main()
