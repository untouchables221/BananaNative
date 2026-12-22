"""Exercise the per-stage walk_all binding cache and make_images readiness cache in vka_draw.c / vka_tbuf.c."""
from pathlib import Path
import subprocess
import tempfile
import unittest


class WalkCache(unittest.TestCase):
    def test_stage_inactive_and_tbuf_write_invalidate_caches(self):
        gfx = Path(__file__).resolve().parents[2] / "gfx/vk_android"
        draw = (gfx / "vka_draw.c").read_text()
        tbuf = (gfx / "vka_tbuf.c").read_text()
        tex = (gfx / "vka_tex.c").read_text()
        walk_block = draw[draw.index("static struct {\n    int n[VKA_NSTAGE]"):draw.index("// A graphics stage's float textures")]
        masks_block = draw[draw.index("static void tex_masks("):draw.index("// Writes set 0 from the walk")]
        make_block = draw[draw.index("static int make_images("):draw.index("// The draw writes memory:")]
        cs_block = draw[draw.index("static VkPipeline cs_pipe("):draw.index("// ---------- FSR 1")]
        tbuf_block = tbuf[tbuf.index("typedef struct { uint64_t addr, bytes"):tbuf.index("static void destroy_img(")]
        treg_block = tex[tex.index("static void treg(int id,"):tex.index("int vka_tex_id_is_buffer(")]
        tgen_block = tex[tex.index("uint32_t vka_tex_gen_fast("):tex.index("int vka_tex_id_in_pass_rec(")]
        tpend_block = tex[tex.index("int vka_tex_id_pending(int id)"):tex.index("static VkSampler samp_id(")]
        with tempfile.TemporaryDirectory() as tmp:
            exe = Path(tmp) / "walk_cache"
            subprocess.run(["cc", "-std=gnu11", "-pthread", "-x", "c", "-", "-o", exe],
                           input=PRELUDE + treg_block + tgen_block + tpend_block + tbuf_block + walk_block + masks_block + make_block + cs_block + CASES, text=True, check=True)
            subprocess.run([exe], check=True)


