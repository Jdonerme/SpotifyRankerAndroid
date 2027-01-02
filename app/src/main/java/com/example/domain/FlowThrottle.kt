package com.example.domain

import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.transform

/**
 * Emits the first upstream value immediately (zero cold-start UI lag), then coalesces bursts of
 * rapid emissions over [intervalMs] via [conflate] so heavy full-library recomputations run at
 * most once per interval while always converging on the latest state.
 */
fun <T> Flow<T>.throttleLatest(intervalMs: Long): Flow<T> {
    if (intervalMs <= 0L) return this
    return conflate().transform { value ->
        emit(value)
        delay(intervalMs)
    }
}
