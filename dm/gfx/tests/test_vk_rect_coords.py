"""Tests for NVN_TEXTURE_TARGET_RECTANGLE coordinate normalization (vk_android_spv.rect_coords and vka_support_rect_mask)."""
from pathlib import Path
import shutil
import subprocess
import sys
import tempfile
import unittest

HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(HERE.parents[0] / 'tools'))
import vk_android_spv as spv  # noqa: E402

ASM_SAMPLE = '''
               OpCapability Shader
               OpMemoryModel Logical GLSL450
               OpEntryPoint Fragment %main "main" %uv %uv3 %out %t3 %t35 %sb
               OpExecutionMode %main OriginUpperLeft
               OpName %sb "support_buffer"
               OpDecorate %uv Location 0
               OpDecorate %uv3 Location 1
               OpDecorate %out Location 0
               OpDecorate %t3 DescriptorSet 0
               OpDecorate %t3 Binding 259
               OpDecorate %t35 DescriptorSet 0
               OpDecorate %t35 Binding 291
               OpDecorate %sb DescriptorSet 0
               OpDecorate %sb Binding 256
               OpDecorate %sb_s Block
               OpMemberDecorate %sb_s 0 Offset 0
               OpMemberDecorate %sb_s 1 Offset 16
               OpMemberDecorate %sb_s 2 Offset 144
               OpMemberDecorate %sb_s 3 Offset 160
               OpMemberDecorate %sb_s 4 Offset 176
               OpMemberDecorate %sb_s 5 Offset 192
               OpMemberDecorate %sb_s 6 Offset 1360
               OpMemberDecorate %sb_s 7 Offset 1376
               OpDecorate %arr_u32 ArrayStride 16
               OpDecorate %arr_f32 ArrayStride 16
       %void = OpTypeVoid
         %fn = OpTypeFunction %void
       %bool = OpTypeBool
      %float = OpTypeFloat 32
        %int = OpTypeInt 32 1
       %uint = OpTypeInt 32 0
        %v2f = OpTypeVector %float 2
        %v3f = OpTypeVector %float 3
        %v4f = OpTypeVector %float 4
        %v4i = OpTypeVector %int 4
        %v2i = OpTypeVector %int 2
         %c8 = OpConstant %uint 8
        %c73 = OpConstant %uint 73
    %arr_u32 = OpTypeArray %uint %c8
    %arr_f32 = OpTypeArray %float %c73
       %sb_s = OpTypeStruct %uint %arr_u32 %v4f %v4f %int %arr_f32 %v4i %int
       %psbs = OpTypePointer Uniform %sb_s
         %sb = OpVariable %psbs Uniform
        %img = OpTypeImage %float 2D 0 0 0 1 Unknown
         %si = OpTypeSampledImage %img
        %psi = OpTypePointer UniformConstant %si
       %pv2f = OpTypePointer Input %v2f
       %pv3f = OpTypePointer Input %v3f
       %pv4f = OpTypePointer Output %v4f
         %t3 = OpVariable %psi UniformConstant
        %t35 = OpVariable %psi UniformConstant
         %uv = OpVariable %pv2f Input
        %uv3 = OpVariable %pv3f Input
        %out = OpVariable %pv4f Output
         %f0 = OpConstant %float 0
         %i0 = OpConstant %int 0
       %true = OpConstantTrue %bool
     %v2i_0 = OpConstantComposite %v2i %i0 %i0
       %main = OpFunction %void None %fn
      %entry = OpLabel
          %c = OpLoad %v2f %uv
         %c3 = OpLoad %v3f %uv3
         %s3 = OpLoad %si %t3
        %s35 = OpLoad %si %t35
               OpSelectionMerge %merge None
               OpBranchConditional %true %b_then %b_else
     %b_then = OpLabel
         %a1 = OpImageSampleImplicitLod %v4f %s3 %c
               OpBranch %merge
     %b_else = OpLabel
         %a2 = OpImageSampleExplicitLod %v4f %s35 %c Lod %f0
               OpBranch %merge
      %merge = OpLabel
        %phi = OpPhi %v4f %a1 %b_then %a2 %b_else
         %p1 = OpImageSampleProjImplicitLod %v4f %s3 %c3
       %img3 = OpImage %img %s3
        %ftc = OpImageFetch %v4f %img3 %v2i_0
        %sum = OpFAdd %v4f %phi %p1
       %sum2 = OpFAdd %v4f %sum %ftc
               OpStore %out %sum2
               OpReturn
               OpFunctionEnd
'''

