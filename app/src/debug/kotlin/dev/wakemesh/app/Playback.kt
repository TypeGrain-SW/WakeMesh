package dev.wakemesh.app

import android.content.Context
import dev.wakemesh.runtime.audio.PlaybackOutput
import java.io.File

/**
 * A debug build is silent until it is told otherwise: it runs on tablets that other people use. The
 * switch is a file in device-protected storage, so that it also works before the first unlock.
 */
internal object DebugPlayback {
    private fun marker(context: Context) =
        File(context.createDeviceProtectedStorageContext().filesDir, "debug-audible")

    fun isAudible(context: Context): Boolean = marker(context).exists()

    /** Takes effect in the next core process. */
    fun setAudible(context: Context, audible: Boolean) {
        val file = marker(context)
        if (audible) file.createNewFile() else file.delete()
    }
}

internal fun playbackOutput(context: Context): PlaybackOutput =
    if (DebugPlayback.isAudible(context)) PlaybackOutput.AUDIBLE else PlaybackOutput.SILENT_TEST
