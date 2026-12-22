"""Tests for x18_readonly / x18_writeonly classifiers and site_br_tab binary-search codegen."""
import ast
from pathlib import Path
import re
import struct
import sys
import unittest

TOOLS = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(TOOLS))
import nso_asm

tree = ast.parse((TOOLS / 'patch_nso.py').read_text(encoding='utf-8'))
WANT_FNS = {'num', 'x18_readonly', 'x18_writeonly', 'here', 'emit', 'emit_tp', 'emit_key_addr', 'emit_slot_addr', 'site_br_tab'}
WANT_CONSTS = {'SELECT_WRITES'}
nodes = [
    n for n in tree.body
    if (isinstance(n, ast.FunctionDef) and n.name in WANT_FNS)
    or (isinstance(n, ast.Assign) and any(isinstance(t, ast.Name) and t.id in WANT_CONSTS for t in n.targets))
]
scope = dict(
    vars(nso_asm),
    BX=nso_asm.B,
    struct=struct,
    re=re,
    patch=bytearray(),
    fix=[],
    PATCH_BASE=0x100000,
    KEY_PAGE_OFF=0x1000,
    KEY_INDEX={'K18': 0},
    TARGET='android',
)
exec(compile(ast.Module(body=nodes, type_ignores=[]), str(TOOLS / 'patch_nso.py'), 'exec'), scope)


class FakeIns:
    def __init__(self, mnemonic, op_str, word, writeback=False):
        self.mnemonic = mnemonic
        self.op_str = op_str
        self.bytes = struct.pack('<I', word)
        self.writeback = writeback


class X18ClassifierTest(unittest.TestCase):
    def test_readonly_and_writeonly_matrix(self):
        ro, wo = scope['x18_readonly'], scope['x18_writeonly']
        # Guaranteed read-only on x18/w18
        for ins in (
            FakeIns('cmp', 'x18, x0', 0xEB00025F),
            FakeIns('str', 'x0, [x18, #8]', 0xF9000640),
            FakeIns('ldr', 'x0, [x18, #8]', 0xF9400640),
            FakeIns('ldr', 'q0, [x18]', 0x3DC00240),
        ):
            self.assertTrue(ro(ins), f'expected readonly: {ins.mnemonic} {ins.op_str}')
            self.assertFalse(wo(ins), f'expected not writeonly: {ins.mnemonic} {ins.op_str}')
        # Guaranteed write-only on x18/w18
        for ins in (
            FakeIns('mov', 'x18, x0', 0xAA0003F2),
            FakeIns('mov', 'w18, w0', 0x2A0003F2),
            FakeIns('ldr', 'x18, [x0, #8]', 0xF9400412),
            FakeIns('csel', 'x18, x0, x1, eq', 0x9A810012),
        ):
            self.assertFalse(ro(ins), f'expected not readonly: {ins.mnemonic} {ins.op_str}')
            self.assertTrue(wo(ins), f'expected writeonly: {ins.mnemonic} {ins.op_str}')
        # Neither: read-modify-write, writeback, partial overwrite, status store, or ambiguous vector reg
        for ins in (
            FakeIns('str', 'x0, [x18, #8]!', 0xF8008E40, True),
            FakeIns('str', 'x0, [x18], #8', 0xF8008640, True),
            FakeIns('ldr', 'x0, [x18, #8]!', 0xF8408E40, True),
            FakeIns('adds', 'w18, w18, #1', 0x31000652),
            FakeIns('movk', 'x18, #0x1234, lsl #16', 0xF2A24692),
            FakeIns('ldr', 'x18, [x18, #8]', 0xF9400652),
            FakeIns('csel', 'x18, x18, x1, eq', 0x9A810252),
            FakeIns('stxr', 'w18, x0, [x1]', 0xC8127C20),
            FakeIns('ldr', 'q18, [x18]', 0x3DC00252),
        ):
            self.assertFalse(ro(ins), f'expected not readonly: {ins.mnemonic} {ins.op_str}')
            self.assertFalse(wo(ins), f'expected not writeonly: {ins.mnemonic} {ins.op_str}')


class BrTabBisectTest(unittest.TestCase):
    def test_br_tab_linear_and_bst_targets(self):
        for target in ('android', 'apple'):
            scope['TARGET'] = target
            for n in (1, 4, 8, 9, 15, 16, 17, 33, 64, 129):
                with self.subTest(target=target, n=n):
                    scope['patch'].clear()
                    scope['fix'].clear()
                    targets = [0x20000 + i * 0x34 for i in range(n)]
                    scope['site_br_tab'](None, targets[::-1] + targets[:min(3, n)])
                    code = [struct.unpack_from('<I', scope['patch'], o)[0] for o in range(0, len(scope['patch']), 4)]
                    base = scope['PATCH_BASE']
                    idx0 = code.index(nso_asm.LDRX(16, 16)) + 1
                    expected_tp = nso_asm.MRS_TPIDR(16) if target == 'android' else nso_asm.MRS_TPIDRRO(16)
                    self.assertIn(expected_tp, code[:idx0])

                    def run(x16):
                        pc = idx0
                        x17 = cmp_a = cmp_b = 0
                        for _ in range(300):
                            w = code[pc]
                            paddr = base + pc * 4
                            if (w & 0x9F00001F) == 0x90000011:
                                imm = (((w >> 5) & 0x7FFFF) << 2) | ((w >> 29) & 3)
                                if imm & (1 << 20): imm -= 1 << 21
                                x17 = (paddr & ~0xFFF) + (imm << 12)
                                pc += 1
                            elif (w & 0xFFC003FF) == 0x91000231:
                                x17 += (w >> 10) & 0xFFF
                                pc += 1
                            elif w == nso_asm.CMPR(16, 17):
                                cmp_a, cmp_b = x16, x17
                                pc += 1
                            elif (w & 0xFF00001F) == 0x54000000:
                                off = (w >> 5) & 0x7FFFF
                                if off & (1 << 18): off -= 1 << 19
                                pc = pc + off if cmp_a == cmp_b else pc + 1
                            elif (w & 0xFF00001F) == 0x54000008:
                                off = (w >> 5) & 0x7FFFF
                                if off & (1 << 18): off -= 1 << 19
                                pc = pc + off if cmp_a > cmp_b else pc + 1
                            elif w == nso_asm.LDUR(16, 31, -16):
                                self.assertEqual(code[pc + 1], nso_asm.LDUR(17, 31, -24))
                                bw = code[pc + 2]
                                self.assertEqual(bw & 0xFC000000, 0x14000000)
                                boff = bw & 0x3FFFFFF
                                if boff & (1 << 25): boff -= 1 << 26
                                return base + (pc + 2) * 4 + boff * 4
                            elif w == nso_asm.BRK(0x18):
                                return None
                            else:
                                self.fail(f'unexpected instruction {w:#x} at pc={pc}')
                        self.fail('exceeded step limit')

                    for t in targets:
                        self.assertEqual(run(t), t)
                    for miss in (targets[0] - 4, targets[0] + 4, targets[len(targets) // 2] + 4, targets[-1] + 4, 0):
                        self.assertIsNone(run(miss))


if __name__ == '__main__':
    unittest.main()