ASM_FETCH_ONLY = '''
               OpCapability Shader
               OpMemoryModel Logical GLSL450
               OpEntryPoint Fragment %main "main" %out %t3
               OpExecutionMode %main OriginUpperLeft
               OpDecorate %out Location 0
               OpDecorate %t3 DescriptorSet 0
               OpDecorate %t3 Binding 259
       %void = OpTypeVoid
         %fn = OpTypeFunction %void
      %float = OpTypeFloat 32
        %int = OpTypeInt 32 1
        %v4f = OpTypeVector %float 4
        %v2i = OpTypeVector %int 2
        %img = OpTypeImage %float 2D 0 0 0 1 Unknown
       %pimg = OpTypePointer UniformConstant %img
       %pv4f = OpTypePointer Output %v4f
         %t3 = OpVariable %pimg UniformConstant
        %out = OpVariable %pv4f Output
         %i0 = OpConstant %int 0
     %v2i_0 = OpConstantComposite %v2i %i0 %i0
       %main = OpFunction %void None %fn
      %entry = OpLabel
       %imv = OpLoad %img %t3
        %ftc = OpImageFetch %v4f %imv %v2i_0
               OpStore %out %ftc
               OpReturn
               OpFunctionEnd
'''


ASM_LOOP_HEADER = '''
               OpCapability Shader
               OpMemoryModel Logical GLSL450
               OpEntryPoint Fragment %main "main" %uv %out %t3 %sb
               OpExecutionMode %main OriginUpperLeft
               OpName %sb "support_buffer"
               OpDecorate %uv Location 0
               OpDecorate %out Location 0
               OpDecorate %t3 DescriptorSet 0
               OpDecorate %t3 Binding 259
               OpDecorate %sb DescriptorSet 0
               OpDecorate %sb Binding 256
               OpDecorate %sb_s Block
               OpMemberDecorate %sb_s 0 Offset 0
               OpMemberDecorate %sb_s 1 Offset 16
               OpMemberDecorate %sb_s 2 Offset 144
               OpMemberDecorate %sb_s 3 Offset 160
               OpMemberDecorate %sb_s 4 Offset 176
               OpMemberDecorate %sb_s 5 Offset 192
               OpMemberDecorate %sb_s 6 Offset 1360
               OpMemberDecorate %sb_s 7 Offset 1376
               OpDecorate %arr_u32 ArrayStride 16
               OpDecorate %arr_f32 ArrayStride 16
       %void = OpTypeVoid
         %fn = OpTypeFunction %void
       %bool = OpTypeBool
      %float = OpTypeFloat 32
        %int = OpTypeInt 32 1
       %uint = OpTypeInt 32 0
        %v2f = OpTypeVector %float 2
        %v4f = OpTypeVector %float 4
        %v4i = OpTypeVector %int 4
         %c8 = OpConstant %uint 8
        %c73 = OpConstant %uint 73
    %arr_u32 = OpTypeArray %uint %c8
    %arr_f32 = OpTypeArray %float %c73
       %sb_s = OpTypeStruct %uint %arr_u32 %v4f %v4f %int %arr_f32 %v4i %int
       %psbs = OpTypePointer Uniform %sb_s
         %sb = OpVariable %psbs Uniform
        %img = OpTypeImage %float 2D 0 0 0 1 Unknown
         %si = OpTypeSampledImage %img
        %psi = OpTypePointer UniformConstant %si
       %pv2f = OpTypePointer Input %v2f
       %pv4f = OpTypePointer Output %v4f
         %t3 = OpVariable %psi UniformConstant
         %uv = OpVariable %pv2f Input
        %out = OpVariable %pv4f Output
      %false = OpConstantFalse %bool
       %main = OpFunction %void None %fn
      %entry = OpLabel
          %c = OpLoad %v2f %uv
         %s3 = OpLoad %si %t3
               OpBranch %l_hdr
      %l_hdr = OpLabel
          %h = OpImageSampleImplicitLod %v4f %s3 %c
               OpLoopMerge %l_merge %l_cont None
               OpBranchConditional %false %l_body %l_merge
     %l_body = OpLabel
               OpBranch %l_cont
     %l_cont = OpLabel
               OpBranch %l_hdr
    %l_merge = OpLabel
               OpStore %out %h
               OpReturn
               OpFunctionEnd
'''

