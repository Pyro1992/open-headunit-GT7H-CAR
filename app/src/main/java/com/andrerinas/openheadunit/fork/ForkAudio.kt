package com.andrerinas.openheadunit.fork

/**
 * Fork: the audio latency dial with three deeper steps for WiFi links that stall for 0.5-1 s.
 * 1x..16x behave exactly as upstream; 16x stays the default.
 */
object ForkAudio {
    val LATENCY_LABELS = arrayOf(
        "1x (lowest latency)", "2x (low latency)", "4x (medium)",
        "8x (deep)", "16x (deepest, default)",
        "24x (600 ms, fork)", "32x (800 ms, fork)", "40x (1000 ms, fork)"
    )
    val LATENCY_VALUES = intArrayOf(1, 2, 4, 8, 16, 24, 32, 40)
}
