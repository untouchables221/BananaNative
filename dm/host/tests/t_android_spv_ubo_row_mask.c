// Constant buffer row masks (vka_spv_ubo_row_mask): in a lone Fragment entry point, the translator's shifted byte-offset row indices ((x >> 2) >> 2 and ((x >> 2) + 1) >> 2,
// 32-bit bit-casts aside) into a one-member Uniform Block struct's vec4 float32 power-of-two array are ANDed with length - 1, through a scalar OpAccessChain only. Other stages,
// other chains, other layouts and other row indices stay as they are, the mask constant is reused or added, and a second run changes nothing. Synthetic modules only;
// validated by spirv-val when it is on the PATH.
#include "../../gfx/vk_android/vka_spvpatch.h"
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <unistd.h>

static int fails, have_val;
#define CHECK(c, ...) do { if (!(c)) { fails++; printf("FAIL %s:%d: ", __FILE__, __LINE__); printf(__VA_ARGS__); printf("\n"); } } while (0)

// Flags: the row index type, the stage, the chain and the buffer's layout
enum { F_UINT = 1, F_REUSE = 2, F_VS = 4, F_CS = 8, F_INBOUNDS = 16, F_SIX = 32, F_UVEC4 = 64, F_FLOATARR = 128, F_MULTI0 = 256, F_MULTI1 = 512, F_BUFBLOCK = 1024,
       F_CASTS = 2048 };
// Row index forms: D is LDC's (x >> 2) >> 2, A the high word of LDC.64, ((x >> 2) + 1) >> 2 (the 1 on either side)
enum { R_NONE, R_D, R_A_RHS, R_A_LHS, R_IADD, R_LOAD, R_SINGLE, R_SHR4_OUT, R_SHR4_IN, R_A_PLUS2, R_CONST };
static int positive(int r) { return r == R_D || r == R_A_RHS || r == R_A_LHS; }

// A module built in sections (0 header, 1 decorations, 2 types, constants and globals, 3 the function), its ids handed out in order
typedef struct { uint32_t s[4][512]; size_t n[4]; uint32_t nid, kt[32], kv[32], kid[32]; int nk; } mod_t;
static void em(mod_t *m, int sec, uint32_t op, const uint32_t *a, size_t k) {
    m->s[sec][m->n[sec]++] = (uint32_t)(k + 1) << 16 | op;
    memcpy(m->s[sec] + m->n[sec], a, k * 4); m->n[sec] += k;
}
#define EM(sec, op, ...) do { const uint32_t a_[] = {__VA_ARGS__}; em(m, sec, op, a_, sizeof a_ / 4); } while (0)
static uint32_t K(mod_t *m, uint32_t ty, uint32_t v) {   // OpConstant ty v, one per (type, value)
    for (int i = 0; i < m->nk; i++) if (m->kt[i] == ty && m->kv[i] == v) return m->kid[i];
    uint32_t id = m->nid++; EM(2, 43, ty, id, v);
    m->kt[m->nk] = ty; m->kv[m->nk] = v; m->kid[m->nk++] = id; return id;
}
static uint32_t op2(mod_t *m, uint32_t op, uint32_t ty, uint32_t a, uint32_t b) { uint32_t r = m->nid++; EM(3, op, ty, r, a, b); return r; }
static uint32_t op1(mod_t *m, uint32_t op, uint32_t ty, uint32_t a) { uint32_t r = m->nid++; EM(3, op, ty, r, a); return r; }

static uint32_t g_ty, g_other, g_flags, g_rows[2];
static uint32_t cast(mod_t *m, uint32_t v) {   // with F_CASTS, the translator's round trip through the other signedness
    return g_flags & F_CASTS ? op1(m, 124, g_ty, op1(m, 124, g_other, v)) : v;
}
static uint32_t shr(mod_t *m, uint32_t v, uint32_t k) { return op2(m, 194, g_ty, v, K(m, g_ty, k)); }

