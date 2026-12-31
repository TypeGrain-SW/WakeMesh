package dev.wakemesh.app

import android.content.Context
import dev.wakemesh.runtime.audio.PlaybackOutput
import java.io.File

/**
 * A debug build is silent until it is told otherwise: it runs on tablets that other people use. The
 * switch is a file in device-protected storage, so that it also works before the first unlock.
 */
internal object DebugPlayback {
    private fun marker(context: Context, output: PlaybackOutput) =
        File(context.createDeviceProtectedStorageContext().filesDir, "debug-${output.name.lowercase()}")

    fun output(context: Context): PlaybackOutput =
        SWITCHED.firstOrNull { marker(context, it).exists() } ?: PlaybackOutput.SILENT_TEST

    /** Takes effect in the next core process. */
    fun set(context: Context, output: PlaybackOutput) = SWITCHED.forEach {
        val file = marker(context, it)
        val _ = if (it == output) file.createNewFile() else file.delete()
    }

    private val SWITCHED = listOf(PlaybackOutput.SILENT_RAMP, PlaybackOutput.AUDIBLE)
}

internal fun playbackOutput(context: Context): PlaybackOutput = DebugPlayback.output(context)