PRELUDE = """
#include <assert.h>
#include <pthread.h>
#include <stdatomic.h>
#include <stdint.h>
#include <stddef.h>
#include <stdlib.h>
#include <string.h>

enum { VKA_NSTAGE = 8, NIMG = 16, TREG_GPU = 1 << 20, DMSH_VK_STAGE_BINDINGS = 64, DMSH_VK_MOD_BASE = 0, NVN_TEXTURE_TARGET_BUFFER = 8 };
enum {
    DMSH_VK_KIND_UBO = 0,
    DMSH_VK_KIND_SBUF_UBO = 1,
    DMSH_VK_KIND_TEX_UBO = 2,
    DMSH_VK_KIND_TBUF_UBO = 3,
    DMSH_VK_KIND_IMG_UBO = 4,
    DMSH_VK_KIND_SAMP_UBO = 5,
    DMSH_VK_KIND_TEX_C2A = 6,
};
enum { DMSH_VK_BF_RW = 1 };
enum { DMSH_VK_DIM_UINT = 0x40, DMSH_VK_DIM_SINT = 0x80 };
enum { VKA_R_NULL = 0, VKA_R_TEX = 1, VKA_R_IMG = 2, VKA_R_TBUF = 3, VKA_R_GMEM_LOG = 4, VKA_R_GMEM_MAP = 5 };
enum {
    VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER = 1,
    VK_DESCRIPTOR_TYPE_SAMPLED_IMAGE = 2,
    VK_DESCRIPTOR_TYPE_STORAGE_IMAGE = 3,
    VK_DESCRIPTOR_TYPE_UNIFORM_TEXEL_BUFFER = 4,
    VK_DESCRIPTOR_TYPE_STORAGE_TEXEL_BUFFER = 5,
};

typedef void *VkCommandBuffer;
typedef void *VkImage;
typedef void *VkDeviceMemory;
typedef void *VkImageView;
typedef void *VkPipeline;
#define VK_NULL_HANDLE NULL
#define VKA_ENV(k, d) (d)
#define VRED_ONCE(...) do {} while (0)
typedef struct { int dummy; } vka_layout;
typedef struct { int mod, a, b, c, d, e; uint64_t um, sm, f, g; } vka_texmod_key;

typedef struct { int target; } tex_desc_t;
typedef struct { uint64_t serial; const void *pool; tex_desc_t d; } tex_t;
typedef struct { int set_target, target; } view_t;
typedef struct { tex_t t; int has_v; view_t v; uint8_t img; uint64_t pgen; } treg_ent;

static pthread_mutex_t g_tmu = PTHREAD_MUTEX_INITIALIZER;
static treg_ent g_treg_slots[256];
static int g_gpu_end;
static int *g_tdirty, g_ntd, g_tdcap;
static uint8_t *g_tdflag;
static uint64_t g_tex_writes;
static _Atomic uint32_t g_tgen = 1, g_treg_gen = 1, *g_tver;
static _Atomic uint8_t *g_tisbuf;
static _Atomic int g_any_tbuf;
static uint64_t g_mapped_serial = 100;

static treg_ent *treg_add(int id) { return (id > 0 && id < 256) ? &g_treg_slots[id] : NULL; }
static const treg_ent *treg_lookup(int id) { static const treg_ent z; return (id > 0 && id < 256) ? &g_treg_slots[id] : &z; }
static uint64_t nvn_pool_live(const void *pool, void *a, void *b) { (void)pool; (void)a; (void)b; return 1; }
static void dirty(int **list, int *n, int *cap, uint8_t **flag, int nslots, int id) { (void)list; (void)n; (void)cap; (void)flag; (void)nslots; (void)id; }
static int map_get(uint64_t serial) { return serial && serial == g_mapped_serial; }
int vka_tex_id_pending(int id);

typedef struct { uint8_t kind, skind; } fake_bind;
typedef struct { unsigned bind_count; } fake_entry;
typedef struct { uint32_t ssbo_align; } fake_lib_h;
typedef struct { const fake_lib_h *h; } fake_lib;
typedef struct {
    const fake_entry *e;
    const fake_bind *b;
    const fake_lib *lib;
    uint8_t reads_ubo;
} vka_shader;
typedef struct { int tex_base, samp_base; } fake_binds;
typedef struct {
    fake_binds b;
    uint64_t s_ubo[VKA_NSTAGE], s_ssbo[VKA_NSTAGE], s_tex[VKA_NSTAGE];
} vka_dstate;
typedef struct {
    uint8_t kind, what, flags;
    int tid;
    uint32_t desc, dim, binding, elem;
} vka_res;

static pthread_mutex_t g_mu = PTHREAD_MUTEX_INITIALIZER;
static struct { uint32_t sb_align; } V = { 16 };
static VkCommandBuffer g_cb = (VkCommandBuffer)(uintptr_t)1;
static int g_prof, g_tex_retype = 1;
static uint64_t g_ps[8];
static uint8_t g_wk_cls_ok[VKA_NSTAGE];
static uint64_t g_fake_frame = 1;
static inline uint64_t cntvct(void) { return 0; }
static uint64_t vka_frame(void) { return g_fake_frame; }
static int rd_cb(void *u, uint64_t a, void *o, size_t n) { (void)u; (void)a; (void)o; (void)n; return 0; }
static int vka_tex_id_3d_mismatch(int tid, uint32_t dim) { (void)tid; (void)dim; return 0; }
static int tex_pending_calls;
static int vka_tex_id_pending_rec(int tid, uint8_t dim) { (void)dim; tex_pending_calls++; return vka_tex_id_pending(tid); }
static int vka_tex_id_storage_pending(int tid) { (void)tid; return 0; }
static int wbf_view_of_binding(int storage, uint8_t flags, uint8_t rw) { (void)storage; (void)flags; (void)rw; return 0; }
static VkImageView vka_tex_id_view(int tid, VkCommandBuffer cb, uint8_t dim, int stg, void *lay) { (void)tid; (void)cb; (void)dim; (void)stg; (void)lay; return NULL; }

static int walk_calls, tbuf_pending_calls, tbuf_refresh_calls, cs_retyped_calls, cs_base_calls;
static int vka_pso_wait, g_tid42_class;
static int vka_tex_id_class_rec(int tid) { return tid == 99 ? 1 : (tid == 42 ? g_tid42_class : 0); }
static int vka_shader_tex_range(const vka_shader *s) { (void)s; return 0; }
static void *vka_shader_tex_module(const vka_shader *s, const vka_texmod_key *tk) { (void)s; (void)tk; return (void *)(uintptr_t)1; }
static VkPipeline vka_cs_pipeline_img(vka_shader *cs, const vka_layout *lay, uint64_t um, uint64_t sm) {
    (void)cs; (void)lay;
    if (um == (1ull << 3) && sm == 0) { cs_retyped_calls++; return (VkPipeline)(uintptr_t)0x2000; }
    return NULL;
}
static VkPipeline vka_cs_pipeline_frame(vka_shader *cs, const vka_layout *lay) {
    (void)cs; (void)lay; cs_base_calls++; return (VkPipeline)(uintptr_t)0x1000;
}
static int vka_tbuf_pending(int id, uint8_t dim);
static void vka_tbuf_refresh(int id, uint8_t dim, VkCommandBuffer cb);

static int vka_walk(const fake_binds *b, int st, const fake_entry *e, const fake_bind *bd,
                    uint32_t sa, uint32_t va, int (*rd)(void *, uint64_t, void *, size_t), void *u,
                    vka_res *out, int cap, int *pool, char *why, size_t wn) {
    (void)b; (void)st; (void)e; (void)bd; (void)sa; (void)va; (void)rd; (void)u; (void)cap; (void)why; (void)wn;
    walk_calls++;
    if (st == 5) {
        out[0] = (vka_res){ .kind = DMSH_VK_KIND_UBO, .what = VKA_R_IMG, .flags = DMSH_VK_BF_RW, .tid = 99, .desc = VK_DESCRIPTOR_TYPE_STORAGE_IMAGE, .dim = 0, .binding = 3, .elem = 0 };
        *pool = 0;
        return 1;
    }
    out[0] = (vka_res){ .kind = DMSH_VK_KIND_UBO, .what = VKA_R_TEX, .flags = DMSH_VK_BF_RW, .tid = 42, .desc = VK_DESCRIPTOR_TYPE_SAMPLED_IMAGE };
    *pool = 1;
    return 1;
}
"""

