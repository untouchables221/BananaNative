// Unit tests for gscull BDA bounds calculations and saturating reservation guards (dm/gfx/vk_android/vka_gscull_bounds.h).
#include <stdint.h>
#include <stdio.h>
#include "../../gfx/vk_android/vka_gscull_bounds.h"

static int fails;
#define CHECK(c, ...) do { if (!(c)) { fails++; printf("FAIL %s:%d: ", __FILE__, __LINE__); printf(__VA_ARGS__); printf("\n"); } } while (0)

int main(void) {
    uint32_t max_off = 0, s1_max = 0;

    // 1. Aligned RGB32F vertex buffer: logical 12-byte vertex 0 at off=0, avail=12 -> max_off=0 (vidx=0 valid, vidx=1 invalid)
    CHECK(gscull_compute_vb_max_off(0, 12, 0, 1, 12, 12, &max_off) == 1 && max_off == 0, "aligned single vertex rgb32f");
    CHECK(gscull_vb_in_bounds(0, 12, max_off, 0) == 1, "vidx=0 accepted");
    CHECK(gscull_vb_in_bounds(0, 12, max_off, 1) == 0, "vidx=1 rejected");
    CHECK(gscull_vb_in_bounds(0, 12, max_off, -1) == 0, "negative vidx rejected");

    // 2. 64-bit multiplication overflow protection: uint32(0x40000000) * 16 wraps 32-bit to 0, must still reject
    CHECK(gscull_compute_vb_max_off(0, 16, 0, 1, 64, 64, &max_off) == 1 && max_off == 52, "rgb32f stride 16 in 64 bytes (got %u)", max_off);
    CHECK(gscull_vb_in_bounds(0, 16, max_off, 3) == 1, "vidx=3 at off=48 accepted");
    CHECK(gscull_vb_in_bounds(0, 16, max_off, 4) == 0, "vidx=4 at off=64 rejected");
    CHECK(gscull_vb_in_bounds(0, 16, max_off, 0x40000000) == 0, "32-bit wraparound vidx rejected via 64-bit math");

    // 3. Unaligned 2-byte vb_off on half3 vertex (vfmt=1, pos_bytes=6, word_reach=9 -> needs 12 mapped bytes for word at +4)
    CHECK(gscull_compute_vb_max_off(2, 6, 1, 1, 8, 12, &max_off) == 1 && max_off == 2, "unaligned rgb16f with trailing word mapped");
    CHECK(gscull_compute_vb_max_off(2, 6, 1, 1, 8, 8, &max_off) == 0, "reject unaligned rgb16f when U32RO w[wi+1] unmapped");

    // 4. Tightly backed s1 output with s1_sub=2: 6 indices require bytes [2..14) -> 16 valid word bytes
    CHECK(gscull_compute_s1_max_idx(2, 12, 16, &s1_max) == 1 && s1_max == 6, "s1_sub=2 6 indices in 16-byte word run");
    // If mapped word run only covers 6 bytes (4 whole-word bytes), reject (< 3 indices safely writable)
    CHECK(gscull_compute_s1_max_idx(0, 6, 6, &s1_max) == 0, "reject s1 when last CAS word falls past s1_valid_words");
    // Whole-triangle rounding: 8 indices (16 bytes, word-aligned) caps cleanly at 6 indices (2 triangles)
    CHECK(gscull_compute_s1_max_idx(0, 16, 16, &s1_max) == 1 && s1_max == 6, "round s1_max_idx down to whole triangles");

    // 5. Saturating counter reservation + write_u16 / out_pos bounds guard
    uint32_t ctr = 0;
    CHECK(gscull_reserve_step(&ctr, 6, 9) == 0 && ctr == 6, "first batch takes 6/9");
    CHECK(gscull_reserve_step(&ctr, 6, 9) == 6 && ctr == 9, "second batch saturates cleanly at 9/9 (1 tri allowed)");
    CHECK(gscull_reserve_step(&ctr, 6, 9) == 9 && ctr == 9, "saturated counter never advances");
    CHECK(gscull_s1_can_write(9, 6, 0) == 1, "rank 0 fits in [6..9)");
    CHECK(gscull_s1_can_write(9, 6, 1) == 0, "rank 1 past s1_max_idx blocked");
    CHECK(gscull_s1_can_write(9, 9, 0) == 0, "write at s0_base==s1_max_idx blocked");

    if (fails) return 1;
    printf("t_android_gscull_bounds: ok (all assertions passed)\n");
    return 0;
}