// One Uniform buffer struct { T data[len]; } (T vec4, uvec4 or float; F_MULTI*: two members) at set 0 binding 0; x is read from it at a constant row, and each of the
// forms r1, r2 makes a row index from x for a chain of its own, which is loaded
static size_t fixture(uint32_t *w, uint32_t len, unsigned flags, int r1, int r2) {
    static mod_t M; mod_t *m = &M; memset(m, 0, sizeof *m); m->nid = 1; g_flags = flags; g_rows[0] = g_rows[1] = 0;
    uint32_t t_void = m->nid++, t_fn = m->nid++, t_u = m->nid++, t_i = m->nid++, t_f = m->nid++;
    g_ty = flags & F_UINT ? t_u : t_i; g_other = flags & F_UINT ? t_i : t_u;
    EM(2, 19, t_void); EM(2, 33, t_fn, t_void);
    EM(2, 21, t_u, 32, 0); EM(2, 21, t_i, 32, 1); EM(2, 22, t_f, 32);
    uint32_t sc = flags & F_UVEC4 ? t_u : t_f, el = sc;
    if (!(flags & F_FLOATARR)) { el = m->nid++; EM(2, 23, el, sc, 4); }
    uint32_t t_arr = m->nid++, c_len = K(m, t_u, len); EM(2, 28, t_arr, el, c_len);
    uint32_t t_st = m->nid++, multi = flags & (F_MULTI0 | F_MULTI1);
    if (multi) { EM(2, 30, t_st, t_arr, t_arr); } else { EM(2, 30, t_st, t_arr); }
    uint32_t p_st = m->nid++, var = m->nid++, p_sc = m->nid++, p_el = m->nid++, p_fn = m->nid++, main_ = m->nid++, label = m->nid++;
    EM(2, 32, p_st, 2, t_st); EM(2, 59, p_st, var, 2); EM(2, 32, p_sc, 2, sc); EM(2, 32, p_fn, 7, g_ty);
    if (el != sc) EM(2, 32, p_el, 2, el);
    if (flags & F_REUSE) K(m, g_ty, len - 1);
    // header and decorations
    EM(0, 17, 1);                                                          // Shader
    EM(0, 14, 0, 1);                                                       // Logical GLSL450
    EM(0, 15, flags & F_VS ? 0 : flags & F_CS ? 5 : 4, main_, 0x6e69616d, 0);   // Vertex / GLCompute / Fragment "main"
    if (flags & F_CS) EM(0, 16, main_, 17, 1, 1, 1);                       // LocalSize 1 1 1
    else if (!(flags & F_VS)) EM(0, 16, main_, 7);                         // OriginUpperLeft
    EM(1, 71, t_arr, 6, 16);                                               // ArrayStride 16
    EM(1, 72, t_st, 0, 35, 0);                                             // member 0 Offset 0
    if (multi) EM(1, 72, t_st, 1, 35, len * 16);                           // member 1 after it
    EM(1, 71, t_st, flags & F_BUFBLOCK ? 3 : 2);                           // BufferBlock / Block
    EM(1, 71, var, 34, 0); EM(1, 71, var, 33, 0);                          // DescriptorSet 0, Binding 0
    // the function
    EM(3, 54, t_void, main_, 0, t_fn); EM(3, 248, label);
    uint32_t fv = 0;
    if (r1 == R_LOAD || r2 == R_LOAD) { fv = m->nid++; EM(3, 59, p_fn, fv, 7); }
    uint32_t c0 = K(m, t_i, 0), mem = K(m, t_i, flags & F_MULTI1 ? 1 : 0), comp = K(m, t_i, 2), six = flags & (F_SIX | F_FLOATARR);
    uint32_t ch0 = m->nid++;
    if (flags & F_FLOATARR) { EM(3, 65, p_sc, ch0, var, c0, c0); } else { EM(3, 65, p_sc, ch0, var, c0, c0, c0); }
    uint32_t ld = op1(m, 61, sc, ch0), x = sc == t_f ? op1(m, flags & F_UINT ? 109 : 110, g_ty, ld) : sc == g_ty ? ld : op1(m, 124, g_ty, ld);
    for (int k = 0; k < 2; k++) {
        int r = k ? r2 : r1; uint32_t row = 0, s1;
        if (r == R_NONE) continue;
        switch (r) {
        case R_D: row = cast(m, shr(m, cast(m, shr(m, x, 2)), 2)); break;
        case R_A_RHS: case R_A_LHS: case R_A_PLUS2:
            s1 = cast(m, shr(m, x, 2));
            s1 = r == R_A_LHS ? op2(m, 128, g_ty, K(m, g_ty, 1), s1) : op2(m, 128, g_ty, s1, K(m, g_ty, r == R_A_PLUS2 ? 2 : 1));
            row = cast(m, shr(m, cast(m, s1), 2)); break;
        case R_IADD: row = op2(m, 128, g_ty, x, K(m, g_ty, 1)); break;
        case R_LOAD: EM(3, 62, fv, x); row = op1(m, 61, g_ty, fv); break;
        case R_SINGLE: row = cast(m, shr(m, x, 2)); break;
        case R_SHR4_OUT: row = cast(m, shr(m, cast(m, shr(m, x, 2)), 4)); break;
        case R_SHR4_IN: row = cast(m, shr(m, cast(m, shr(m, x, 4)), 2)); break;
        case R_CONST: row = K(m, g_ty, 3); break;
        }
        g_rows[k] = row;
        uint32_t ch = m->nid++, op = flags & F_INBOUNDS ? 66 : 65;
        if (six) { EM(3, op, flags & F_FLOATARR ? p_sc : p_el, ch, var, mem, row); op1(m, 61, flags & F_FLOATARR ? sc : el, ch); }
        else { EM(3, op, p_sc, ch, var, mem, row, comp); op1(m, 61, sc, ch); }
    }
    m->s[3][m->n[3]++] = 1u << 16 | 253;                                  // OpReturn
    m->s[3][m->n[3]++] = 1u << 16 | 56;                                   // OpFunctionEnd
    size_t n = 0;
    w[n++] = 0x07230203; w[n++] = 0x00010300; w[n++] = 0; w[n++] = m->nid; w[n++] = 0;
    for (int s = 0; s < 4; s++) { memcpy(w + n, m->s[s], m->n[s] * 4); n += m->n[s]; }
    return n;
}

