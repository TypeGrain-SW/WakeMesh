package dev.wakemesh.app.ui.common

import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.TextAutoSize
import androidx.compose.foundation.text.modifiers.TextAutoSizeLayoutScope
import androidx.compose.material3.LocalContentColor
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.sp

private const val MIN_SP = 8

/** Text as large as the space allows, up to [maxSp], so that nothing needs scrolling at any font scale. */
@Composable
fun FittingText(
    text: String,
    maxSp: Int,
    modifier: Modifier = Modifier,
    color: Color = LocalContentColor.current,
    fontWeight: FontWeight = FontWeight.Normal,
    maxLines: Int = Int.MAX_VALUE,
) {
    BasicText(
        text = text,
        modifier = modifier,
        style = TextStyle(textAlign = TextAlign.Center, fontWeight = fontWeight),
        color = { color },
        maxLines = maxLines,
        autoSize = WholeWordAutoSize(maxSp),
    )
}

/** The stock auto size accepts a layout that breaks a long word in two. This one does not. */
private data class WholeWordAutoSize(private val maxSp: Int) : TextAutoSize {
    override fun TextAutoSizeLayoutScope.getFontSize(constraints: Constraints, text: AnnotatedString): TextUnit {
        var low = MIN_SP
        var high = maxSp
        while (low < high) {
            val middle = (low + high + 1) / 2
            if (performLayout(constraints, text, middle.sp).fitsWholeWords()) low = middle else high = middle - 1
        }
        return low.sp
    }
}

private fun TextLayoutResult.fitsWholeWords(): Boolean {
    if (hasVisualOverflow) return false
    val source = layoutInput.text
    return (0 until lineCount - 1).all { line ->
        val end = getLineEnd(line)
        end in 1..source.length && source[end - 1].isWhitespace()
    }
}
