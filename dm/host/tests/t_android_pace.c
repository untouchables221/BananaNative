// The pace line's parts (dm/gfx/vk_android/vka_pace.h): a present period as an interval in 60 Hz vsyncs, the intervals' shares of a window, percentiles of the GPU times
#include <math.h>
#include <stdio.h>
#include <string.h>
#include "../../gfx/vk_android/vka_pace.h"
#include "../../gfx/vk_android/vka_present_retire.h"

static int fails;
#define CHECK(c, ...) do { if (!(c)) { fails++; printf("FAIL %s:%d: ", __FILE__, __LINE__); printf(__VA_ARGS__); printf("\n"); } } while (0)

enum {
    EV_WAIT_Q = 1,
    EV_LOCK_PQ,
    EV_WAIT_PQ,
    EV_UNLOCK_PQ,
    EV_WAIT_FENCE,
    EV_RESET_FENCE,
    EV_DESTROY_SEM,
    EV_DESTROY_VIEW,
    EV_DESTROY_FENCE,
    EV_DESTROY_SWAPCHAIN,
    EV_DESTROY_SURFACE,
};

typedef struct {
    int op;
    uint32_t idx;
} ev_t;

typedef struct {
    ev_t ev[256];
    int n;
    int pq_locked;
    int q_idled;
    int pq_idled;
    uint8_t fence_wait[VKPR_MAXIMG];
    uint8_t fence_reset[VKPR_MAXIMG];
    uint8_t sem_live[VKPR_MAXIMG];
    uint8_t view_live[VKPR_MAXIMG];
    uint8_t fence_live[VKPR_MAXIMG];
    int swap_live;
    int surf_live;
    int bad_order;
} trace_t;

static void push_ev(trace_t *t, int op, uint32_t idx) {
    if (t->n < 256) t->ev[t->n++] = (ev_t){op, idx};
}

static void tr_wait_q(void *ctx) {
    trace_t *t = ctx;
    if (t->pq_locked) t->bad_order = 1;
    t->q_idled = 1;
    push_ev(t, EV_WAIT_Q, 0);
}
static void tr_lock_pq(void *ctx) { trace_t *t = ctx; t->pq_locked++; push_ev(t, EV_LOCK_PQ, 0); }
static void tr_wait_pq(void *ctx) {
    trace_t *t = ctx;
    if (!t->pq_locked) t->bad_order = 1;
    t->pq_idled = 1;
    push_ev(t, EV_WAIT_PQ, 0);
}
static void tr_unlock_pq(void *ctx) {
    trace_t *t = ctx;
    if (t->pq_locked <= 0) t->bad_order = 1;
    t->pq_locked--;
    push_ev(t, EV_UNLOCK_PQ, 0);
}
static void tr_wait_fence(void *ctx, uint32_t i, uint64_t ns) {
    trace_t *t = ctx; (void)ns;
    t->fence_wait[i]++;
    push_ev(t, EV_WAIT_FENCE, i);
}
static void tr_reset_fence(void *ctx, uint32_t i) {
    trace_t *t = ctx;
    t->fence_reset[i]++;
    push_ev(t, EV_RESET_FENCE, i);
}
static void tr_destroy_sem(void *ctx, uint32_t i) {
    trace_t *t = ctx;
    if (!t->q_idled || !t->pq_idled) t->bad_order = 1;
    if (t->pq_locked) t->bad_order = 1;
    t->sem_live[i] = 0;
    push_ev(t, EV_DESTROY_SEM, i);
}
static void tr_destroy_view(void *ctx, uint32_t i) {
    trace_t *t = ctx;
    t->view_live[i] = 0;
    push_ev(t, EV_DESTROY_VIEW, i);
}
static void tr_destroy_fence(void *ctx, uint32_t i) {
    trace_t *t = ctx;
    t->fence_live[i] = 0;
    push_ev(t, EV_DESTROY_FENCE, i);
}
static void tr_destroy_swapchain(void *ctx) {
    trace_t *t = ctx;
    for (uint32_t i = 0; i < VKPR_MAXIMG; i++) if (t->sem_live[i] || t->view_live[i] || t->fence_live[i]) t->bad_order = 1;
    t->swap_live = 0;
    push_ev(t, EV_DESTROY_SWAPCHAIN, 0);
}
static void tr_destroy_surface(void *ctx) {
    trace_t *t = ctx;
    if (t->swap_live) t->bad_order = 1;
    t->surf_live = 0;
    push_ev(t, EV_DESTROY_SURFACE, 0);
}