static void validate(const uint32_t *w, size_t n) {
    if (!have_val) return;
    char path[128], cmd[256];
    snprintf(path, sizeof path, "/tmp/t_spv_ubo_row_mask_%d.spv", (int)getpid());
    FILE *f = fopen(path, "wb"); CHECK(f != NULL, "create validator input"); if (!f) return;
    CHECK(fwrite(w, 4, n, f) == n, "write validator input"); fclose(f);
    snprintf(cmd, sizeof cmd, "spirv-val --target-env vulkan1.1 %s", path);
    CHECK(system(cmd) == 0, "spirv-val"); remove(path);
}

// The id of an OpConstant ty v before the first function, or 0
static uint32_t find_const(const uint32_t *w, size_t n, uint32_t ty, uint32_t v) {
    for (size_t i = 5; i < n && (w[i] & 0xffff) != 54; i += w[i] >> 16) if (w[i] == (4u << 16 | 43) && w[i + 1] == ty && w[i + 3] == v) return w[i + 2];
    return 0;
}

static void masked(uint32_t len, unsigned flags, int r1, int r2) {
    uint32_t w[2048], saved[2048]; size_t nw = fixture(w, len, flags, r1, r2), on = 999;
    uint32_t ty = g_ty, bound = w[3], chains = positive(r1) + positive(r2), ands = 0, old_mask = find_const(w, nw, ty, len - 1), have = old_mask != 0;
    uint32_t exp_rows[2], nexp = 0;
    if (positive(r1)) exp_rows[nexp++] = g_rows[0];
    if (positive(r2)) exp_rows[nexp++] = g_rows[1];
    memcpy(saved, w, nw * 4);
    validate(w, nw);
    char err[128] = "stale";
    uint32_t *out = vka_spv_ubo_row_mask(w, nw, &on, err, sizeof err);
    CHECK(out && !err[0], "len %u flags %#x forms %d %d: %s", len, flags, r1, r2, err);
    CHECK(!memcmp(w, saved, nw * 4), "input is not modified");
    if (!out) return;
    CHECK(out[3] == bound + chains + !have, "ID bound %u", out[3]);
    CHECK(on == nw + 5 * chains + 4 * !have, "word count %zu", on);
    uint32_t mask_c = find_const(out, on, ty, len - 1);
    CHECK(mask_c && (!have || mask_c == old_mask), "mask constant %u (the module's own: %u)", mask_c, old_mask);
    for (size_t i = 5; i < on; i += out[i] >> 16) {
        uint32_t op = out[i] & 0xffff, l = out[i] >> 16;
        CHECK(l && l <= on - i, "valid instruction length"); if (!l || l > on - i) break;
        if (op == 43 && out[i + 1] == ty && out[i + 3] == len - 1) CHECK(out[i + 2] == mask_c, "one mask constant");
        if (op == 199) {
            const uint32_t *c = out + i + l;
            CHECK(ands < nexp && l == 5 && out[i + 1] == ty && out[i + 2] >= bound && out[i + 3] == exp_rows[ands] && out[i + 4] == mask_c, "row ANDed with the mask");
            CHECK(c[0] == (7u << 16 | 65) && c[5] == out[i + 2], "the AND feeds the next chain's row");
            ands++;
        }
    }
    CHECK(ands == chains, "%u of %u chains masked", ands, chains);
    validate(out, on);
    size_t again_n = 999; char again_err[128] = "stale";
    uint32_t *again = vka_spv_ubo_row_mask(out, on, &again_n, again_err, sizeof again_err);
    CHECK(!again && !again_err[0] && !again_n, "masking is idempotent: %s", again_err);
    free(again); free(out);
}

