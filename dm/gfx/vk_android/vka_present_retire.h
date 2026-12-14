// Swapchain semaphore and fence retirement state machine (vka_present.c): pure C so dm/gfx/tests/t_vka_present_retire.c
// can verify multi-queue (V.pq != V.q) drain and VK_EXT_swapchain_maintenance1 present-fence ordering on Linux/macOS without Vulkan headers.
#ifndef VKA_PRESENT_RETIRE_H
#define VKA_PRESENT_RETIRE_H
#include <stdint.h>
#include <string.h>

enum { VKPR_MAXIMG = 8 };

typedef struct {
    int maint1;
    int has_distinct_pq;
    int pq_pending;
    int needs_recreate;
    uint64_t timeout_ns;
    uint8_t fence_armed[VKPR_MAXIMG];
    uint8_t sem_pending[VKPR_MAXIMG];
} vkpr_state;

typedef struct {
    void (*wait_q)(void *ctx);
    void (*lock_pq)(void *ctx);
    void (*wait_pq)(void *ctx);
    void (*unlock_pq)(void *ctx);
    void (*wait_fence)(void *ctx, uint32_t img, uint64_t timeout_ns);
    void (*reset_fence)(void *ctx, uint32_t img);
    void (*destroy_sem)(void *ctx, uint32_t img);
    void (*destroy_view)(void *ctx, uint32_t img);
    void (*destroy_fence)(void *ctx, uint32_t img);
    void (*destroy_swapchain)(void *ctx);
    void (*destroy_surface)(void *ctx);
} vkpr_ops;

static inline void vkpr_reset(vkpr_state *s, int maint1, int has_distinct_pq, uint64_t timeout_ns) {
    if (!s) return;
    memset(s, 0, sizeof *s);
    s->maint1 = maint1 != 0;
    s->has_distinct_pq = has_distinct_pq != 0;
    s->timeout_ns = timeout_ns;
}

static inline void vkpr_drain_queues(vkpr_state *s, const vkpr_ops *ops, void *ctx) {
    if (!s) return;
    if (ops && ops->wait_q) ops->wait_q(ctx);
    if (s->has_distinct_pq && ops) {
        if (ops->lock_pq) ops->lock_pq(ctx);
        if (ops->wait_pq) ops->wait_pq(ctx);
        if (ops->unlock_pq) ops->unlock_pq(ctx);
    }
    s->pq_pending = 0;
}

static inline int vkpr_before_present_slot(vkpr_state *s, uint32_t img, const vkpr_ops *ops, void *ctx) {
    if (!s || img >= VKPR_MAXIMG) return 0;
    if (s->maint1 && s->fence_armed[img]) {
        if (ops && ops->wait_fence) ops->wait_fence(ctx, img, s->timeout_ns);
        if (ops && ops->reset_fence) ops->reset_fence(ctx, img);
        s->fence_armed[img] = 0;
    }
    return s->maint1 != 0;
}

static inline void vkpr_after_submit(vkpr_state *s, uint32_t img, int submit_ok) {
    if (!s || img >= VKPR_MAXIMG) return;
    if (submit_ok) s->sem_pending[img] = 1;
}

static inline void vkpr_after_present(vkpr_state *s, uint32_t img, int fence_armed, int out_of_date) {
    if (!s || img >= VKPR_MAXIMG) return;
    if (s->has_distinct_pq) s->pq_pending = 1;
    if (s->maint1 && fence_armed) s->fence_armed[img] = 1;
    if (out_of_date) s->needs_recreate = 1;
}

static inline void vkpr_retire_swapchain(vkpr_state *s, uint32_t nimg, int destroy_swap, int destroy_surface,
                                         const vkpr_ops *ops, void *ctx) {
    if (!s) return;
    vkpr_drain_queues(s, ops, ctx);
    uint32_t n = nimg > VKPR_MAXIMG ? VKPR_MAXIMG : nimg;
    if (s->maint1) {
        for (uint32_t i = 0; i < n; i++) {
            if (s->fence_armed[i]) {
                if (ops && ops->wait_fence) ops->wait_fence(ctx, i, s->timeout_ns);
                if (ops && ops->reset_fence) ops->reset_fence(ctx, i);
                s->fence_armed[i] = 0;
            }
        }
    }
    for (uint32_t i = 0; i < n; i++) {
        if (ops && ops->destroy_sem) ops->destroy_sem(ctx, i);
        if (ops && ops->destroy_view) ops->destroy_view(ctx, i);
        s->sem_pending[i] = 0;
        if (ops && ops->destroy_fence) ops->destroy_fence(ctx, i);
    }
    if (destroy_swap && ops && ops->destroy_swapchain) ops->destroy_swapchain(ctx);
    if (destroy_surface && ops && ops->destroy_surface) ops->destroy_surface(ctx);
    s->needs_recreate = 0;
}
#endif
