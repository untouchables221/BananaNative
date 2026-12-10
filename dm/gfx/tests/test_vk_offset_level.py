"""A register offset lowered into the coordinate (vk_android_spv.py lower_sample_offsets) with the game's own gradients, checked on a GPU: a pixel shader samples a 64x64
texture with mipmaps (each texel holding its level, x and y; nearest filtering, clamp to edge, interior texels) with textureGradOffset, gradients of a quarter of the
texture a pixel (level 4) and a one-texel offset on odd pixels (GL_EXT_texture_offset_non_const). The lowered module is checked with spirv-val, translated to MSL with
spirv-cross and drawn on this Mac's GPU into a 16x16 target. The divisor is level 0's size: under a sampler whose maximum LOD is 0 the sample reads level 0, and every
pixel must read its texel plus the offset there (a divisor from the gradients' level, 4, moved it 16 texels); without the clamp the same gradients sample level 4, where
the offset moves 1/16 of a texel (the limit, as on android). Only these two cases: they show the reported case, not other levels or trilinear filtering."""
from pathlib import Path
import math
import shutil
import struct
import subprocess
import sys
import tempfile
import unittest

HERE = Path(__file__).resolve().parent
TOOLS = HERE.parents[0] / 'tools'
SPIRV_CROSS = TOOLS / 'spirv_cross_bin' / 'spirv-cross'
sys.path.insert(0, str(TOOLS))
import vk_android_spv as spv  # noqa: E402

SHADER = '''#version 450
#extension GL_EXT_texture_offset_non_const : require
layout(set = 0, binding = 0) uniform sampler2D t;
layout(location = 0) out vec4 o;
void main() {
    ivec2 off = ivec2((int(gl_FragCoord.x) & 1) * 3, -(int(gl_FragCoord.y) & 1) * 2);
    vec2 uv = (gl_FragCoord.xy + 0.125) * %s / %s.0;
    o = %s;
}
'''

VERTEX = '''#include <metal_stdlib>
using namespace metal;
vertex float4 vmain(uint vid [[vertex_id]]) { float2 p = float2((vid << 1) & 2, vid & 2); return float4(p * 2.0 - 1.0, 0.0, 1.0); }
'''

