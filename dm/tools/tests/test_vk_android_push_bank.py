"""Exercise the Android translator job without starting the builder."""
import ast
from pathlib import Path
import unittest


class PushBank(unittest.TestCase):
    def test_opt_in(self):
        path = Path(__file__).resolve().parents[2] / 'gfx/tools/vk_android_build.py'
        node = next(n for n in ast.parse(path.read_text()).body
                    if isinstance(n, ast.FunctionDef) and n.name == 'set_push_bank')
        scope = {}
        exec(compile(ast.Module([node], []), str(path), 'exec'), scope)
        for arch in ('sm86', None):
            for stage in ('vs', 'ps', 'cs', 'ms', 'gs', 'ds', 'hs'):
                for enabled in ([], ['vs'], ['vs', 'ps']):
                    job = {'stage': stage}
                    if arch:
                        job['arch'] = arch
                    scope['set_push_bank'](job, enabled)
                    if arch and stage in enabled:
                        self.assertEqual(job['stage_bank'], 25)
                    else:
                        self.assertNotIn('stage_bank', job)
