// Shared CPU affinity / DM_VK_AFF_ALL and SM8750 2+6 topology helpers for nxlaunch.c, vka_dev.c, and vka_worker.c.
#ifndef VKA_AFF_H
#define VKA_AFF_H
#include <errno.h>
#include <sched.h>
#include <stdlib.h>
#include <unistd.h>

#define VKA_SM8750_TOPO_DEFAULT 1

static inline unsigned vka_aff_parse_mask(const char *s) {
    if (!s || !*s) return 0;
    long v = atoi(s);
    return v > 0 ? (unsigned)v : 0u;
}

static inline unsigned vka_aff_all_env_mask(void) {
    return vka_aff_parse_mask(getenv("DM_VK_AFF_ALL"));
}

static inline int vka_aff_mask_to_cpuset(unsigned mask, cpu_set_t *cs) {
    CPU_ZERO(cs);
    int n = 0;
    for (int c = 0; c < 32 && c < CPU_SETSIZE; c++) {
        if ((mask >> c) & 1u) {
            CPU_SET(c, cs);
            n++;
        }
    }
    return n;
}

static inline int vka_aff_apply_mask(pid_t tid, unsigned mask) {
    cpu_set_t cs;
    if (!vka_aff_mask_to_cpuset(mask, &cs)) return 0;
    return sched_setaffinity(tid, sizeof cs, &cs);
}
#endif