RUNNER = r'''#import <Metal/Metal.h>
#include <float.h>
#include <stdio.h>
#include <stdlib.h>
int main(int argc, char **argv) {
    @autoreleasepool {
        id<MTLDevice> dev = MTLCreateSystemDefaultDevice();
        if (!dev) { printf("no Metal device"); return 2; }
        NSError *e = nil;
        id<MTLLibrary> lib = [dev newLibraryWithURL:[NSURL fileURLWithPath:@(argv[1])] error:&e];
        if (!lib) { printf("library: %s", e.description.UTF8String); return 1; }
        MTLRenderPipelineDescriptor *pd = [MTLRenderPipelineDescriptor new];
        pd.vertexFunction = [lib newFunctionWithName:@"vmain"]; pd.fragmentFunction = [lib newFunctionWithName:@"frag"];
        pd.colorAttachments[0].pixelFormat = MTLPixelFormatRGBA32Float;
        id<MTLRenderPipelineState> ps = [dev newRenderPipelineStateWithDescriptor:pd error:&e];
        if (!ps) { printf("pipeline: %s", e.description.UTF8String); return 1; }
        int size = argc > 3 ? atoi(argv[3]) : 32;   // the texture's width and height (64 at most)
        MTLTextureDescriptor *sd = [MTLTextureDescriptor texture2DDescriptorWithPixelFormat:MTLPixelFormatRGBA32Float width:size height:size mipmapped:YES];
        sd.usage = MTLTextureUsageShaderRead; sd.storageMode = MTLStorageModeShared;
        id<MTLTexture> src = [dev newTextureWithDescriptor:sd];
        static float lv[64 * 64 * 4];
        for (int l = 0, n = size; n >= 1; l++, n >>= 1) {   // each texel: its level, x, y
            for (int y = 0; y < n; y++) for (int x = 0; x < n; x++) { float *p = lv + (y * n + x) * 4; p[0] = l; p[1] = x; p[2] = y; p[3] = 1; }
            [src replaceRegion:MTLRegionMake2D(0, 0, n, n) mipmapLevel:l withBytes:lv bytesPerRow:n * 16];
        }
        MTLSamplerDescriptor *smd = [MTLSamplerDescriptor new];
        smd.minFilter = smd.magFilter = MTLSamplerMinMagFilterNearest; smd.mipFilter = MTLSamplerMipFilterNearest;
        smd.sAddressMode = smd.tAddressMode = MTLSamplerAddressModeClampToEdge; smd.lodMinClamp = atof(argv[2]);
        smd.lodMaxClamp = argc > 4 ? atof(argv[4]) : FLT_MAX;
        id<MTLSamplerState> sm = [dev newSamplerStateWithDescriptor:smd];
        MTLTextureDescriptor *td = [MTLTextureDescriptor texture2DDescriptorWithPixelFormat:MTLPixelFormatRGBA32Float width:16 height:16 mipmapped:NO];
        td.usage = MTLTextureUsageRenderTarget; td.storageMode = MTLStorageModeShared;
        id<MTLTexture> rt = [dev newTextureWithDescriptor:td];
        MTLRenderPassDescriptor *rp = [MTLRenderPassDescriptor new];
        rp.colorAttachments[0].texture = rt; rp.colorAttachments[0].loadAction = MTLLoadActionClear; rp.colorAttachments[0].storeAction = MTLStoreActionStore;
        id<MTLCommandQueue> q = [dev newCommandQueue]; id<MTLCommandBuffer> cb = [q commandBuffer];
        id<MTLRenderCommandEncoder> en = [cb renderCommandEncoderWithDescriptor:rp];
        [en setRenderPipelineState:ps]; [en setFragmentTexture:src atIndex:0]; [en setFragmentSamplerState:sm atIndex:0];
        [en drawPrimitives:MTLPrimitiveTypeTriangle vertexStart:0 vertexCount:3]; [en endEncoding];
        [cb commit]; [cb waitUntilCompleted];
        if (cb.error) { printf("gpu: %s", cb.error.description.UTF8String); return 1; }
        static float px[16 * 16 * 4];
        [rt getBytes:px bytesPerRow:16 * 16 fromRegion:MTLRegionMake2D(0, 0, 16, 16) mipmapLevel:0];
        fwrite(px, 4, 16 * 16 * 4, stdout);
    }
    return 0;
}
'''


def expected(x, y, scale, level, shift=1.0, size=32, off=None):
    """Pixel (x, y) at a level: (level, texel x, texel y), the offset (SHADER's, or off(x, y)) times shift (1: Vulkan's)"""
    n = size >> level
    off = off(x, y) if off else ((x & 1) * 3, -(y & 1) * 2)
    t = [min(max(math.floor((p + 0.5 + 0.125) * scale / size * n + o * shift), 0), n - 1) for p, o in ((x, off[0]), (y, off[1]))]
    return (level, *t)


@unittest.skipUnless(shutil.which('glslangValidator') and shutil.which('spirv-val') and shutil.which('xcrun') and shutil.which('clang') and SPIRV_CROSS.exists(),
                     'needs glslang, SPIRV-Tools, Xcode and spirv-cross')
