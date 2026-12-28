#!/usr/bin/env python3
# Synthetic image-array indices from pushed addresses and a constant buffer.
import os, re, subprocess, sys, tempfile
VK = os.path.join(os.path.dirname(os.path.abspath(__file__)), '..', 'vk_android')

ASM = '''
OpCapability Shader
%glsl = OpExtInstImport "GLSL.std.450"
OpMemoryModel Logical GLSL450
OpEntryPoint GLCompute %main "main"
OpExecutionMode %main LocalSize 1 1 1
OpDecorate %bank DescriptorSet 0
OpDecorate %bank Binding 1
OpDecorate %c1 DescriptorSet 0
OpDecorate %c1 Binding 4
OpDecorate %buf DescriptorSet 0
OpDecorate %buf Binding 7
OpDecorate %img DescriptorSet 0
OpDecorate %img Binding 8
OpDecorate %block Block
OpDecorate %sblock Block
OpMemberDecorate %sblock 0 Offset 0
OpDecorate %words ArrayStride 4
OpMemberDecorate %block 0 Offset 0
OpDecorate %rows ArrayStride 16
%void = OpTypeVoid
%fn = OpTypeFunction %void
%int = OpTypeInt 32 1
%uint = OpTypeInt 32 0
%float = OpTypeFloat 32
%i0 = OpConstant %int 0
%i2 = OpConstant %int 2
%im16 = OpConstant %int -16
%im64 = OpConstant %int -64
%mask = OpConstant %int 1048575
%u2 = OpConstant %uint 2
%u31 = OpConstant %uint 31
%u32 = OpConstant %uint 32
%v4 = OpTypeVector %float 4
%rows = OpTypeArray %v4 %u32
%block = OpTypeStruct %rows
%words = OpTypeArray %uint %u32
%sblock = OpTypeStruct %words
%image = OpTypeImage %float 2D 0 0 0 2 Rgba8
%images = OpTypeArray %image %u32
%pblock = OpTypePointer Uniform %block
%psblock = OpTypePointer StorageBuffer %sblock
%pimages = OpTypePointer UniformConstant %images
%pimage = OpTypePointer UniformConstant %image
%pf = OpTypePointer Uniform %float
%pu = OpTypePointer StorageBuffer %uint
%bank = OpVariable %pblock Uniform
%c1 = OpVariable %pblock Uniform
%buf = OpVariable %psblock StorageBuffer
%img = OpVariable %pimages UniformConstant
%main = OpFunction %void None %fn
%l = OpLabel
%a0 = OpAccessChain %pf %bank %i0 %i2 %i2
%a1 = OpLoad %float %a0
%a = OpBitcast %int %a1
%k0 = OpAccessChain %pf %c1 %i0 %i0 %i0
%k1 = OpLoad %float %k0
%k = OpBitcast %int %k1
%s1 = OpIAdd %int %a %k
%s2 = OpIAdd %int %s1 %im16
%base = OpBitwiseAnd %int %a %im64
%d = OpISub %int %s2 %base
%sh = OpShiftRightLogical %int %d %u2
%e = OpAccessChain %pu %buf %i0 %sh
%h = OpLoad %uint %e
%m0 = OpBitwiseAnd %uint %h %mask
%m = OpExtInst %uint %glsl UMin %m0 %u31
%pi = OpAccessChain %pimage %img %m
%x = OpLoad %image %pi
SECOND
OpReturn
OpFunctionEnd
'''

# a second handle 16 bytes further on, (first in encounter order: byte 16, then byte 0)
SECOND = '''%s3 = OpIAdd %int %s2 %im16
%d2 = OpISub %int %s3 %base
%sh2 = OpShiftRightLogical %int %d2 %u2
%e2 = OpAccessChain %pu %buf %i0 %sh2
%h2 = OpLoad %uint %e2
%m02 = OpBitwiseAnd %uint %h2 %mask
%m2 = OpExtInst %uint %glsl UMin %m02 %u31
%pi2 = OpAccessChain %pimage %img %m2
%x2 = OpLoad %image %pi2
'''

DRIVER = '''
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include "vka_spvpatch.h"
int main(int argc, char **argv) {   /* module c1word c1size c1binding (c1size -1: no constants) */
    static uint32_t w[4096]; FILE *f = fopen(argv[1], "rb"); size_t nw = fread(w, 4, 4096, f); fclose(f);
    uint32_t k[4] = { (uint32_t)strtoul(argv[2], 0, 0), 0, 0, 0 }; int size = atoi(argv[3]);
    vka_spv_c1 c1 = { (unsigned)atoi(argv[4]), (const uint8_t *)k, size < 0 ? 0 : (size_t)size }; unsigned off = 0;
    if (argc > 5) {   /* two handles: print offset:element pairs and write the rewritten module */
        unsigned offs[5], els[5]; int nh = vka_spv_uniform_images(w, nw, 8, 1, 7, 10, 64, 32, 0, size < 0 ? 0 : &c1, offs, els, 5);
        if (argc == 7) {
            if (nh != 2) return 2;
            size_t words = 0; char err[200] = {0};
            unsigned elem = 1u << els[0];
            uint32_t *out = vka_spv_img_elem_retype(w, nw, 8, argv[6][0] == 'u' ? elem : 0,
                argv[6][0] == 's' ? elem : 0, &words, err, sizeof err);
            if (!out) { fprintf(stderr, "%s", err); return 3; }
            f = fopen(argv[5], "wb"); fwrite(out, 4, words, f); fclose(f); free(out); return 0;
        }
        for (int i = 0; i < nh; i++) printf("%u:%u ", offs[i], els[i]);
        printf("\\n"); f = fopen(argv[5], "wb"); fwrite(w, 4, nw, f); fclose(f); return 0; }
    int ok = vka_spv_uniform_image(w, nw, 8, 1, 7, 10, 64, 32, 0, size < 0 ? 0 : &c1, &off);
    if (ok) printf("%u\\n", off); else printf("no\\n");
    return 0; }
'''

