package com.andrerinas.openheadunit.fork

import android.content.Context

/**
 * Fork-only video options. Own preferences file so upstream merges never touch it; every option
 * is off by default, which keeps upstream's behaviour.
 */
object ForkVideo {

    private const val PREFS = "fork_video"
    private const val KEY_KEEP_DECODER = "keep_decoder_in_background"
    private const val KEY_OWN_TASK = "projection_own_task"

    private fun prefs(context: Context) = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /**
     * Keep the video decoder running while another app (e.g. a car launcher) covers the
     * projection. Upstream releases it after [com.andrerinas.openheadunit.aap.DecoderCoverPolicy.KEEP_DECODER_MS],
     * so coming back waits for the phone's next keyframe behind the loading screen (1-3 s).
     */
    fun keepDecoder(context: Context): Boolean = prefs(context).getBoolean(KEY_KEEP_DECODER, false)
    fun setKeepDecoder(context: Context, v: Boolean) =
        prefs(context).edit().putBoolean(KEY_KEEP_DECODER, v).apply()

    /**
     * Start the projection as [com.andrerinas.openheadunit.aap.AapProjectionOwnTaskActivity]
     * in its own task. Without it, tapping the app icon (MainActivity, singleTask) finishes the
     * projection that sits above it in the same task, so the kept decoder is lost.
     */
    fun ownTask(context: Context): Boolean = prefs(context).getBoolean(KEY_OWN_TASK, false)
    fun setOwnTask(context: Context, v: Boolean) =
        prefs(context).edit().putBoolean(KEY_OWN_TASK, v).apply()
}
