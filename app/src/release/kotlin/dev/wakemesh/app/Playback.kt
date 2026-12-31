package dev.wakemesh.app

import android.content.Context
import dev.wakemesh.runtime.audio.PlaybackOutput

/** A release can only be audible. */
@Suppress("UNUSED_PARAMETER")
internal fun playbackOutput(context: Context) = PlaybackOutput.AUDIBLE