def main():
    with tempfile.TemporaryDirectory() as t:
        p = lambda n: os.path.join(t, n)
        open(p('m.spvasm'), 'w').write(ASM.replace('SECOND\n', ''))
        subprocess.run(['spirv-as', '--target-env', 'vulkan1.1', p('m.spvasm'), '-o', p('m.spv')], check=True)
        open(p('d.c'), 'w').write(DRIVER)
        subprocess.run([os.environ.get('CC', 'cc'), '-I', VK, p('d.c'), os.path.join(VK, 'vka_spvpatch.c'), '-o', p('d')], check=True)
        cases = [('c1 0x10: handle at byte 0', '0x10', 16, 4, '0'), ('c1 0x20: handle at byte 16', '0x20', 16, 4, '16'),
                 ('no constants given', '0x10', -1, 4, 'no'), ('constants at another binding', '0x10', 16, 3, 'no'),
                 ('constant past the bytes', '0x10', 0, 4, 'no'), ('offset not a word multiple', '0x12', 16, 4, 'no'),
                 ('offset below zero', '0x0', 16, 4, 'no')]
        bad = 0
        def check(name, got, want):
            nonlocal bad
            print('PASS' if got == want else 'FAIL', name, '' if got == want else f'(got {got}, want {want})')
            bad += got != want
        def run(*a): return subprocess.run([p('d'), *a], capture_output=True, text=True, check=True).stdout.strip()
        def build(name, text):
            open(p(name + '.spvasm'), 'w').write(text)
            subprocess.run(['spirv-as', '--target-env', 'vulkan1.1', p(name + '.spvasm'), '-o', p(name + '.spv')], check=True)
            return p(name + '.spv')
        one = ASM.replace('SECOND\n', '')
        check('member 0 not at byte 0', run(build('o', one.replace('OpMemberDecorate %block 0 Offset 0', 'OpMemberDecorate %block 0 Offset 16')), '0x10', '16', '4'), 'no')
        check('array stride not 16', run(build('s', one.replace('ArrayStride 16', 'ArrayStride 32')), '0x10', '16', '4'), 'no')
        pairs = run(build('two', ASM.replace('SECOND\n', SECOND)), '0x20', '16', '4', p('out.spv')).split()
        check('two handles: offsets in encounter order', [x.split(':')[0] for x in pairs], ['16', '0'])
        el = dict(x.split(':') for x in pairs)
        check('two handles: distinct elements', len(set(el.values())), 2)
        subprocess.run(['spirv-val', '--target-env', 'vulkan1.1', p('out.spv')], check=True)
        dis = subprocess.run(['spirv-dis', '--raw-id', p('out.spv')], capture_output=True, text=True, check=True).stdout
        consts = dict(re.findall(r'(%\d+) = OpConstant %\d+ (\d+)', dis))
        chains = [consts.get(x) for x in re.findall(r'OpAccessChain %\d+ %\d+ (%\d+)$', dis, re.M) if x in consts]
        check('rewritten accesses use their own elements, in order', chains, [el.get('16'), el.get('0')])
        # The first image uses integer texels and the second retains its float type.
        mixed = ASM.replace('SECOND\n', SECOND).replace('2 Rgba8', '2 Unknown')
        mixed = mixed.replace('OpCapability Shader', 'OpCapability Shader\nOpCapability StorageImageReadWithoutFormat\nOpCapability StorageImageWriteWithoutFormat')
        mixed = mixed.replace('%v4 =', '%xy = OpTypeVector %int 2\n%zero = OpConstantComposite %xy %i0 %i0\n%v4 =')
        mixed = mixed.replace('OpReturn', '%v = OpImageRead %v4 %x %zero\nOpImageWrite %x %zero %v\nOpImageWrite %x2 %zero %v\nOpReturn')
        module = build('mixed', mixed)
        def validate(path):
            subprocess.run(['spirv-val', '--target-env', 'vulkan1.1', path], check=True)
        validate(module)
        for mode, scalar in [('u', 'uint'), ('s', 'int')]:
            run(module, '0x20', '16', '4', p('mixed-out.spv'), mode)
            validate(p('mixed-out.spv'))
            text = subprocess.check_output(['spirv-dis', p('mixed-out.spv')], text=True)
            check('mixed ' + scalar, 'OpTypeImage %' + scalar + ' 2D' in text and 'OpTypeImage %float 2D' in text, True)
            check('both writes preserved', text.count('OpImageWrite'), 2)
        for name, word, size, binding, want in cases:
            check(name, run(p('m.spv'), word, str(size), str(binding)), want)
        print('failures:', bad)
        return 1 if bad else 0

if __name__ == '__main__':
    sys.exit(main())
