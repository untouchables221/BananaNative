#include <assert.h>
#include <stdint.h>
#include <stdio.h>
#include <string.h>
#include "vka_bind.h"
#include "include/nvn.h"

static int mock_rect(int tid, uint32_t *w, uint32_t *h) {
    if (tid == 10) { *w = 1920; *h = 1080; return 1; }
    if (tid == 11) { *w = 640; *h = 360; return 1; }
    if (tid == 12) { *w = 128; *h = 128; return 1; }
    return 0;
}

// A submission part's scratch for the memo test: copies are handed out one after another and never reused within the part, as vka_scratch does
enum { ARENA = 16 };
static uint8_t g_arena[ARENA][VKA_SUPPORT_SIZE];
static int g_used;
static int arena_alloc(void *ctx, size_t n, uint8_t **bytes) {
    (void)ctx;
    if (g_used == ARENA || n > VKA_SUPPORT_SIZE) return -1;
    memset(g_arena[g_used], 0xAA, VKA_SUPPORT_SIZE);
    *bytes = g_arena[g_used];
    return g_used++;
}
static uint8_t g_shared[VKA_SUPPORT_SIZE];
// The bytes a dispatch reads from what vka_support_pick chose
static const uint8_t *bound(int slot) { assert(slot != VKA_SUPPORT_NOMEM); return slot == VKA_SUPPORT_SHARED ? g_shared : g_arena[slot]; }
static float word0_of(const uint8_t *b) { float f; memcpy(&f, b, 4); return f; }
static float scale_of(const uint8_t *b, int binding, int c) { float f; memcpy(&f, b + DMSH_VK_SUPPORT_RECT_OFF + binding * 8 + c * 4, 4); return f; }

