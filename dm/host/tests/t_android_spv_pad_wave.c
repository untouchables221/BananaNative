// Compute wave padding: preserve active invocation IDs, entry variables and phi predecessors. Optional spirv-val validation uses no game data.
#include "../../gfx/vk_android/vka_spvpatch.h"
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <unistd.h>

static int fails, have_val;
#define CHECK(c, ...) do { if (!(c)) { fails++; printf("FAIL %s:%d: ", __FILE__, __LINE__); printf(__VA_ARGS__); printf("\n"); } } while (0)
#define ADD(...) do { const uint32_t a[] = {__VA_ARGS__}; memcpy(w + n, a, sizeof a); n += sizeof a / sizeof *a; } while (0)
#define OP(op, len) ((uint32_t)(len) << 16 | (op))
enum { VARIABLES = 1, REUSE = 2, INDEX = 4, NO_LID = 8, BARRIER = 16, TWO_ENTRIES = 32, SIZE_ID = 64, NO_SIZE = 128,
       NO_INTERFACE = 256, NO_TYPES = 512, SIGNED_LID = 1024, PRIVATE_LID = 2048, NO_V3 = 4096, NO_P_V3 = 8192, TYPE_LINE = 16384 };

// %9 is main, %10 its entry block; %13 is loaded there and feeds a phi in %14. Debug locations separate the two Function variables.
static size_t fixture(uint32_t *w, uint32_t x, uint32_t y, uint32_t z, unsigned flags, uint32_t unsafe_builtin) {
    size_t n = 0;
    ADD(0x07230203, 0x00010300, 0, 32, 0);
    ADD(OP(17, 2), 1);                                         // Shader
    ADD(OP(14, 3), 0, 1);                                      // Logical GLSL450
    if (flags & INDEX) { ADD(OP(15, 7), 5, 9, 0x6e69616d, 0, 6, 20); }
    else if (flags & (NO_LID | NO_INTERFACE)) { ADD(OP(15, 5), 5, 9, 0x6e69616d, 0); }
    else { ADD(OP(15, 6), 5, 9, 0x6e69616d, 0, 6); }
    if (flags & TWO_ENTRIES) { ADD(OP(15, 6), 5, 21, 0x72656874, 0, 6); }
    if (!(flags & NO_SIZE)) { ADD(OP(flags & SIZE_ID ? 331 : 16, 6), 9, flags & SIZE_ID ? 38 : 17, x, y, z); }
    ADD(OP(7, 4), 8, 0x74736574, 0);                            // OpString "test"
    if (!(flags & NO_LID)) { ADD(OP(71, 4), 6, 11, 27); }
    if (flags & INDEX) { ADD(OP(71, 4), 20, 11, 29); }
    if (unsafe_builtin) { ADD(OP(71, 4), 20, 11, unsafe_builtin); }
    if (flags & TYPE_LINE) { ADD(OP(8, 4), 8, 1, 1); }
    ADD(OP(19, 2), 1);                                         // void
    ADD(OP(33, 3), 2, 1);                                      // function type
    if (!(flags & NO_TYPES)) {
        ADD(OP(21, 4), 3, 32, !!(flags & SIGNED_LID));           // uint (or conflicting int)
        if (!(flags & NO_V3)) { ADD(OP(23, 4), 4, 3, 3); }       // v3uint
        if (!(flags & (NO_V3 | NO_P_V3))) { ADD(OP(32, 4), 5, flags & PRIVATE_LID ? 6 : 1, 4); }
        ADD(OP(32, 4), 7, 7, 3);                               // Function uint pointer
    }
    if (flags & (REUSE | INDEX)) { ADD(OP(32, 4), 17, 1, 3); }
    if (flags & REUSE) {
        ADD(OP(20, 2), 16);
        ADD(OP(43, 4), 3, 18, 2);
        ADD(OP(43, 4), 3, 19, z);
    }
    if (!(flags & NO_LID)) { ADD(OP(59, 4), 5, 6, flags & PRIVATE_LID ? 6 : 1); }
    if (flags & INDEX) { ADD(OP(59, 4), 17, 20, 1); }
    ADD(OP(54, 5), 1, 9, 0, 2);
    ADD(OP(248, 2), 10);
    if (flags & VARIABLES) {
        ADD(OP(8, 4), 8, 1, 1);
        ADD(OP(59, 4), 7, 11, 7);
        ADD(OP(317, 1));
        ADD(OP(59, 4), 7, 12, 7);
        ADD(OP(8, 4), 8, 2, 1);
    }
    if (flags & BARRIER) { ADD(OP(224, 4), 18, 18, 18); }
    if (!(flags & (NO_LID | NO_INTERFACE))) { ADD(OP(61, 4), 4, 13, 6); }
    ADD(OP(249, 2), 14);
    ADD(OP(248, 2), 14);
    if (!(flags & (NO_LID | NO_INTERFACE))) { ADD(OP(245, 5), 4, 15, 13, 10); }
    ADD(OP(253, 1));
    ADD(OP(56, 1));
    return n;
}