static const vkpr_ops g_ops = {
    .wait_q = tr_wait_q,
    .lock_pq = tr_lock_pq,
    .wait_pq = tr_wait_pq,
    .unlock_pq = tr_unlock_pq,
    .wait_fence = tr_wait_fence,
    .reset_fence = tr_reset_fence,
    .destroy_sem = tr_destroy_sem,
    .destroy_view = tr_destroy_view,
    .destroy_fence = tr_destroy_fence,
    .destroy_swapchain = tr_destroy_swapchain,
    .destroy_surface = tr_destroy_surface,
};

static int find_ev(const trace_t *t, int op, uint32_t idx, int start) {
    for (int i = start; i < t->n; i++) if (t->ev[i].op == op && t->ev[i].idx == idx) return i;
    return -1;
}

static void test_present_retire(void) {
    {
        trace_t tr = {0};
        for (int i = 0; i < 4; i++) tr.sem_live[i] = tr.view_live[i] = 1;
        tr.swap_live = 1; tr.surf_live = 1;

        vkpr_state st;
        vkpr_reset(&st, 0, 1, 100000000ull);
        vkpr_after_submit(&st, 0, 1);
        vkpr_after_present(&st, 0, 0, 0);
        vkpr_after_submit(&st, 1, 1);
        vkpr_after_present(&st, 1, 0, 1);
        CHECK(st.pq_pending == 1 && st.needs_recreate == 1, "OUT_OF_DATE recorded pending V.pq work");

        vkpr_retire_swapchain(&st, 4, 1, 0, &g_ops, &tr);
        CHECK(!tr.bad_order && tr.pq_locked == 0 && !tr.swap_live && tr.surf_live == 1,
              "multi-queue OUT_OF_DATE drained both queues cleanly (%d)", tr.bad_order);
        int i_wq = find_ev(&tr, EV_WAIT_Q, 0, 0);
        int i_lpq = find_ev(&tr, EV_LOCK_PQ, 0, 0);
        int i_wpq = find_ev(&tr, EV_WAIT_PQ, 0, 0);
        int i_upq = find_ev(&tr, EV_UNLOCK_PQ, 0, 0);
        int i_dsem = find_ev(&tr, EV_DESTROY_SEM, 0, 0);
        int i_dsw = find_ev(&tr, EV_DESTROY_SWAPCHAIN, 0, 0);
        CHECK(i_wq >= 0 && i_lpq > i_wq && i_wpq > i_lpq && i_upq > i_wpq && i_dsem > i_upq && i_dsw > i_dsem,
              "drain V.q -> lock pqmu -> wait V.pq -> unlock pqmu -> destroy g_sdone -> destroy swapchain");
    }
    {
        trace_t tr = {0};
        for (int i = 0; i < 4; i++) tr.sem_live[i] = tr.view_live[i] = tr.fence_live[i] = 1;
        tr.swap_live = 1; tr.surf_live = 1;

        vkpr_state st;
        vkpr_reset(&st, 1, 1, 100000000ull);
        CHECK(vkpr_before_present_slot(&st, 0, &g_ops, &tr) == 1, "first use of slot 0 has no prior armed fence");
        CHECK(tr.fence_wait[0] == 0, "no spurious wait before first use");
        vkpr_after_submit(&st, 0, 1);
        vkpr_after_present(&st, 0, 1, 0);
        vkpr_after_submit(&st, 1, 1);
        vkpr_after_present(&st, 1, 1, 0);

        vkpr_before_present_slot(&st, 0, &g_ops, &tr);
        CHECK(tr.fence_wait[0] == 1 && tr.fence_reset[0] == 1 && st.fence_armed[0] == 0,
              "slot 0 present fence waited and reset on reacquire");

        vkpr_after_submit(&st, 0, 1);
        vkpr_after_present(&st, 0, 1, 0);
        vkpr_after_submit(&st, 2, 1);
        vkpr_after_present(&st, 2, 1, 1);

        int before_retire = tr.n;
        vkpr_retire_swapchain(&st, 4, 1, 1, &g_ops, &tr);
        CHECK(!tr.bad_order && tr.pq_locked == 0 && !tr.swap_live && !tr.surf_live,
              "surface replacement drained V.q/V.pq/fences before destroying swapchain and surface");
        int i_wf0 = find_ev(&tr, EV_WAIT_FENCE, 0, before_retire);
        int i_wf1 = find_ev(&tr, EV_WAIT_FENCE, 1, before_retire);
        int i_wf2 = find_ev(&tr, EV_WAIT_FENCE, 2, before_retire);
        int i_wf3 = find_ev(&tr, EV_WAIT_FENCE, 3, before_retire);
        int i_ds0 = find_ev(&tr, EV_DESTROY_SEM, 0, before_retire);
        int i_dsf = find_ev(&tr, EV_DESTROY_SURFACE, 0, before_retire);
        CHECK(i_wf0 >= 0 && i_wf1 >= 0 && i_wf2 >= 0 && i_wf3 < 0,
              "only armed swapchain present fences (0,1,2) waited at retirement");
        CHECK(i_ds0 > i_wf2 && i_dsf > i_ds0, "semaphores destroyed after armed fence waits, surface destroyed last");
    }
    {
        trace_t tr = {0};
        for (int i = 0; i < 3; i++) tr.sem_live[i] = tr.view_live[i] = tr.fence_live[i] = 1;
        tr.swap_live = 1; tr.surf_live = 1;
        tr.pq_idled = 1;

        vkpr_state st;
        vkpr_reset(&st, 1, 0, 100000000ull);
        vkpr_after_submit(&st, 1, 1);
        vkpr_after_present(&st, 1, 1, 0);
        vkpr_retire_swapchain(&st, 3, 1, 1, &g_ops, &tr);
        CHECK(find_ev(&tr, EV_LOCK_PQ, 0, 0) < 0 && find_ev(&tr, EV_WAIT_PQ, 0, 0) < 0,
              "shared queue does not lock/wait distinct pq");
        CHECK(tr.fence_wait[1] == 1 && !tr.swap_live && !tr.surf_live && !tr.bad_order,
              "shared queue still waits armed maint1 fence before destroying semaphore/swapchain/surface");
    }
}