int main(void) {
    uint8_t buf[VKA_SUPPORT_SIZE];
    memset(buf, 0xAA, sizeof buf);
    vka_support_fill(buf, sizeof buf);

    for (size_t i = DMSH_VK_SUPPORT_RECT_OFF; i < DMSH_VK_SUPPORT_RECT_OFF + DMSH_VK_STAGE_BINDINGS * 8; i++) {
        assert(buf[i] == 0);
    }

    vka_res r[4];
    memset(r, 0, sizeof r);
    r[0].what = VKA_R_TEX; r[0].tid = 10; r[0].binding = 4 * DMSH_VK_STAGE_BINDINGS + 3;
    r[1].what = VKA_R_TEX; r[1].tid = 20; r[1].binding = 4 * DMSH_VK_STAGE_BINDINGS + 5;
    r[2].what = VKA_R_TEX; r[2].tid = 11; r[2].binding = 4 * DMSH_VK_STAGE_BINDINGS + 35;
    r[3].what = VKA_R_IMG; r[3].tid = 12; r[3].binding = 4 * DMSH_VK_STAGE_BINDINGS + 7;

    float scales[DMSH_VK_STAGE_BINDINGS * 2];
    uint64_t mask = vka_support_rect_scales(r, 4, 4, mock_rect, scales);
    assert(mask == ((1ull << 3) | (1ull << 35)));
    assert(scales[3 * 2 + 0] == (1.0f / 1920.0f));
    assert(scales[3 * 2 + 1] == (1.0f / 1080.0f));
    assert(scales[5 * 2 + 0] == 0.0f && scales[5 * 2 + 1] == 0.0f);
    assert(scales[35 * 2 + 0] == (1.0f / 640.0f));
    assert(scales[35 * 2 + 1] == (1.0f / 360.0f));
    assert(scales[7 * 2 + 0] == 0.0f && scales[7 * 2 + 1] == 0.0f);

    vka_res none[1];
    memset(none, 0, sizeof none);
    none[0].what = VKA_R_TEX; none[0].tid = 20; none[0].binding = 4 * DMSH_VK_STAGE_BINDINGS + 5;
    assert(vka_support_rect_scales(none, 1, 4, mock_rect, scales) == 0);

    // A compute dispatch whose first-invocation stores the host recorded, and that also binds a RECTANGLE texture: one support buffer with both, word 0 the flag 1.0
    // (so the shader does not store again) and the binding's scales
    const float one = 1.0f, ref = 0.5f;
    uint32_t one_bits, ref_bits;
    memcpy(&one_bits, &one, 4); memcpy(&ref_bits, &ref, 4);
    vka_support_extra cs_rect, cs_plain, cs_flag, fs_rect, fs_alpha, plain;
    assert(vka_support_extra_of(&cs_rect, 0, 0, 1, r, 4, 4, mock_rect) == 1);
    assert(cs_rect.word0 == one_bits && cs_rect.rect_mask == mask);
    memset(buf, 0xAA, sizeof buf);
    vka_support_fill(buf, sizeof buf);
    vka_support_extra_write(buf, sizeof buf, &cs_rect);
    float w0, sx, sy, rs;
    memcpy(&w0, buf, 4);
    assert(w0 == 1.0f);
    memcpy(&sx, buf + DMSH_VK_SUPPORT_RECT_OFF + 3 * 8, 4); memcpy(&sy, buf + DMSH_VK_SUPPORT_RECT_OFF + 3 * 8 + 4, 4);
    assert(sx == 1.0f / 1920.0f && sy == 1.0f / 1080.0f);
    memcpy(&sx, buf + DMSH_VK_SUPPORT_RECT_OFF + 35 * 8, 4); memcpy(&sy, buf + DMSH_VK_SUPPORT_RECT_OFF + 35 * 8 + 4, 4);
    assert(sx == 1.0f / 640.0f && sy == 1.0f / 360.0f);
    memcpy(&sx, buf + DMSH_VK_SUPPORT_RECT_OFF + 5 * 8, 4);
    assert(sx == 0.0f);
    memcpy(&rs, buf + 192, 4);
    assert(rs == 1.0f);   // vka_support_fill's render scales stay
    // The same RECTANGLE bindings without recorded stores: no flag, and neither copy may stand for the other (DM_VK_DRV_MEMO)
    assert(vka_support_extra_of(&cs_plain, 0, 0, 0, r, 4, 4, mock_rect) == 1);
    assert(cs_plain.word0 == 0 && !vka_support_extra_same(&cs_plain, &cs_rect) && !vka_support_extra_same(&cs_rect, &cs_plain));
    // The flag alone (no RECTANGLE binding): word 0 set, the scales zero
    assert(vka_support_extra_of(&cs_flag, 0, 0, 1, none, 1, 4, mock_rect) == 1);
    assert(cs_flag.word0 == one_bits && cs_flag.rect_mask == 0 && !vka_support_extra_same(&cs_flag, &cs_rect));
    memset(buf, 0xAA, sizeof buf);
    vka_support_fill(buf, sizeof buf);
    vka_support_extra_write(buf, sizeof buf, &cs_flag);
    memcpy(&w0, buf, 4);
    assert(w0 == 1.0f && buf[DMSH_VK_SUPPORT_RECT_OFF + 3 * 8] == 0);
    // A pixel shader's alpha reference with and without RECTANGLE scales; neither part: the shared buffer
    assert(vka_support_extra_of(&fs_rect, 1, ref_bits, 0, r, 4, 4, mock_rect) == 1 && fs_rect.word0 == ref_bits && fs_rect.rect_mask == mask);
    assert(vka_support_extra_of(&fs_alpha, 1, ref_bits, 0, none, 1, 4, mock_rect) == 1 && !vka_support_extra_same(&fs_alpha, &fs_rect));
    assert(vka_support_extra_of(&plain, 0, 0, 0, none, 1, 4, mock_rect) == 0);
    // The memo over consecutive dispatches (stage_writes: vka_support_pick with DM_VK_DRV_MEMO). Every dispatch's bytes are read after the whole sequence, so a later
    // copy that overwrote an earlier one would show
    vka_support_fill(g_shared, sizeof g_shared);
    vka_res r2[1];
    memset(r2, 0, sizeof r2);
    r2[0].what = VKA_R_TEX; r2[0].tid = 11; r2[0].binding = 4 * DMSH_VK_STAGE_BINDINGS + 3;   // binding 3 now 640x360: one scale changed
    struct { int flag; const vka_res *r; int n; float w0; float sx; } seq[] = {
        {1, r, 4, 1.0f, 1.0f / 1920.0f},    // flag and scales
        {0, r, 4, 0.0f, 1.0f / 1920.0f},    // the same scales, word 0 toggled off
        {1, r, 4, 1.0f, 1.0f / 1920.0f},    // and on again
        {1, r, 4, 1.0f, 1.0f / 1920.0f},    // nothing changed: the memo's copy
        {1, r2, 1, 1.0f, 1.0f / 640.0f},    // word 0 kept, one scale changed
        {0, none, 1, 0.0f, 0.0f},           // neither: the shared buffer
        {1, r2, 1, 1.0f, 1.0f / 640.0f},    // the copy before the shared buffer again: still the memo's (the shared buffer is no copy)
    };
    enum { NSEQ = sizeof seq / sizeof seq[0] };
    int slot[NSEQ];
    for (int use_memo = 0; use_memo < 2; use_memo++) {
        vka_support_memo memo = {0};
        g_used = 0;
        for (int i = 0; i < NSEQ; i++) {
            vka_support_extra e;
            vka_support_extra_of(&e, 0, 0, seq[i].flag, seq[i].r, seq[i].n, 4, mock_rect);
            slot[i] = vka_support_pick(&memo, use_memo, &e, g_shared, VKA_SUPPORT_SIZE, arena_alloc, NULL);
        }
        for (int i = 0; i < NSEQ; i++) {
            const uint8_t *b = bound(slot[i]);
            assert(word0_of(b) == seq[i].w0);
            assert(scale_of(b, 3, 0) == seq[i].sx);
            assert(scale_of(b, 35, 0) == (seq[i].r == r ? 1.0f / 640.0f : 0.0f));
            float rs; memcpy(&rs, b + 192, 4);
            assert(rs == 1.0f);
        }
        assert(slot[5] == VKA_SUPPORT_SHARED);
        if (use_memo) {
            assert(slot[3] == slot[2] && slot[6] == slot[4]);   // the hits
            assert(slot[0] != slot[1] && slot[1] != slot[2] && slot[4] != slot[3] && g_used == 4);
        } else assert(g_used == 6);
        // A part's start forgets the memo (vka_draw_sub_begin): the same contents get a copy of the new part
        memo.valid = 0;
        vka_support_extra e;
        vka_support_extra_of(&e, 0, 0, 1, r2, 1, 4, mock_rect);
        int s = vka_support_pick(&memo, use_memo, &e, g_shared, VKA_SUPPORT_SIZE, arena_alloc, NULL);
        assert(s != slot[6] && word0_of(bound(s)) == 1.0f && scale_of(bound(s), 3, 0) == 1.0f / 640.0f);
    }
    // No memory: the dispatch cannot run, and the memo still names the last copy
    {
        vka_support_memo memo = {0};
        vka_support_extra e;
        g_used = 0;
        vka_support_extra_of(&e, 0, 0, 1, r, 4, 4, mock_rect);
        int s = vka_support_pick(&memo, 1, &e, g_shared, VKA_SUPPORT_SIZE, arena_alloc, NULL);
        g_used = ARENA;
        vka_support_extra_of(&e, 0, 0, 0, r, 4, 4, mock_rect);
        assert(vka_support_pick(&memo, 1, &e, g_shared, VKA_SUPPORT_SIZE, arena_alloc, NULL) == VKA_SUPPORT_NOMEM);
        assert(memo.valid && memo.slot == s && memo.ex.word0 != 0);
    }
    printf("t_vk_rectcoord: ok\n");
    return 0;
}
