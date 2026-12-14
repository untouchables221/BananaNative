#pragma once
#include <stdint.h>

// Exact BDA bounds calculation helpers shared by dm/gfx/vk_android/vka_draw.c and unit tests in dm/gfx/tests/t_vka_gscull_bounds.c.

static inline uint32_t gscull_pos_bytes(int vfmt) {
    return (vfmt == 0) ? 12u : (vfmt <= 5) ? 6u : 4u;
}

static inline uint32_t gscull_word_reach(uint32_t vb_off, uint32_t vb_stride, uint32_t pos_bytes) {
    int aligned4 = ((vb_off | vb_stride) & 3u) == 0u;
    return aligned4 ? ((pos_bytes + 3u) & ~3u) : (pos_bytes + 3u);
}

static inline int gscull_compute_vb_max_off(uint32_t vb_off, uint32_t vb_stride, int vfmt,
                                            int has_vbuf_sz, uint64_t vb_log_bytes, uint64_t vb_avail,
                                            uint32_t *out_max_off) {
    uint32_t pos_bytes = gscull_pos_bytes(vfmt);
    uint32_t word_reach = gscull_word_reach(vb_off, vb_stride, pos_bytes);
    uint64_t vb_min = (uint64_t)vb_off + (vb_stride > word_reach ? vb_stride : word_reach);
    uint64_t vb_words_bytes = vb_avail & ~3ull;
    if (vb_avail < vb_min || (has_vbuf_sz && vb_avail < vb_log_bytes)
        || vb_words_bytes < (uint64_t)vb_off + word_reach
        || (has_vbuf_sz && vb_log_bytes < (uint64_t)vb_off + pos_bytes)) {
        return 0;
    }
    uint64_t vb_max_off = vb_words_bytes - word_reach;
    if (has_vbuf_sz && (vb_log_bytes - pos_bytes) < vb_max_off) vb_max_off = vb_log_bytes - pos_bytes;
    *out_max_off = vb_max_off > UINT32_MAX ? UINT32_MAX : (uint32_t)vb_max_off;
    return 1;
}

static inline uint64_t gscull_ib_words_need(uint32_t ib_sub, uint64_t ib_need, uint64_t isz) {
    return (ib_need + ((isz > 1ull && (ib_sub & (isz - 1ull))) ? 4ull : 0ull) + 3ull) & ~3ull;
}

static inline int gscull_compute_s1_max_idx(uint32_t s1_sub, uint64_t s1_len, uint64_t s1_avail,
                                            uint32_t *out_max_idx) {
    uint64_t s1_valid_words = s1_avail & ~3ull;
    uint64_t s1_end = (uint64_t)s1_sub + s1_len;
    if (s1_avail < (uint64_t)s1_sub + s1_len) return 0;
    if (s1_valid_words < s1_end) s1_end = s1_valid_words;
    uint64_t s1_max_u64 = (s1_end > s1_sub) ? ((s1_end - s1_sub) / 2ull) : 0ull;
    s1_max_u64 = (s1_max_u64 / 3ull) * 3ull;
    if (s1_max_u64 > 0x3ffffffdu) s1_max_u64 = 0x3ffffffdu;
    if (s1_max_u64 < 3ull) return 0;
    *out_max_idx = (uint32_t)s1_max_u64;
    return 1;
}

// CPU mirrors of gscull.comp vb_in_bounds / reserve / s1 write guards for exhaustive unit testing.
static inline int gscull_vb_in_bounds(uint32_t vb_off, uint32_t vb_stride, uint32_t vb_max_byte_off, int32_t vidx) {
    if (vidx < 0) return 0;
    uint64_t off = (uint64_t)vb_off + (uint64_t)(uint32_t)vidx * (uint64_t)vb_stride;
    return off <= (uint64_t)vb_max_byte_off;
}

static inline uint32_t gscull_reserve_step(uint32_t *counter, uint32_t count, uint32_t limit) {
    uint32_t cur = *counter;
    uint32_t rem_tris = (cur < limit) ? ((limit - cur) / 3u) : 0u;
    uint32_t take = count < (rem_tris * 3u) ? count : (rem_tris * 3u);
    if (take == 0u) return limit;
    *counter = cur + take;
    return cur;
}

static inline int gscull_s1_can_write(uint32_t s1_max_idx, uint32_t s0_base, uint32_t rank) {
    return s1_max_idx >= 3u && s0_base < s1_max_idx && rank < (s1_max_idx - s0_base) / 3u;
}
