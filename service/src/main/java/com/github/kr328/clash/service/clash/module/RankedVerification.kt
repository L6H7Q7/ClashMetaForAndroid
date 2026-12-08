package com.github.kr328.clash.service.clash.module

/** Indices are zero-based. A fallback must pass again if the first node stays unavailable. */
internal inline fun verifiedRank(count: Int, attempt: (Int) -> Boolean): Int {
    for (index in 0 until count) {
        if (!attempt(index)) continue
        if (index == 0 || attempt(0)) return 0
        if (attempt(index)) return index
    }
    return -1
}