class OffsetLevelOnGpu(unittest.TestCase):
    def draw(self, d, scale, sample, min_lod, size=32, max_lod=None, shader=SHADER):
        (d / 's.frag').write_text(shader % (f'{scale:.1f}', size, sample))
        subprocess.run(['glslangValidator', '-V', '--target-env', 'vulkan1.1', str(d / 's.frag'), '-o', str(d / 's.spv')], check=True, capture_output=True)
        m = spv.Module((d / 's.spv').read_bytes())
        self.assertTrue(spv.lower_image_offsets(m))
        (d / 'r.spv').write_bytes(m.data())
        r = subprocess.run(['spirv-val', '--target-env', 'vulkan1.3', str(d / 'r.spv')], capture_output=True, text=True)
        self.assertEqual(r.returncode, 0, r.stdout + r.stderr)
        subprocess.run([str(SPIRV_CROSS), str(d / 'r.spv'), '--msl', '--msl-version', '20300', '--rename-entry-point', 'main', 'frag', 'frag',
                        '--output', str(d / 'f.metal')], check=True)
        (d / 'v.metal').write_text(VERTEX)
        for n in ('f', 'v'): subprocess.run(['xcrun', '-sdk', 'macosx', 'metal', '-c', '-O1', str(d / f'{n}.metal'), '-o', str(d / f'{n}.air')], check=True)
        subprocess.run(['xcrun', '-sdk', 'macosx', 'metallib', str(d / 'f.air'), str(d / 'v.air'), '-o', str(d / 's.metallib')], check=True)
        if not (d / 'run').exists():
            (d / 'run.m').write_text(RUNNER)
            subprocess.run(['clang', '-fobjc-arc', '-O1', str(d / 'run.m'), '-framework', 'Metal', '-framework', 'Foundation', '-o', str(d / 'run')], check=True)
        r = subprocess.run([str(d / 'run'), str(d / 's.metallib'), str(min_lod), str(size)] + ([str(max_lod)] if max_lod is not None else []), capture_output=True)
        if r.returncode == 2: self.skipTest(r.stdout.decode().strip())
        self.assertEqual(r.returncode, 0, r.stdout[:300])
        return struct.unpack(f'<{16 * 16 * 4}f', r.stdout)

    def check(self, d, scale, sample, min_lod, level, shift=1.0, size=32, max_lod=None, shader=SHADER, off=None):
        px = self.draw(d, scale, sample, min_lod, size, max_lod, shader)
        got = lambda x, y: tuple(px[(y * 16 + x) * 4:(y * 16 + x) * 4 + 3])
        want = lambda x, y: expected(x, y, scale, level, shift, size, off)
        bad = [(x, y, got(x, y), want(x, y)) for y in range(16) for x in range(16) if got(x, y) != want(x, y)]
        self.assertEqual(bad[:4], [], f'{len(bad)} of 256 pixels differ')

    def test_grad_under_a_sampler_clamped_to_level_zero(self):
        """The game's own gradients that select level 4 of a 64x64 texture (16 texels a pixel) under a sampler whose maximum LOD is 0: the sample reads level 0, and a
        one-texel offset must move one texel there. The divisor is level 0's size; the gradients' level (4) made it 16 texels"""
        with tempfile.TemporaryDirectory() as d:
            self.check(Path(d), 2, 'textureGradOffset(t, uv, vec2(0.25, 0.0), vec2(0.0, 0.25), off)', 0, 0, size=64, max_lod=0.0, shader=GRAD_SHADER, off=GRAD_OFF)

    def test_grad_level_above_zero(self):
        """The limit, as it is: where the sampler does not clamp, those gradients sample level 4 (4x4), and the level-0 divisor moves it 1/16 of the one texel asked (the
        shader cannot read the sampler's LOD clamps, so it cannot tell this case from the one above)"""
        with tempfile.TemporaryDirectory() as d:
            self.check(Path(d), 2, 'textureGradOffset(t, uv, vec2(0.25, 0.0), vec2(0.0, 0.25), off)', 0, 4, shift=1 / 16, size=64, shader=GRAD_SHADER, off=GRAD_OFF)


# A one-texel offset on odd pixels: the case of a sampler clamped to level 0 under gradients of a higher level
GRAD_SHADER = SHADER.replace('ivec2 off = ivec2((int(gl_FragCoord.x) & 1) * 3, -(int(gl_FragCoord.y) & 1) * 2);', 'ivec2 off = ivec2(int(gl_FragCoord.x) & 1, int(gl_FragCoord.y) & 1);')
GRAD_OFF = lambda x, y: (x & 1, y & 1)


if __name__ == '__main__':
    unittest.main()
