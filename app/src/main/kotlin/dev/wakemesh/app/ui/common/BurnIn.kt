package dev.wakemesh.app.ui.common

/** Shift of the whole picture in dp. It jumps rarely and is not animated. */
data class PixelShift(val xDp: Int, val yDp: Int)

const val MAX_SHIFT_DP = 12
private const val SHIFT_PERIOD_MS = 10 * 60_000L

private val shifts = listOf(
    PixelShift(0, 0),
    PixelShift(MAX_SHIFT_DP, -MAX_SHIFT_DP),
    PixelShift(-MAX_SHIFT_DP, MAX_SHIFT_DP),
    PixelShift(MAX_SHIFT_DP, MAX_SHIFT_DP),
    PixelShift(-MAX_SHIFT_DP, -MAX_SHIFT_DP),
    PixelShift(0, MAX_SHIFT_DP),
    PixelShift(-MAX_SHIFT_DP, 0),
    PixelShift(0, -MAX_SHIFT_DP),
    PixelShift(MAX_SHIFT_DP, 0),
)

fun burnInShift(nowUtcMs: Long): PixelShift =
    shifts[Math.floorMod(Math.floorDiv(nowUtcMs, SHIFT_PERIOD_MS), shifts.size.toLong()).toInt()]