static void untouched(uint32_t len, unsigned flags, int r1, int r2) {
    uint32_t w[2048]; size_t nw = fixture(w, len, flags, r1, r2), on = 999;
    validate(w, nw);
    char err[128] = "stale";
    uint32_t *out = vka_spv_ubo_row_mask(w, nw, &on, err, sizeof err);
    CHECK(!out && !err[0] && !on, "len %u flags %#x forms %d %d untouched: %s", len, flags, r1, r2, err); free(out);
}

static void malformed(const uint32_t *w, size_t nw, int error, const char *what) {
    size_t on = 999; char err[128] = "stale";
    uint32_t *out = vka_spv_ubo_row_mask(w, nw, &on, err, sizeof err);
    CHECK(!out && !on && !!err[0] == error, "%s: %s", what, err); free(out);
}

int main(void) {
    have_val = system("spirv-val --version >/dev/null 2>&1") == 0;
    // Taken: LDC's D and LDC.64's A (1 on either side), int or uint rows, with the translator's bit-casts, the mask constant the module's own or new, two chains sharing it
    masked(4096, 0, R_D, R_NONE);
    masked(4096, 0, R_A_RHS, R_NONE);
    masked(4096, 0, R_A_LHS, R_NONE);
    masked(4096, F_CASTS, R_D, R_NONE);
    masked(4096, F_CASTS, R_A_RHS, R_NONE);
    masked(4096, F_CASTS | F_UINT, R_A_LHS, R_NONE);
    masked(4096, F_UINT, R_D, R_NONE);
    masked(4096, F_UINT | F_REUSE, R_A_RHS, R_NONE);
    masked(4096, F_REUSE | F_CASTS, R_D, R_A_RHS);
    masked(4096, F_CASTS, R_D, R_A_LHS);
    masked(4096, F_CASTS, R_D, R_IADD);
    masked(8, 0, R_D, R_NONE);
    masked(2, F_UINT, R_A_RHS, R_NONE);   // the mask 1 is the module's own constant 1
    // Not a lone pixel shader
    untouched(4096, F_VS, R_D, R_A_RHS);
    untouched(4096, F_CS, R_D, R_A_RHS);
    untouched(4096, F_VS | F_CASTS, R_D, R_NONE);
    // Not the translator's constant buffer chain
    untouched(4096, F_INBOUNDS, R_D, R_A_RHS);
    untouched(4096, F_SIX, R_D, R_A_RHS);
    untouched(4096, F_UVEC4, R_D, R_A_RHS);
    untouched(4096, F_FLOATARR, R_D, R_A_RHS);
    untouched(4096, F_MULTI0, R_D, R_A_RHS);
    untouched(4096, F_MULTI1, R_D, R_A_RHS);
    untouched(4096, F_BUFBLOCK, R_D, R_A_RHS);
    untouched(73, 0, R_D, R_A_RHS);
    untouched(73, F_UINT | F_CASTS, R_D, R_NONE);
    // Not a shifted byte-offset row
    untouched(4096, 0, R_IADD, R_LOAD);
    untouched(4096, F_CASTS, R_SINGLE, R_NONE);
    untouched(4096, F_CASTS, R_SHR4_OUT, R_SHR4_IN);
    untouched(4096, F_CASTS, R_A_PLUS2, R_NONE);
    untouched(4096, 0, R_CONST, R_NONE);
    untouched(4096, F_UINT, R_CONST, R_IADD);

    uint32_t w[2048], bad[5] = {0}; size_t nw = fixture(w, 4096, 0, R_D, R_NONE);
    malformed(bad, 4, 1, "short header");
    malformed(bad, 5, 1, "bad magic");
    malformed(w, nw - 3, 1, "truncated instruction");
    static uint32_t z[2048]; memcpy(z, w, nw * 4); z[5] = 0;
    malformed(z, nw, 1, "zero-length instruction");
    memcpy(z, w, nw * 4); z[3] = 0;
    malformed(z, nw, 1, "zero ID bound");
    memcpy(z, w, nw * 4); z[3] = 0xffffffffu;
    malformed(z, nw, 1, "huge ID bound");
    memcpy(z, w, nw * 4); z[3] = 8;   // the buffer variable and the chains past the bound: not followed
    malformed(z, nw, 0, "ids past the bound");
    printf("t_android_spv_ubo_row_mask: %s (spirv-val %s)\n", fails ? "FAILED" : "ok", have_val ? "enabled" : "unavailable");
    return fails != 0;
}