int main(void) {
    // intervals: 16.7 ms is 1, 33.3 ms 2, 50 ms 3; a period off the 60 Hz grid by a little rounds; none, too short or too long is 0
    CHECK(vkpace_interval(1 / 60.0) == 1 && vkpace_interval(2 / 60.0) == 2 && vkpace_interval(0.05) == 3, "1/2/3");
    CHECK(vkpace_interval(0.0172) == 1 && vkpace_interval(0.0345) == 2, "rounds to the nearest vsync");
    CHECK(vkpace_interval(0) == 0 && vkpace_interval(0.002) == 0 && vkpace_interval(0.2) == 0 && vkpace_interval(NAN) == 0, "none");
    CHECK(vkpace_interval(-0.05) == 0 && vkpace_interval(1e300) == 0 && vkpace_interval(INFINITY) == 0 && vkpace_interval(6.4 / 60) == 6 && vkpace_interval(6.6 / 60) == 0, "out of range");
    CHECK(vkpace_us(1e300) == 1000000000u && vkpace_us(INFINITY) == 1000000000u && vkpace_us(0.0004) == 0 && vkpace_us(16.6666) == 16667, "us clamp and rounding");

    // a window of 60 frames at 2 and 40 at 3 (DKB in the heavy area: the controller between 30 and 20 fps)
    static vkpace p; vkpace_reset(&p, 1, 100, 0, 0, 0);
    for (int i = 0; i < 60; i++) vkpace_frame(&p, 2 / 60.0);
    for (int i = 0; i < 40; i++) vkpace_frame(&p, 3 / 60.0);
    char b[96]; vkpace_intervals(&p, b, sizeof b);
    CHECK(!strcmp(b, "2 60 %, 3 40 %"), "intervals: '%s'", b);
    vkpace_frame(&p, 0.3); vkpace_intervals(&p, b, sizeof b);
    CHECK(strstr(b, "other 1 %") != NULL, "a period outside 1..6 counts as other: '%s'", b);
    char small[8]; vkpace_intervals(&p, small, sizeof small);
    CHECK(strlen(small) < sizeof small, "a short buffer stays terminated");
    vkpace_reset(&p, 2, 200, 0, 0, 0); vkpace_intervals(&p, b, sizeof b);
    CHECK(!strcmp(b, "none") && p.ng == 0 && p.t0 == 2 && p.f0 == 200, "reset: '%s'", b);

    // percentiles: GPU times 1..100 ms (in any order) give p50 51 and p90 91; a missing time (<= 0) is not counted; none gives -1
    for (int i = 100; i >= 1; i--) vkpace_gpu(&p, i, i % 2 ? 0 : 2.0 * i);
    vkpace_gpu(&p, -1, -1);
    CHECK(p.ng == 100 && p.ns == 50, "counted %d GPU times, %d spans", p.ng, p.ns);
    CHECK(fabs(vkpace_pct(p.gpu_us, p.ng, 50) - 51) < 1e-9 && fabs(vkpace_pct(p.gpu_us, p.ng, 90) - 91) < 1e-9, "p50 %.3f p90 %.3f", vkpace_pct(p.gpu_us, p.ng, 50), vkpace_pct(p.gpu_us, p.ng, 90));
    CHECK(fabs(vkpace_pct(p.gpu_us, p.ng, 100) - 100) < 1e-9, "p100 is the largest");
    CHECK(vkpace_pct(p.gpu_us, 0, 50) == -1, "none");
    // the threads' scheduling counters: schedstat's first two numbers, status's two switch counts (the voluntary line is not matched inside the nonvoluntary one)
    vkpace_thr a = {0}, z = {0};
    CHECK(vkpace_schedstat("123456789 2345678 901\n", &a) && a.run_ns == 123456789ull && a.wait_ns == 2345678ull, "schedstat %llu %llu", (unsigned long long)a.run_ns, (unsigned long long)a.wait_ns);
    CHECK(!vkpace_schedstat("", &z) && !vkpace_schedstat(NULL, &z) && !vkpace_schedstat("12", &z), "schedstat: not parsed");
    const char *st = "Name:\tvk-replay\nState:\tS (sleeping)\nvoluntary_ctxt_switches:\t4321\nnonvoluntary_ctxt_switches:\t87\n";
    CHECK(vkpace_status(st, &a) && a.vol == 4321 && a.invol == 87, "status %llu %llu", (unsigned long long)a.vol, (unsigned long long)a.invol);
    const char *rev = "Name:\tx\nnonvoluntary_ctxt_switches:\t5\nvoluntary_ctxt_switches:\t6\n";
    CHECK(vkpace_status(rev, &z) && z.vol == 6 && z.invol == 5, "status in another order %llu %llu", (unsigned long long)z.vol, (unsigned long long)z.invol);
    CHECK(!vkpace_status("Name:\tx\nnonvoluntary_ctxt_switches:\t5\n", &z) && !vkpace_status(NULL, &z), "status: not parsed");
    vkpace_thr b2 = {200, 50, 10, 3}, a2 = {100, 70, 4, 1}, d = vkpace_thr_delta(&a2, &b2);
    CHECK(d.run_ns == 100 && d.wait_ns == 0 && d.vol == 6 && d.invol == 2, "delta %llu %llu %llu %llu", (unsigned long long)d.run_ns, (unsigned long long)d.wait_ns, (unsigned long long)d.vol, (unsigned long long)d.invol);
    // the ring of times is bounded: more frames than VKP_N in one window keep the first VKP_N
    for (int i = 0; i < VKP_N + 50; i++) vkpace_gpu(&p, 10, 10);
    CHECK(p.ng == VKP_N && p.ns == VKP_N, "bounded: %d %d", p.ng, p.ns);

    // the ADPF reports' span share (vkpace_span_pct): off by default unless the session is the floor; DM_VK_ADPF_SPAN_ANY=1 with any floor but the KGSL one on a host-DCVS
    // kernel, where that switch is the floor itself; DM_VK_ADPF_SPAN wins, clamped
    CHECK(vkpace_span_pct(-1, 0, 1, 0, 0) == 0 && vkpace_span_pct(-1, 0, 1, 0, 1) == 0, "the KGSL or queue-hint floor alone: the old reports");
    CHECK(vkpace_span_pct(-1, 0, 1, 1, 0) == 100, "the session is the floor: the span");
    CHECK(vkpace_span_pct(-1, 1, 1, 0, 0) == 100 && vkpace_span_pct(-1, 1, 1, 1, 0) == 100, "DM_VK_ADPF_SPAN_ANY=1: the span with the queue hint, GMU-DCVS KGSL or ADPF floor");
    CHECK(vkpace_span_pct(-1, 1, 1, 0, 1) == 0, "DM_VK_ADPF_SPAN_ANY=1 with the KGSL floor on a host-DCVS kernel: the floor only, the old reports");
    CHECK(vkpace_span_pct(-1, 1, 0, 0, 0) == 0 && vkpace_span_pct(-1, 0, 0, 0, 0) == 0 && vkpace_span_pct(-1, 1, 0, 0, 1) == 0, "no floor (DM_VK_GPU_FLOOR=0): the old reports either way");
    CHECK(vkpace_span_pct(0, 1, 1, 1, 0) == 0 && vkpace_span_pct(60, 0, 0, 0, 0) == 60 && vkpace_span_pct(250, 0, 1, 0, 0) == 100, "DM_VK_ADPF_SPAN wins, clamped");
    CHECK(vkpace_span_pct(100, 1, 1, 0, 1) == 100 && vkpace_span_pct(100, 0, 1, 0, 1) == 100, "DM_VK_ADPF_SPAN=100 gives the span with the host-DCVS KGSL floor too");
    // Keep GPU clock up (DM_VK_ADPF_SPAN_ANY=1) on each floor, DM_VK_GPU_FLOOR and DM_VK_ADPF_SPAN unset (vkpace_floor_def, then vkpace_span_pct on that floor): the KGSL
    // constraint on a host-DCVS kernel is off by default and the switch turns it on, without the span reports; the queue hint and the GMU-DCVS KGSL floor are on either
    // way and the switch adds the span reports; the ADPF floor reports the span either way
    CHECK(vkpace_floor_def(1, 0) == 0 && vkpace_floor_def(1, 1) == 100, "host-DCVS KGSL: the governor by default, the floor with the switch");
    CHECK(vkpace_floor_def(0, 0) == 100 && vkpace_floor_def(0, 1) == 100, "the queue hint, the GMU-DCVS KGSL and the ADPF floors: 100 either way");
    for (int keep = 0; keep <= 1; keep++) {
        int on = vkpace_floor_def(1, keep) > 0;
        CHECK(on == keep && vkpace_span_pct(-1, keep, on, 0, 1) == 0, "host-DCVS KGSL, switch %d: floor %d, the present period's reports", keep, on);
        on = vkpace_floor_def(0, keep) > 0;
        CHECK(on && vkpace_span_pct(-1, keep, on, 0, 0) == (keep ? 100 : 0), "the queue hint or GMU-DCVS KGSL, switch %d: floor on, span %d", keep, vkpace_span_pct(-1, keep, on, 0, 0));
        CHECK(vkpace_span_pct(-1, keep, on, 1, 0) == 100, "the ADPF floor, switch %d: the span", keep);
    }

    test_present_retire();
    if (fails) { printf("t_android_pace: %d failed\n", fails); return 1; }
    printf("t_android_pace: ok\n");
    return 0;
}
