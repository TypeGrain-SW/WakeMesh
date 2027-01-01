package dev.wakemesh.runtime.diary

import dev.wakemesh.domain.model.TimeSample

/**
 * The local diary of RFC section 19: it explains afterwards why an alarm rang or did not.
 *
 * [describe] runs later and elsewhere, so neither its work nor its failure touches the alarm. It must therefore use
 * only immutable values.
 */
fun interface Diary {
    /** Neither waits nor throws. */
    fun add(at: TimeSample, describe: () -> List<String>)

    /**
     * All lines from the oldest day. Blocks.
     *
     * @throws java.io.IOException when they cannot be read
     */
    fun read(): ByteArray = ByteArray(0)

    companion object {
        val None = Diary { _, _ -> }
    }
}
