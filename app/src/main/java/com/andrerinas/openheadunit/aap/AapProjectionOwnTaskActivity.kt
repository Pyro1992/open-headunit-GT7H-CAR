package com.andrerinas.openheadunit.aap

/**
 * Fork: the same projection screen, declared with its own taskAffinity in the manifest.
 * MainActivity is singleTask in the app's main task; starting it from the launcher icon clears
 * every activity above it there, which finished the projection and threw away a decoder the
 * "keep video in background" option was keeping. In its own task nothing clears it.
 * Only started when [com.andrerinas.openheadunit.fork.ForkVideo.ownTask] is on.
 */
class AapProjectionOwnTaskActivity : AapProjectionActivity()
