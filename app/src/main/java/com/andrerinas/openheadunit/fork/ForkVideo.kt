package com.andrerinas.openheadunit.fork

import android.content.Context

/**
 * Fork-only video options. Own preferences file so upstream merges never touch it; every option
 * is off by default, which keeps upstream's behaviour.
 */
object ForkVideo {

    private const val PREFS = "fork_video"
    private const val KEY_KEEP_DECODER = "keep_decoder_in_background"

    private fun prefs(context: Context) = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /**
     * Keep the video decoder running while another app (e.g. a car launcher) covers the
     * projection. Upstream releases it after [com.andrerinas.openheadunit.aap.DecoderCoverPolicy.KEEP_DECODER_MS],
     * so coming back waits for the phone's next keyframe behind the loading screen (1-3 s).
     */
    fun keepDecoder(context: Context): Boolean = prefs(context).getBoolean(KEY_KEEP_DECODER, false)
    fun setKeepDecoder(context: Context, v: Boolean) =
        prefs(context).edit().putBoolean(KEY_KEEP_DECODER, v).apply()
}
