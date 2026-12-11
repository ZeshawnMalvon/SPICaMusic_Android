package me.spica27.spicamusic.ui.home.player_bar

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.spring
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlin.math.abs

/** 统一管理展开动画与拖拽，拖拽直接更新进度。 */
@Stable
internal class PlayerSheetState(
    private val scope: CoroutineScope,
    initiallyExpanded: Boolean = false,
) {
    var progress by mutableFloatStateOf(if (initiallyExpanded) 1f else 0f)
        private set
    var targetExpanded by mutableStateOf(initiallyExpanded)
        private set
    var isDragging by mutableStateOf(false)
        private set
    val isVisible by derivedStateOf { progress > 0f || targetExpanded || isDragging }

    /**
     * 展开 / 收起弹簧刚度。由 HomeScene 按窗口档位设置：手机更快、车机维持原手感。
     * 只在这里读、不参与观察，赋值不会触发重组。
     */
    var stiffness: Float = CAR_SHEET_STIFFNESS

    private var animation: Job? = null
    private var dragDistance = 0f

    fun animateTo(
        expanded: Boolean,
        reducedMotion: Boolean = false,
        velocity: Float = 0f,
    ) {
        animation?.cancel()
        targetExpanded = expanded
        isDragging = false
        val target = if (expanded) 1f else 0f
        if (reducedMotion || progress == target) {
            progress = target
            return
        }
        animation =
            scope.launch {
                Animatable(progress).animateTo(
                    targetValue = target,
                    // 感知时长 ∝ 1/√stiffness；再靠 visibilityThreshold 收掉尾巴，
                    // 避免最后 0.5% 爬得太久。刚度由调用方按手机 / 车机设定。
                    animationSpec = spring(dampingRatio = 1f, stiffness = stiffness, visibilityThreshold = 0.002f),
                    initialVelocity = velocity,
                ) {
                    progress = value.coerceIn(0f, 1f)
                }
                progress = target
            }
    }

    fun beginDrag() {
        animation?.cancel()
        dragDistance = 0f
        isDragging = true
    }

    fun dragBy(
        delta: Float,
        travel: Float,
    ) {
        dragDistance += delta
        progress = (progress - delta / travel.coerceAtLeast(1f)).coerceIn(0f, 1f)
    }

    fun settle(
        velocity: Float,
        travel: Float,
        distanceThreshold: Float,
        velocityThreshold: Float,
        reducedMotion: Boolean,
    ) {
        val expand =
            when {
                abs(velocity) >= velocityThreshold -> velocity < 0f
                abs(dragDistance) >= distanceThreshold -> dragDistance < 0f
                else -> progress >= 0.5f
            }
        animateTo(expand, reducedMotion, (-velocity / travel.coerceAtLeast(1f)).coerceIn(-8f, 8f))
    }

    fun reset() {
        animation?.cancel()
        targetExpanded = false
        isDragging = false
        progress = 0f
    }

    companion object {
        /** 车机原手感：整段约 1.2s（临界阻尼，两端不带过冲）。 */
        const val CAR_SHEET_STIFFNESS = 70f

        /** 手机：整段约 0.6s，进出更利落。感知时长 ∝ 1/√stiffness（450 ≈ 0.5s）。 */
        const val PHONE_SHEET_STIFFNESS = 280f
    }
}

@Composable
internal fun rememberPlayerSheetState(): PlayerSheetState {
    val scope = rememberCoroutineScope()
    return rememberSaveable(
        saver =
            Saver(
                save = { if (it.isDragging) it.progress >= 0.5f else it.targetExpanded },
                restore = { PlayerSheetState(scope, it) },
            ),
    ) { PlayerSheetState(scope) }
}
