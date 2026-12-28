#pragma once
#include <stdint.h>
#include "dmsh_abi.h"

// The NVN offset is relative to one block. The recorded offset is relative to c[24].
// A write must fit before adding the base, even if the next block is allocated.
static inline int nvn_push_offset(uint64_t block, uint64_t off, uint64_t size) {
    if (block >= DMSH_PUSH_SIZE / DMSH_PUSH_BLOCK ||
        off >= DMSH_PUSH_BLOCK || size > DMSH_PUSH_BLOCK - off) return -1;
    return (int)(block * DMSH_PUSH_BLOCK + off);
}