ASM_CONTINUE_TARGET = '''
               OpCapability Shader
               OpMemoryModel Logical GLSL450
               OpEntryPoint Fragment %main "main" %uv %out %t3 %sb
               OpExecutionMode %main OriginUpperLeft
               OpName %sb "support_buffer"
               OpDecorate %uv Location 0
               OpDecorate %out Location 0
               OpDecorate %t3 DescriptorSet 0
               OpDecorate %t3 Binding 259
               OpDecorate %sb DescriptorSet 0
               OpDecorate %sb Binding 256
               OpDecorate %sb_s Block
               OpMemberDecorate %sb_s 0 Offset 0
               OpMemberDecorate %sb_s 1 Offset 16
               OpMemberDecorate %sb_s 2 Offset 144
               OpMemberDecorate %sb_s 3 Offset 160
               OpMemberDecorate %sb_s 4 Offset 176
               OpMemberDecorate %sb_s 5 Offset 192
               OpMemberDecorate %sb_s 6 Offset 1360
               OpMemberDecorate %sb_s 7 Offset 1376
               OpDecorate %arr_u32 ArrayStride 16
               OpDecorate %arr_f32 ArrayStride 16
       %void = OpTypeVoid
         %fn = OpTypeFunction %void
       %bool = OpTypeBool
      %float = OpTypeFloat 32
        %int = OpTypeInt 32 1
       %uint = OpTypeInt 32 0
        %v2f = OpTypeVector %float 2
        %v4f = OpTypeVector %float 4
        %v4i = OpTypeVector %int 4
         %c8 = OpConstant %uint 8
        %c73 = OpConstant %uint 73
    %arr_u32 = OpTypeArray %uint %c8
    %arr_f32 = OpTypeArray %float %c73
       %sb_s = OpTypeStruct %uint %arr_u32 %v4f %v4f %int %arr_f32 %v4i %int
       %psbs = OpTypePointer Uniform %sb_s
         %sb = OpVariable %psbs Uniform
        %img = OpTypeImage %float 2D 0 0 0 1 Unknown
         %si = OpTypeSampledImage %img
        %psi = OpTypePointer UniformConstant %si
       %pv2f = OpTypePointer Input %v2f
       %pv4f = OpTypePointer Output %v4f
         %t3 = OpVariable %psi UniformConstant
         %uv = OpVariable %pv2f Input
        %out = OpVariable %pv4f Output
      %false = OpConstantFalse %bool
         %f0 = OpConstant %float 0
        %v4z = OpConstantComposite %v4f %f0 %f0 %f0 %f0
       %main = OpFunction %void None %fn
      %entry = OpLabel
          %c = OpLoad %v2f %uv
         %s3 = OpLoad %si %t3
               OpBranch %l_hdr
      %l_hdr = OpLabel
        %acc = OpPhi %v4f %v4z %entry %nxt %l_cont
               OpLoopMerge %l_merge %l_cont None
               OpBranchConditional %false %l_body %l_merge
     %l_body = OpLabel
               OpBranch %l_cont
     %l_cont = OpLabel
        %nxt = OpImageSampleImplicitLod %v4f %s3 %c
               OpBranch %l_hdr
    %l_merge = OpLabel
               OpStore %out %acc
               OpReturn
               OpFunctionEnd
'''