static void validate(const uint32_t *w, size_t n) {
    if (!have_val) return;
    char path[128], cmd[256];
    snprintf(path, sizeof path, "/tmp/t_spv_pad_wave_%d.spv", (int)getpid());
    FILE *f = fopen(path, "wb"); CHECK(f != NULL, "create validator input"); if (!f) return;
    CHECK(fwrite(w, 4, n, f) == n, "write validator input"); fclose(f);
    snprintf(cmd, sizeof cmd, "spirv-val --target-env vulkan1.3 %s", path);
    CHECK(system(cmd) == 0, "spirv-val"); remove(path);
}

static void padded(uint32_t x, uint32_t y, uint32_t z, uint32_t min, uint32_t padded_z, unsigned flags, uint32_t version) {
    uint32_t w[256], saved[256]; size_t nw = fixture(w, x, y, z, flags, 0), on = 999;
    w[1] = version; memcpy(saved, w, nw * 4);
    char err[128] = "stale";
    validate(w, nw);
    uint32_t *out = vka_spv_cs_pad_wave(w, nw, min, &on, err, sizeof err);
    CHECK(out && !err[0], "%ux%ux%u padding: %s", x, y, z, err);
    CHECK(!memcmp(w, saved, nw * 4), "input is not modified");
    if (!out) return;
    CHECK(on > nw && out[3] > w[3], "word count and ID bound grow");
    uint32_t orig_constant = 0, compare_constant = 0, c_two = 0, cont = 0, phi_parent = 0, lid = 0, t_uint = 0, t_v3 = 0, p_v3 = 0;
    unsigned vars = 0, bools = 0, pointers = 0, constants = 0, guards = 0, builtins = 0, uints = 0, vectors = 0, v3ptrs = 0, inputs = 0;
    int function = 0, after_guard = 0;
    for (size_t i = 5; i < on; i += out[i] >> 16) {
        uint32_t op = out[i] & 0xffff;
        CHECK((out[i] >> 16) && (out[i] >> 16) <= on - i, "valid instruction length");
        if (!(out[i] >> 16)) break;
        if (op == 71 && out[i + 2] == 11 && out[i + 3] == 27) { lid = out[i + 1]; builtins++; CHECK(!t_uint, "BuiltIn annotation precedes types"); }
        if (op == 21 && out[i + 2] == 32 && !out[i + 3]) { t_uint = out[i + 1]; uints++; }
        if (op == 23 && out[i + 2] == t_uint && out[i + 3] == 3) { t_v3 = out[i + 1]; vectors++; }
        if (op == 32 && out[i + 2] == 1 && out[i + 3] == t_v3) { p_v3 = out[i + 1]; v3ptrs++; }
        if (op == 59 && out[i + 2] == lid) { inputs++; CHECK(!function && out[i + 1] == p_v3 && out[i + 3] == 1, "LocalInvocationId is a global Input v3uint"); }
        if (op == 16 && out[i + 2] == 17) CHECK(out[i + 3] == x && out[i + 4] == y && out[i + 5] == padded_z, "only Z is padded");
        if (op == 43) { constants++; if (out[i + 3] == z) orig_constant = out[i + 2]; if (out[i + 3] == 2) c_two = out[i + 2]; }
        if (op == 20) bools++;
        if (op == 32 && out[i + 2] == 1 && out[i + 3] == t_uint) pointers++;
        if (op == 54) function = 1;
        if (function && op == 59) { CHECK(!after_guard, "Function variable precedes guard"); vars++; }
        if (op == 65) {
            CHECK(vars == ((flags & VARIABLES) ? 2u : 0u), "guard follows all leading variables");
            CHECK(out[i + 3] == lid, "guard accesses LocalInvocationId"); after_guard = 1;
            CHECK(c_two && out[i + 4] == c_two, "guard reads the Z component");
        }
        if (op == 174) { compare_constant = out[i + 4]; guards++; }
        if (op == 247) cont = out[i + 1];
        if (op == 245) phi_parent = out[i + 4];
    }
    CHECK(guards == 1 && orig_constant && compare_constant == orig_constant, "Z >= original Z, including original Z=2");
    if (!(flags & (NO_LID | NO_INTERFACE))) CHECK(cont && cont == phi_parent && cont != 10, "phi predecessor follows the split entry block");
    CHECK(builtins == 1 && inputs == 1 && lid && uints == 1 && vectors == 1 && v3ptrs == 1, "one LocalInvocationId and no duplicate types");
    unsigned interfaces = 0;
    for (size_t i = 5; i < on; i += out[i] >> 16) if ((out[i] & 0xffff) == 15) {
        uint32_t len = out[i] >> 16;
        CHECK(len == ((flags & INDEX) ? 7u : 6u), "entry interface word count");
        for (size_t j = i + 5; j < i + len; j++) if (out[j] == lid) interfaces++;
    }
    CHECK(interfaces == 1, "LocalInvocationId listed once in entry interface");
    if (!(flags & NO_LID)) CHECK(lid == 6, "reuse existing LocalInvocationId");
    CHECK(bools == 1 && pointers == 1, "reuse existing scalar types");
    if (flags & REUSE) CHECK(constants == 2, "reuse existing constants");
    validate(out, on);
    size_t again_n; char again_err[128] = "stale";
    uint32_t *again = vka_spv_cs_pad_wave(out, on, min, &again_n, again_err, sizeof again_err);
    CHECK(!again && !again_err[0], "padding is idempotent");
    free(again); free(out);
}

