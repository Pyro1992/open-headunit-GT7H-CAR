package com.andrerinas.openheadunit.decoder.audio

/**
 * Converts the persisted latency dial to a requested reserve without changing saved preferences.
 * The 8x anchor means 200 ms; it is not the default. An unset preference remains 16x / 400 ms.
 *
 * This is not the effective device buffer size or a guarantee that a shallow setting can survive
 * the sender's chunk sizes. [AdaptiveJitterPolicy] applies the arrival/drain invariant and learns
 * a reserve; [AdaptivePcmBuffer] banks it independently of device output tuning. Keeping these
 * responsibilities separate avoids repeated rebanking on a steady but coarsely batched stream.
 */
object AudioJitterBufferPolicy {
    /** Preserve the 400ms default for installs that have never saved a latency setting. */
    const val DEFAULT_MULTIPLIER = 16
    /** Existing saved 8x settings still mean 200ms. This anchor is not the default. */
    const val TARGET_MS = 200L
    const val ANCHOR_MULTIPLIER = 8
    const val MIN_TARGET_MS = 25L
    const val MAX_TARGET_MS = 400L
    /**
     * Fork: dial steps above 16x (24x/32x/40x = 600/800/1000 ms) for WiFi links that stall for
     * longer than 400 ms. Only those steps may exceed [MAX_TARGET_MS]; 1x..16x are unchanged.
     */
    const val FORK_MAX_TARGET_MS = 1000L
    /** The only dial values allowed past 400 ms; anything else (e.g. a corrupt import) still clamps. */
    val FORK_DEEP_STEPS = intArrayOf(24, 32, 40)

    fun targetMsFor(latencyMultiplier: Int): Long {
        val m = latencyMultiplier.coerceAtLeast(1)
        val cap = if (m in FORK_DEEP_STEPS) FORK_MAX_TARGET_MS else MAX_TARGET_MS
        return (TARGET_MS * m / ANCHOR_MULTIPLIER).coerceIn(MIN_TARGET_MS, cap)
    }

    /** Reserve beyond the stock 400 ms ceiling, 0 for every stock dial step. */
    fun extraReserveMsFor(latencyMultiplier: Int): Long =
        (targetMsFor(latencyMultiplier) - MAX_TARGET_MS).coerceAtLeast(0L)
}