@unittest.skipUnless(shutil.which('spirv-as') and shutil.which('spirv-val'), 'needs SPIRV-Tools')
class RectCoordsTest(unittest.TestCase):
    def _run_pass(self, asm_text, before=None):
        with tempfile.TemporaryDirectory() as d:
            d = Path(d)
            (d / 'a.spvasm').write_text(asm_text)
            subprocess.run(['spirv-as', '--target-env', 'vulkan1.3', str(d / 'a.spvasm'), '-o', str(d / 'a.spv')], check=True)
            m = spv.Module((d / 'a.spv').read_bytes())
            if before: before(m)
            labels_before = [x[1] for x in m.ins if x[0] & 0xffff == spv.OP_LABEL]
            sel_before = sum(1 for x in m.ins if x[0] & 0xffff == 247)
            n = spv.rect_coords(m)
            labels_after = [x[1] for x in m.ins if x[0] & 0xffff == spv.OP_LABEL]
            sel_after = sum(1 for x in m.ins if x[0] & 0xffff == 247)
            self.assertEqual(labels_after, labels_before)
            self.assertEqual(sel_after, sel_before)
            (d / 'b.spv').write_bytes(m.data())
            r = subprocess.run(['spirv-val', '--target-env', 'vulkan1.3', str(d / 'b.spv')], capture_output=True, text=True)
            self.assertEqual(r.returncode, 0, r.stdout + r.stderr)
            return m, n

    @staticmethod
    def _by(m):
        return {x[2]: x for x in m.ins if len(x) > 2 and x[1] in m.types}

    def _scale(self, by, k):
        """k = (s == 0 ? 1 : s), s a vec2 of the support buffer's RECTANGLE table → s's load"""
        sel = by[k]
        self.assertEqual(sel[0] & 0xffff, spv.OP_SELECT)
        eq, one, s2 = by[sel[3]], by[sel[4]], by[sel[5]]
        self.assertEqual((eq[0] & 0xffff, eq[3]), (180, sel[5]))   # OpFOrdEqual(s, 0)
        self.assertEqual(one[0] & 0xffff, spv.OP_CONSTANT_COMPOSITE)
        self.assertEqual(s2[0] & 0xffff, 79)   # the vec2 shuffled out of the table's vec4
        return sel[5]

    def _scaled(self, by, r):
        """r = x * k → (x, k)"""
        mul = by[r]
        self.assertEqual(mul[0] & 0xffff, spv.OP_FMUL)
        self._scale(by, mul[4])
        return mul[3], mul[4]

    def test_rect_coords_spirv(self):
        m, n = self._run_pass(ASM_SAMPLE)
        self.assertEqual(n, 3)
        ops = [x[0] & 0xffff for x in m.ins]
        self.assertEqual(ops.count(103), 0)  # no OpImageQuerySizeLod
        self.assertEqual(ops.count(spv.OP_SELECT), 3)   # 3x k = s == 0 ? 1 : s
        self.assertEqual(ops.count(spv.OP_EXT_INST), 0)   # no Fma: the coordinate is multiplied, 1/width stored as it is

    def test_loop_header_sample(self):
        m, n = self._run_pass(ASM_LOOP_HEADER)
        self.assertEqual(n, 1)
        by = self._by(m)
        self._scaled(by, next(x for x in m.ins if x[0] & 0xffff == 87)[4])

    def test_continue_target_sample(self):
        m, n = self._run_pass(ASM_CONTINUE_TARGET)
        self.assertEqual(n, 1)
        self.assertEqual([x[0] & 0xffff for x in m.ins].count(spv.OP_SELECT), 1)

    def test_const_after_struct(self):
        asm = ASM_LOOP_HEADER.replace(
            '%false = OpConstantFalse %bool',
            '%false = OpConstantFalse %bool\n        %c32 = OpConstant %uint 32',
        )
        m, n = self._run_pass(asm)
        self.assertEqual(n, 1)

    def test_zero_scale_is_one(self):
        """The ones k takes where the table holds 0 (a binding not RECTANGLE, a draw without one) are 1.0f exactly: c * 1 = c"""
        m, n = self._run_pass(ASM_LOOP_HEADER)
        by = self._by(m)
        sel = next(x for x in m.ins if x[0] & 0xffff == spv.OP_SELECT)
        one, zero = by[sel[4]], by[by[sel[3]][4]]
        self.assertEqual([by[c][3] for c in one[3:]], [0x3f800000] * 2)
        self.assertEqual([by[c][3] for c in zero[3:]], [0] * 2)

    def test_query_lod(self):
        """OpImageQueryLod reads the coordinate the samples read (105; 101 is OpImageQueryFormat)"""
        asm = ASM_LOOP_HEADER.replace('OpCapability Shader\n', 'OpCapability Shader\n               OpCapability ImageQuery\n').replace(
            '               OpBranch %l_hdr\n      %l_hdr', '        %lod = OpImageQueryLod %v2f %s3 %c\n               OpBranch %l_hdr\n      %l_hdr', 1)
        m, n = self._run_pass(asm)
        self.assertEqual(n, 2)
        by = self._by(m)
        query = next(x for x in m.ins if x[0] & 0xffff == 105)
        game = next(x[2] for x in m.ins if x[0] & 0xffff == spv.OP_LOAD and x[1] == query[1])
        self.assertEqual(self._scaled(by, query[4])[0], game)
        self.assertEqual(self._scaled(by, next(x for x in m.ins if x[0] & 0xffff == 87)[4])[0], game)

    def _offset_terms(self, by, d):
        """d = the vec2 of a lowered coordinate's offset terms: each float(offset) / float(size)"""
        cons = by[d]
        self.assertEqual(cons[0] & 0xffff, spv.OP_COMPOSITE_CONSTRUCT)
        for t in cons[3:5]:
            t = by[t]
            self.assertEqual((t[0] & 0xffff, by[t[3]][0] & 0xffff, by[t[4]][0] & 0xffff), (136, 111, 111))   # OpFDiv(ConvertSToF(offset), ConvertSToF(size))

    def test_lowered_offset(self):
        """A register offset lower_sample_offsets moved into the coordinate is normalized already: only the game's own coordinate is scaled, fma(c, k, offset / size)"""
        asm = self._offset_asm('%h = OpImageSampleImplicitLod %v4f %s3 %c Offset %off')
        m, n = self._run_pass(asm, spv.lower_image_offsets)
        self.assertEqual(n, 2)   # the sample and the query of its level
        by = self._by(m)
        game = next(x[2] for x in m.ins if x[0] & 0xffff == spv.OP_LOAD and x[1] == m.find_type(spv.OP_TYPE_VECTOR, m.find_type(spv.OP_TYPE_FLOAT, 32), 2))
        sample = by[next(x for x in m.ins if x[0] & 0xffff == 87)[4]]
        query = next(x for x in m.ins if x[0] & 0xffff == 105)
        self.assertEqual((sample[0] & 0xffff, sample[4], sample[5]), (spv.OP_EXT_INST, 50, game))
        self._scale(by, sample[6])
        self._offset_terms(by, sample[7])   # the offset terms, added unscaled
        self.assertEqual(self._scaled(by, query[4])[0], game)

    def _offset_asm(self, sample):
        """ASM_LOOP_HEADER with its sample replaced by sample, a register offset %off (ivec2) and a vec3 %c3 = (c, 2.0) at hand"""
        asm = ASM_LOOP_HEADER.replace('%h = OpImageSampleImplicitLod %v4f %s3 %c', sample).replace(
            '         %s3 = OpLoad %si %t3\n', '         %s3 = OpLoad %si %t3\n         %ci = OpConvertFToS %v2i %c\n        %off = OpIAdd %v2i %ci %ci\n'
            '         %c3 = OpCompositeConstruct %v3f %c %two\n').replace(
            '        %v4i = OpTypeVector %int 4\n', '        %v4i = OpTypeVector %int 4\n        %v2i = OpTypeVector %int 2\n        %v3f = OpTypeVector %float 3\n'
            '        %two = OpConstant %float 2\n')
        self.assertIn(sample, asm)
        return asm

    def test_gradients_scaled(self):
        """Explicit gradients are texel-sized for a RECTANGLE view too: dx and dy each become g * k, with the coordinate's k"""
        asm = self._offset_asm('%h = OpImageSampleExplicitLod %v4f %s3 %c Grad %c %c')
        m, n = self._run_pass(asm)
        self.assertEqual(n, 1)
        by = self._by(m)
        sample = next(x for x in m.ins if x[0] & 0xffff == 88)
        game = next(x[2] for x in m.ins if x[0] & 0xffff == spv.OP_LOAD and x[1] == m.find_type(spv.OP_TYPE_VECTOR, m.find_type(spv.OP_TYPE_FLOAT, 32), 2))
        self.assertEqual(sample[5], 0x04)
        c, k = self._scaled(by, sample[4])
        for g in (sample[6], sample[7]):
            self.assertEqual(self._scaled(by, g), (game, k))

    def test_gradients_with_a_lowered_offset(self):
        """Grad with a register offset: lower_sample_offsets moves the offset into the coordinate (its divisor level 0's size) and leaves the game's gradients as they
        are; rect_coords then scales the game's coordinate and each gradient by the same k (texel units to normalized, as for the coordinate), and the offset terms not
        at all"""
        asm = self._offset_asm('%h = OpImageSampleExplicitLod %v4f %s3 %c Grad|Offset %c %c %off')
        lowered = []
        def lower(m):
            spv.lower_image_offsets(m)
            s = next(x for x in m.ins if x[0] & 0xffff == 88)
            self.assertEqual((s[5], len(s)), (0x04, 8), 'Grad alone: the offset operand is gone')
            lowered.append((s[6], s[7]))
        m, n = self._run_pass(asm, lower)
        self.assertEqual(n, 1)
        by = self._by(m)
        game = next(x[2] for x in m.ins if x[0] & 0xffff == spv.OP_LOAD and x[1] == m.find_type(spv.OP_TYPE_VECTOR, m.find_type(spv.OP_TYPE_FLOAT, 32), 2))
        sample = next(x for x in m.ins if x[0] & 0xffff == 88)
        self.assertEqual(lowered[0], (game, game), 'the lowering kept the game\'s gradients')
        fma = by[sample[4]]
        self.assertEqual((fma[0] & 0xffff, fma[4], fma[5]), (spv.OP_EXT_INST, 50, game))
        k = fma[6]
        self._scale(by, k)
        self._offset_terms(by, fma[7])
        for g in (sample[6], sample[7]):
            self.assertEqual(self._scaled(by, g), (game, k), 'each gradient is g * k with the coordinate\'s own k')

    def test_offset_term_checked(self):
        """A lowered coordinate whose added term is no longer float(offset) / float(size) (here c + c) is refused, not taken for an offset"""
        asm = self._offset_asm('%h = OpImageSampleImplicitLod %v4f %s3 %c Offset %off')
        with tempfile.TemporaryDirectory() as d:
            d = Path(d); (d / 'a.spvasm').write_text(asm)
            subprocess.run(['spirv-as', '--target-env', 'vulkan1.3', str(d / 'a.spvasm'), '-o', str(d / 'a.spv')], check=True)
            m = spv.Module((d / 'a.spv').read_bytes()); spv.lower_image_offsets(m)
            k = next(k for k, x in enumerate(m.ins) if x[0] & 0xffff == 87)
            cons = next(x for x in m.ins if x[0] & 0xffff == spv.OP_COMPOSITE_CONSTRUCT and x[2] == m.ins[k][4])
            add = next(x for x in m.ins if x[2:3] == [cons[3]])
            add[4] = add[3]   # c.x + c.x
            with self.assertRaisesRegex(ValueError, 'no longer c [+] offset / size'):
                spv.rect_coords(m)

    def test_size_of_the_matching_axis(self):
        """An offset term divided by the other axis' size (x by the height) is refused: each denominator is that axis of this sample's own size query"""
        asm = self._offset_asm('%h = OpImageSampleImplicitLod %v4f %s3 %c Offset %off')
        with tempfile.TemporaryDirectory() as d:
            d = Path(d); (d / 'a.spvasm').write_text(asm)
            subprocess.run(['spirv-as', '--target-env', 'vulkan1.3', str(d / 'a.spvasm'), '-o', str(d / 'a.spv')], check=True)
            m = spv.Module((d / 'a.spv').read_bytes()); spv.lower_image_offsets(m)
            ex = [x for x in m.ins if x[0] & 0xffff == spv.OP_COMPOSITE_EXTRACT and any(y[2:3] == [x[3]] and y[0] & 0xffff == 103 for y in m.ins)]
            self.assertEqual([x[4] for x in ex], [0, 1])
            ex[0][4], ex[1][4] = 1, 0   # width and height swapped
            with self.assertRaisesRegex(ValueError, 'no longer c [+] offset / size'):
                spv.rect_coords(m)

    def test_size_query_of_this_sample(self):
        """Two lowered samples of the same image at different levels: a divisor that reads the other sample's size query (the same image, the same axis, another
        mip) is refused; each sample's query must be the one made just before it"""
        asm = self._offset_asm('%h = OpImageSampleImplicitLod %v4f %s3 %c Offset %off\n         %h2 = OpImageSampleExplicitLod %v4f %s3 %c Lod|Offset %two %off')
        with tempfile.TemporaryDirectory() as d:
            d = Path(d); (d / 'a.spvasm').write_text(asm)
            subprocess.run(['spirv-as', '--target-env', 'vulkan1.3', str(d / 'a.spvasm'), '-o', str(d / 'a.spv')], check=True)
            for swap in (False, True):
                m = spv.Module((d / 'a.spv').read_bytes()); spv.lower_image_offsets(m)
                by = self._by(m)
                q = [x[2] for x in m.ins if x[0] & 0xffff == 103]
                self.assertEqual(len(q), 2)
                cv = [x for x in m.ins if x[0] & 0xffff == 111 and x[3] in by and by[x[3]][0] & 0xffff == spv.OP_COMPOSITE_EXTRACT and by[x[3]][3] in q]
                first = next(x for x in cv if by[x[3]][3] == q[0] and by[x[3]][4] == 0)
                second = next(x for x in cv if by[x[3]][3] == q[1] and by[x[3]][4] == 0)
                if not swap:
                    self.assertEqual(spv.rect_coords(m), 3)   # (two samples and the first one's level query)
                    continue
                second[3] = first[3]   # the second sample's x divisor: the first sample's query, another mip
                with self.assertRaisesRegex(ValueError, 'no longer c [+] offset / size'):
                    spv.rect_coords(m)

    def test_size_query_made_for_it(self):
        """A second size query of the same OpImage at another level in the same window (between the previous sample and this one): a divisor reading it is refused,
        as is a window with two queries named as the lowering's (the one made for the sample is named OFFSET_SIZE)"""
        asm = self._offset_asm('%h = OpImageSampleExplicitLod %v4f %s3 %c Lod|Offset %two %off')
        with tempfile.TemporaryDirectory() as d:
            d = Path(d); (d / 'a.spvasm').write_text(asm)
            subprocess.run(['spirv-as', '--target-env', 'vulkan1.3', str(d / 'a.spvasm'), '-o', str(d / 'a.spv')], check=True)
            for case in ('as made', 'other query', 'two named'):
                with self.subTest(case=case):
                    m = spv.Module((d / 'a.spv').read_bytes()); spv.lower_image_offsets(m)
                    by = self._by(m)
                    k = next(k for k, x in enumerate(m.ins) if x[0] & 0xffff == 103)
                    q = m.ins[k]
                    self.assertIn(spv.OFFSET_SIZE, [spv.string_at(x, 2)[0] for x in m.ins if x[0] & 0xffff == spv.OP_NAME and x[1] == q[2]])
                    if case == 'as made':
                        self.assertEqual(spv.rect_coords(m), 1); continue
                    q2 = list(q); q2[2] = m.new_id(); q2[4] = m.add_const(m.find_type(spv.OP_TYPE_INT, 32, 1), 0)   # the same OpImage at level 0
                    k = next(k for k, x in enumerate(m.ins) if x[2:3] == [q[2]])
                    m.ins.insert(k + 1, q2)
                    if case == 'other query':
                        for x in m.ins:   # the x divisor reads the second query
                            if x[0] & 0xffff == spv.OP_COMPOSITE_EXTRACT and x[3] == q[2] and x[4] == 0: x[3] = q2[2]
                    else:
                        nm = spv.lit_string(spv.OFFSET_SIZE); at = next(i for i, x in enumerate(m.ins) if x[0] & 0xffff == spv.OP_NAME)
                        m.ins.insert(at, [(2 + len(nm)) << 16 | spv.OP_NAME, q2[2], *nm])
                    m.index()
                    with self.assertRaisesRegex(ValueError, 'no longer c [+] offset / size'):
                        spv.rect_coords(m)

    def test_lowered_offset_survives_a_reparse(self):
        """The mark lower_sample_offsets leaves is in the module (an OpName), so a pass that re-parses it keeps the single scaling; a lowered coordinate rebuilt into
        another shape is refused (ValueError), not scaled twice; the mark is gone after rect_coords"""
        asm = self._offset_asm('%h = OpImageSampleImplicitLod %v4f %s3 %c Offset %off')
        m, n = self._run_pass(asm, lambda m: (spv.lower_image_offsets(m), m.__init__(m.data())))
        self.assertEqual(n, 2)
        self.assertNotIn(spv.OFFSET_LOWERED, m.names.values())
        sample = next(x for x in m.ins if x[0] & 0xffff == 87)
        by = self._by(m)
        self.assertEqual(by[by[sample[4]][7]][0] & 0xffff, spv.OP_COMPOSITE_CONSTRUCT)   # fma(c, k, offset / size): the terms unscaled
        with tempfile.TemporaryDirectory() as d:
            d = Path(d); (d / 'a.spvasm').write_text(asm)
            subprocess.run(['spirv-as', '--target-env', 'vulkan1.3', str(d / 'a.spvasm'), '-o', str(d / 'a.spv')], check=True)
            m = spv.Module((d / 'a.spv').read_bytes()); spv.lower_image_offsets(m)
            k = next(k for k, x in enumerate(m.ins) if x[0] & 0xffff == 87)
            cons = next(x for x in m.ins if x[0] & 0xffff == spv.OP_COMPOSITE_CONSTRUCT and x[2] == m.ins[k][4])
            cons[3], cons[4] = cons[4], cons[3]   # the components swapped: no longer c + offset / size
            with self.assertRaisesRegex(ValueError, 'no longer c [+] offset / size'):
                spv.rect_coords(m)

    def test_fetch_only_untouched(self):
        with tempfile.TemporaryDirectory() as d:
            d = Path(d)
            (d / 'f.spvasm').write_text(ASM_FETCH_ONLY)
            subprocess.run(['spirv-as', '--target-env', 'vulkan1.3', str(d / 'f.spvasm'), '-o', str(d / 'f.spv')], check=True)
            raw = (d / 'f.spv').read_bytes()
            m = spv.Module(raw)
            self.assertEqual(spv.rect_coords(m), 0)
            self.assertEqual(m.data(), raw)

    def test_host_c_rect_mask(self):
        gfx = HERE.parents[0]
        with tempfile.TemporaryDirectory() as d:
            exe = Path(d) / 't_vk_rectcoord'
            subprocess.run([
                'clang', '-O1', '-Wall', '-Werror',
                f'-I{gfx / "vk_android"}', f'-I{gfx / "nvn"}',
                '-o', str(exe),
                str(HERE / 't_vk_rectcoord.c'),
                str(gfx / 'vk_android' / 'vka_bind.c'),
            ], check=True)
            r = subprocess.run([str(exe)], capture_output=True, text=True, check=True)
            self.assertIn('t_vk_rectcoord: ok', r.stdout)


if __name__ == '__main__':
    unittest.main()
