"""Android startup GLSLC capture and build-scoped shader split inputs."""
import importlib.util
import os
from pathlib import Path
import shutil
import subprocess
import tempfile
import unittest
from unittest import mock

ROOT = Path(__file__).resolve().parents[3]
SRC = ROOT / 'android/app/src'
spec = importlib.util.spec_from_file_location('pack_android', ROOT / 'scripts/pack_android.py')
pack = importlib.util.module_from_spec(spec)
spec.loader.exec_module(pack)


class Captures(unittest.TestCase):
    @unittest.skipUnless(shutil.which('javac') and shutil.which('java'), 'no JDK')
    def test_capture_files(self):
        with tempfile.TemporaryDirectory() as d:
            stub = Path(d) / 'BuildConfig.java'
            stub.write_text('package dev.nxnative.android; final class BuildConfig {'
                            'static final String NX_GLSLC_PROFILES = "010055D009F78000"; }')
            subprocess.run(['javac', '-Xlint:all', '-Werror', '-d', d, stub,
                            SRC / 'main/java/dev/nxnative/android/GlslcCaptures.java',
                            SRC / 'jvmtest/java/dev/nxnative/android/GlslcCapturesJvmTest.java'], check=True)
            subprocess.run(['java', '-ea', '-cp', d, 'dev.nxnative.android.GlslcCapturesJvmTest', d], check=True)

    def test_child_split_uses_its_build_unless_overridden(self):
        with tempfile.TemporaryDirectory() as d:
            root = Path(d)
            game = mock.Mock(id='010055D009F78000', dir=root / 'profile')
            args = mock.Mock(in_process=True, program_romfs=None)
            (root / 'exefs').mkdir()
            (root / 'exefs/main').write_bytes(b'NSO0' + bytes(0x3c) + bytes(range(32)))
            capture = root / game.id / bytes(range(16)).hex()
            capture.mkdir(parents=True)
            (capture / '0123456789abcdef.glslc').touch()
            for explicit in ('', str(root / 'override')):
                with self.subTest(explicit=explicit), mock.patch.dict(os.environ, NX_GLSLC_ROOT=d, DM_GLSLC_CAPTURE=explicit), \
                     mock.patch.object(pack, 'ue_shaders', return_value=None), mock.patch.object(pack, 'run_in_process', return_value=1) as run:
                    with self.assertRaises(pack.Error):
                        pack.split_shaders(args, game, root, root / 'pkg')
                    self.assertEqual(run.call_args.args[2]['DM_GLSLC_CAPTURE'], explicit or str(capture))
