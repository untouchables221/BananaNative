// Resolve a complete, explicitly sized mesh range. A partial result is never published.
// A null destination checks the mapping and pending writes before allocating scratch.
#pragma once
#include <stdint.h>
#include <stddef.h>

typedef uint64_t (*vka_mesh_run_fn)(uint64_t, uint64_t, uint64_t *);
typedef int (*vka_mesh_read_fn)(uint64_t, uint64_t, void *);
static inline int vka_mesh_copy(uint64_t addr, uint64_t size, void *dst, uint64_t generation,
                                uint64_t (*current)(void), vka_mesh_run_fn run, vka_mesh_read_fn read_bytes) {
    if (!addr || !size || size > SIZE_MAX || addr > UINT64_MAX - size || current() != generation) return 0;
    for (uint64_t pos = 0; pos < size;) {
        uint64_t physical = 0, n = run(addr + pos, size - pos, &physical);
        if (!n || n > size - pos || !physical || physical > UINT64_MAX - n) return 0;
        if (!read_bytes(physical, n, dst ? (uint8_t *)dst + pos : NULL)) return 0;
        pos += n;
    }
    return current() == generation;
}
