package me.spica27.spicamusic.ui.widget

import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import kotlin.math.floor
import kotlin.math.roundToInt

/**
 * 列表右缘的字母快速滚动条（A–Z + #）。
 *
 * 手指按下/拖动时把命中的字母回调给宿主，由宿主滚动列表；
 * 「当前所在字母」由宿主根据列表滚动位置传入，反向高亮。
 * 拖动中在左侧弹出字母气泡，方便大屏上确认位置。
 */
@Composable
fun AlphabetIndexer(
    letters: List<String>,
    enabledLetters: Set<String>,
    activeLetter: String?,
    onLetterSelected: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    var pressedIndex by remember { mutableIntStateOf(-1) }
    var barHeightPx by remember { mutableIntStateOf(0) }

    fun indexAt(y: Float): Int =
        if (barHeightPx <= 0 || letters.isEmpty()) {
            -1
        } else {
            floor(y / barHeightPx * letters.size).toInt().coerceIn(0, letters.size - 1)
        }

    Box(modifier = modifier) {
        // 拖动气泡：贴在字母条左侧
        if (pressedIndex >= 0) {
            val letter = letters[pressedIndex]
            Box(
                modifier =
                    Modifier.offset {
                        IntOffset(
                            x = (-52).dp.roundToPx(),
                            y =
                                (barHeightPx.toFloat() / letters.size * (pressedIndex + 0.5f)).roundToInt() -
                                    24.dp.roundToPx(),
                        )
                    },
            ) {
                Box(
                    modifier =
                        Modifier
                            .size(48.dp)
                            .clip(RoundedCornerShape(12.dp))
                            .background(MaterialTheme.colorScheme.primary),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = letter,
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.onPrimary,
                    )
                }
            }
        }
        Column(
            modifier =
                Modifier
                    .fillMaxHeight()
                    .width(28.dp)
                    .onGloballyPositioned { barHeightPx = it.size.height }
                    .pointerInput(letters) {
                        awaitEachGesture {
                            val down = awaitFirstDown(requireUnconsumed = false)
                            var index = indexAt(down.position.y)
                            pressedIndex = index
                            if (index >= 0) onLetterSelected(letters[index])
                            while (true) {
                                val event = awaitPointerEvent()
                                val change =
                                    event.changes.firstOrNull { it.id == down.id }
                                        ?: break
                                if (!change.pressed) break
                                val next = indexAt(change.position.y)
                                if (next != index && next >= 0) {
                                    index = next
                                    pressedIndex = next
                                    onLetterSelected(letters[next])
                                }
                                change.consume()
                            }
                            pressedIndex = -1
                        }
                    },
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            letters.forEachIndexed { index, letter ->
                val color =
                    when {
                        index == pressedIndex -> MaterialTheme.colorScheme.primary
                        letter == activeLetter -> MaterialTheme.colorScheme.onSurface
                        letter !in enabledLetters -> MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.28f)
                        else -> MaterialTheme.colorScheme.onSurfaceVariant
                    }
                Box(
                    modifier =
                        Modifier
                            .weight(1f)
                            .fillMaxHeight(),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = letter,
                        style = MaterialTheme.typography.labelSmall,
                        fontWeight = if (index == pressedIndex || letter == activeLetter) FontWeight.Bold else FontWeight.Normal,
                        color = color,
                    )
                }
            }
        }
    }
}