static void skipped(unsigned flags, uint32_t builtin, uint32_t x, uint32_t y, uint32_t z, uint32_t min, int error) {
    uint32_t w[256], saved[256]; size_t nw = fixture(w, x, y, z, flags, builtin), on = 999;
    memcpy(saved, w, nw * 4);
    char err[128] = "stale";
    uint32_t *out = vka_spv_cs_pad_wave(w, nw, min, &on, err, sizeof err);
    CHECK(!out && !on && !!err[0] == error, "skip flags=%u builtin=%u: %s", flags, builtin, err); free(out);
    CHECK(!memcmp(w, saved, nw * 4), "skipped input is not modified");
}

int main(void) {
    have_val = system("spirv-val --version >/dev/null 2>&1") == 0;
    padded(8, 4, 1, 64, 2, VARIABLES, 0x00010300);
    padded(32, 1, 1, 64, 2, 0, 0x00010300);
    padded(16, 1, 1, 64, 4, REUSE, 0x00010400);
    padded(8, 4, 2, 128, 4, VARIABLES | REUSE, 0x00010400);
    padded(8, 4, 1, 64, 2, INDEX, 0x00010400);
    skipped(0, 0, 8, 8, 1, 64, 0);
    skipped(0, 0, 0, 4, 1, 64, 0);
    skipped(0, 0, 8, 4, 1, 0, 0);
    skipped(BARRIER, 0, 8, 4, 1, 64, 0);
    const uint32_t unsafe[] = {25, 28, 38, 40};
    for (size_t i = 0; i < sizeof unsafe / sizeof *unsafe; i++) skipped(0, unsafe[i], 8, 4, 1, 64, 0);
    const uint32_t versions[] = {0x00010300, 0x00010400, 0x00010500};
    for (size_t i = 0; i < sizeof versions / sizeof *versions; i++) {
        padded(32, 1, 1, 64, 2, NO_LID | NO_TYPES, versions[i]);
        padded(32, 1, 1, 64, 2, NO_LID | NO_V3, versions[i]);
        padded(32, 1, 1, 64, 2, NO_LID | NO_P_V3, versions[i]);
        padded(32, 1, 1, 64, 2, NO_LID, versions[i]);
        padded(32, 1, 1, 64, 2, NO_LID | TYPE_LINE, versions[i]);
        padded(32, 1, 1, 64, 2, NO_INTERFACE, versions[i]);
    }
    skipped(SIGNED_LID, 0, 32, 1, 1, 64, 1);
    skipped(PRIVATE_LID, 0, 32, 1, 1, 64, 1);
    skipped(TWO_ENTRIES, 0, 8, 4, 1, 64, 0);
    skipped(SIZE_ID, 0, 8, 4, 1, 64, 0);
    skipped(NO_SIZE, 0, 8, 4, 1, 64, 0);
    skipped(0, 0, 1, 1, 1, 128, 1);                           // Z limit
    skipped(0, 0, 512, 1, 1, 1025, 1);                       // invocation limit
    uint32_t bad[5] = {0}; size_t on; char err[128];
    uint32_t *out = vka_spv_cs_pad_wave(bad, 4, 64, &on, err, sizeof err);
    CHECK(!out && err[0], "short header"); free(out);
    out = vka_spv_cs_pad_wave(bad, 5, 64, &on, err, sizeof err);
    CHECK(!out && err[0], "bad magic"); free(out);
    uint32_t w[256]; size_t nw = fixture(w, 32, 1, 1, NO_LID | NO_TYPES, 0);
    w[3] = UINT32_MAX - 12;
    out = vka_spv_cs_pad_wave(w, nw, 64, &on, err, sizeof err);
    CHECK(!out && !on && strstr(err, "ID bound"), "synthesized IDs cannot overflow the bound"); free(out);
    printf("t_android_spv_pad_wave: %s (spirv-val %s)\n", fails ? "FAILED" : "ok", have_val ? "enabled" : "unavailable");
    return fails != 0;
}