CASES = """
static int vka_tbuf_pending(int id, uint8_t dim) {
    (void)dim;
    tbuf_pending_calls++;
    if (id != 42 || atomic_load(&g_ni) == 0) return 0;
    return g_i[0].copied_frame != g_fake_frame || g_i[0].dirty;
}
static void vka_tbuf_refresh(int id, uint8_t dim, VkCommandBuffer cb) {
    (void)dim; (void)cb;
    if (id == 42 && atomic_load(&g_ni) > 0) {
        g_i[0].copied_frame = g_fake_frame;
        g_i[0].dirty = 0;
        tbuf_refresh_calls++;
    }
}

int main(void) {
    fake_lib_h lh = { 16 };
    fake_lib lib = { &lh };
    fake_bind b_direct = { DMSH_VK_KIND_UBO, DMSH_VK_KIND_UBO };
    fake_entry e1 = { 1 };
    vka_shader sh_a = { &e1, &b_direct, &lib, 0 };

    fake_bind b_ubo = { DMSH_VK_KIND_TEX_UBO, DMSH_VK_KIND_UBO };
    vka_shader sh_ubo = { &e1, &b_ubo, &lib, 0 };

    vka_dstate d;
    memset(&d, 0, sizeof d);
    d.s_ubo[1] = 10; d.s_ssbo[1] = 20; d.s_tex[1] = 30;
    d.b.tex_base = 1; d.b.samp_base = 2;

    vka_shader *sh[VKA_NSTAGE] = {0};

    /* 1. Active stage caches bindings on first walk and hits cache on repeat draw. */
    sh[1] = &sh_a;
    walk_all(&d, sh);
    assert(walk_calls == 1);
    assert(g_wk.n[1] == 1 && g_wk.pool[1] == 1 && g_wk.has_rw[1] == 1 && g_wk.has_tex[1] == 1);
    g_wk.tex_ok[1] = 1; g_wk.cls_ok[1] = 1; g_wk_cls_ok[1] = 1;

    walk_all(&d, sh);
    assert(walk_calls == 1);
    assert(g_wk.n[1] == 1 && g_wk.tex_ok[1] == 1 && g_wk.cls_ok[1] == 1 && g_wk_cls_ok[1] == 1);

    /* 2. Active -> Inactive -> Active with unchanged stamps and pools must re-walk, not leave 0 bindings. */
    sh[1] = NULL;
    walk_all(&d, sh);
    assert(g_wk.n[1] == 0 && g_wk.pool[1] == 0 && g_wk.has_rw[1] == 0 && g_wk.has_tex[1] == 0);
    assert(g_wk.ck[1].sh == NULL && g_wk.tex_ok[1] == 0 && g_wk.cls_ok[1] == 0 && g_wk_cls_ok[1] == 0);

    sh[1] = &sh_a;
    walk_all(&d, sh);
    assert(walk_calls == 2);
    assert(g_wk.n[1] == 1 && g_wk.pool[1] == 1 && g_wk.has_rw[1] == 1 && g_wk.has_tex[1] == 1);

    /* 3. Buffer texture clean check -> overlapping GPU write -> next draw with unchanged bindings must refresh. */
    tex_t tex_ready = { .serial = 100, .d = { .target = 1 } };
    treg(42, &tex_ready, NULL, 0);
    assert(vka_tex_id_pending(42) == 0);
    g_i[0] = (timg){ .addr = 0x10000, .bytes = 0x1000, .copied_frame = g_fake_frame, .dirty = 0 };
    atomic_store(&g_ni, 1);

    assert(make_images(&d, sh, 1) == 0);
    assert(g_wk.tex_ok[1] == 1);
    int pending_after_first = tbuf_pending_calls;
    assert(pending_after_first == 1);

    /* Repeat draw with unchanged bindings hits tex_ok fast path (no vka_tbuf_pending call). */
    walk_all(&d, sh);
    assert(walk_calls == 2);
    assert(make_images(&d, sh, 1) == 0);
    assert(tbuf_pending_calls == pending_after_first);

    /* Non-overlapping GPU write keeps tex_ok valid. */
    vka_tbuf_wrote(0x20000, 0x100);
    assert(g_i[0].dirty == 0);
    assert(make_images(&d, sh, 1) == 0);
    assert(tbuf_pending_calls == pending_after_first);

    /* Overlapping GPU write dirties buffer image and invalidates make_images tex_ok despite unchanged walk cache & tgen. */
    vka_tbuf_wrote(0x10400, 0x80);
    assert(g_i[0].dirty == 1);
    walk_all(&d, sh);
    assert(walk_calls == 2); /* walk cache still hit! */
    assert(make_images(&d, sh, 1) == 1);
    assert(tbuf_pending_calls == pending_after_first + 1);
    assert(make_images(&d, sh, 0) == 1);
    assert(tbuf_refresh_calls == 1 && g_i[0].dirty == 0);
    assert(make_images(&d, sh, 1) == 0);

    /* 3b. Re-registering texture ID 42 via production treg() must invalidate make_images and tex_masks without flushing g_tgen. */
    uint64_t tu[5] = {0}, ts[5] = {0};
    tex_masks(sh, tu, ts);
    assert(g_wk.cls_ok[1] == 1 && g_wk_cls_ok[1] == 1 && tu[0] == 0);

    uint32_t tgen_before = vka_tex_gen_fast();
    tex_t tex_new = { .serial = 200, .d = { .target = 1 } };
    treg(42, &tex_new, NULL, 0);
    assert(atomic_load(&g_tver[42]) == 2);
    assert(vka_tex_gen_fast() == tgen_before); /* vmemo generation stays warm */
    assert(vka_tex_id_pending(42) == 1);
    walk_all(&d, sh);
    assert(walk_calls == 2); /* walk cache still hit! */
    assert(make_images(&d, sh, 1) == 1); /* cached dry check sees pending image */

    /* And if the re-registered texture ID 42 is now uint, tex_masks() must re-scan and detect it. */
    g_tid42_class = 1;
    memset(tu, 0, sizeof tu); memset(ts, 0, sizeof ts);
    tex_masks(sh, tu, ts);
    assert(tu[0] == 1ull && g_wk.cls_ok[1] == 0 && g_wk_cls_ok[1] == 0);
    g_tid42_class = 0;
    g_mapped_serial = 200;
    walk_all(&d, sh);
    assert(walk_calls == 3);
    assert(make_images(&d, sh, 1) == 0);

    /* Frame advance invalidates make_images ok_frame even without a GPU write. */
    g_fake_frame++;
    assert(make_images(&d, sh, 1) == 1);
    assert(make_images(&d, sh, 0) == 1);
    assert(tbuf_refresh_calls == 2);

    /* 4. Stamp change triggers re-walk; explicit invalidation clears cache. */
    d.s_tex[1] = 31;
    walk_all(&d, sh);
    assert(walk_calls == 4);
    walk_cache_invalidate();
    walk_all(&d, sh);
    assert(walk_calls == 5);

    /* 5. UBO-reading shader is never cached. */
    sh[1] = &sh_ubo;
    walk_all(&d, sh);
    walk_all(&d, sh);
    assert(walk_calls == 7);
    assert(g_wk.ck[1].sh == NULL);

    /* 6. Two consecutive identical compute dispatches requiring integer retyping must both pick the retyped pipeline. */
    vka_shader sh_cs = { &e1, &b_direct, &lib, 0 };
    vka_shader *cs_arr[VKA_NSTAGE] = {0};
    cs_arr[5] = &sh_cs;
    vka_layout lay = {0};
    walk_all(&d, cs_arr);
    assert(g_wk.r[5][0].dim == 0);
    VkPipeline p1 = cs_pipe(&sh_cs, &lay);
    assert(p1 == (VkPipeline)(uintptr_t)0x2000);
    assert((g_wk.r[5][0].dim & DMSH_VK_DIM_UINT) != 0);
    assert(g_wk.ck[5].sh == NULL);

    /* Second identical dispatch: walk_all must re-walk (restoring base dim=0) so cs_pipe again selects the retyped pipeline. */
    walk_all(&d, cs_arr);
    assert(g_wk.r[5][0].dim == 0);
    VkPipeline p2 = cs_pipe(&sh_cs, &lay);
    assert(p2 == (VkPipeline)(uintptr_t)0x2000);
    assert((g_wk.r[5][0].dim & DMSH_VK_DIM_UINT) != 0);
    assert(cs_retyped_calls == 2 && cs_base_calls == 0);
    return 0;
}
"""


if __name__ == "__main__":
    unittest.main()
