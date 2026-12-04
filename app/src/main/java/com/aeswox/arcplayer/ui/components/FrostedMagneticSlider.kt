package com.aeswox.arcplayer.ui.components

import android.provider.Settings
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import kotlin.math.abs
import kotlin.math.roundToInt
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.setProgress
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

@Composable
private fun rememberReducedMotion(): Boolean {
    val context = LocalContext.current
    return remember(context) {
        runCatching {
            Settings.Global.getFloat(
                context.contentResolver,
                Settings.Global.ANIMATOR_DURATION_SCALE,
                1f,
            ) == 0f
        }.getOrDefault(false)
    }
}

@Composable
fun FrostedMagneticSlider(
    value: Int,
    onValueChange: (Int) -> Unit,
    modifier: Modifier = Modifier,
    stops: List<String> = DefaultMagneticSliderStops,
    contentDescription: String = "Magnetic slider",
    reducedMotion: Boolean = false,
) {
    require(stops.size >= 2) { "A magnetic slider needs at least two stops." }

    val lastIndex = stops.lastIndex
    val safeValue = value.coerceIn(0, lastIndex)
    val reduceMotion = reducedMotion || rememberReducedMotion()
    val scope = rememberCoroutineScope()
    val latestOnValueChange by rememberUpdatedState(onValueChange)
    val initialRatio = safeValue.toFloat() / lastIndex.toFloat()
    val ratio = remember { Animatable(initialRatio) }
    var dragRatio by remember { mutableFloatStateOf(initialRatio) }
    var isDragging by remember { mutableStateOf(false) }
    var hasFocus by remember { mutableStateOf(false) }
    var snapJob by remember { mutableStateOf<Job?>(null) }
    val visualRatio = if (isDragging) dragRatio else ratio.value
    val thumbScale by animateFloatAsState(
        targetValue = if (isDragging && !reduceMotion) HeldThumbScale else 1f,
        animationSpec = if (reduceMotion) snap() else tween(
            durationMillis = GrabDurationMillis,
            easing = GrabEasing,
        ),
        label = "magneticSliderThumbScale",
    )
    val trackColor = MaterialTheme.colorScheme.surfaceContainerHighest
    val fillColor = MaterialTheme.colorScheme.onSurface
    val thumbColor = MaterialTheme.colorScheme.surface
    val focusColor = MaterialTheme.colorScheme.onSurface

    fun animateToValue(nextValue: Int) {
        snapJob?.cancel()
        isDragging = false
        val target = nextValue.toFloat() / lastIndex.toFloat()
        snapJob = if (reduceMotion) {
            scope.launch { ratio.snapTo(target) }
        } else {
            scope.launch {
                ratio.animateTo(
                    targetValue = target,
                    animationSpec = tween(
                        durationMillis = SnapDurationMillis,
                        easing = SnapEasing,
                    ),
                )
            }
        }
    }

    LaunchedEffect(safeValue, lastIndex, reduceMotion) {
        if (isDragging) return@LaunchedEffect
        val target = safeValue.toFloat() / lastIndex.toFloat()
        snapJob?.cancel()
        if (reduceMotion) {
            ratio.snapTo(target)
        } else {
            snapJob = scope.launch {
                ratio.animateTo(
                    targetValue = target,
                    animationSpec = tween(
                        durationMillis = SnapDurationMillis,
                        easing = SnapEasing,
                    ),
                )
            }
        }
    }

    BoxWithConstraints(
        modifier = modifier
            .fillMaxWidth()
            .height(MinimumTouchTarget)
            .focusable()
            .onFocusChanged { hasFocus = it.isFocused }
            .onKeyEvent { keyEvent ->
                if (keyEvent.type != KeyEventType.KeyDown) return@onKeyEvent false
                val nextValue = when (keyEvent.key) {
                    Key.DirectionLeft, Key.DirectionDown -> safeValue - 1
                    Key.DirectionRight, Key.DirectionUp -> safeValue + 1
                    else -> return@onKeyEvent false
                }.coerceIn(0, lastIndex)
                if (nextValue == safeValue) return@onKeyEvent true
                latestOnValueChange(nextValue)
                animateToValue(nextValue)
                true
            }
            .pointerInput(lastIndex, reduceMotion) {
                val thumbRadiusPx = ThumbSize.toPx() / 2f
                val touchSlop = viewConfiguration.touchSlop

                fun ratioAt(x: Float): Float {
                    val travelPx = (size.width - thumbRadiusPx * 2f).coerceAtLeast(0f)
                    if (travelPx <= 0f) return dragRatio
                    return ((x - thumbRadiusPx) / travelPx).coerceIn(0f, 1f)
                }

                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    val downX = down.position.x
                    val downY = down.position.y
                    var horizontalDragStarted = false
                    var cancelledByVerticalScroll = false

                    try {
                        while (true) {
                            val event = awaitPointerEvent()
                            val change = event.changes.firstOrNull { it.id == down.id }
                                ?: break
                            if (!change.pressed) {
                                if (horizontalDragStarted) {
                                    change.consume()
                                }
                                break
                            }
                            if (change.isConsumed) {
                                cancelledByVerticalScroll = true
                                break
                            }
                            val dx = change.position.x - downX
                            val dy = change.position.y - downY
                            if (!horizontalDragStarted) {
                                if (abs(dy) > touchSlop && abs(dy) > abs(dx)) {
                                    cancelledByVerticalScroll = true
                                    break
                                }
                                if (abs(dx) > touchSlop) {
                                    horizontalDragStarted = true
                                    snapJob?.cancel()
                                    isDragging = true
                                    dragRatio = ratioAt(change.position.x)
                                    change.consume()
                                }
                            } else {
                                dragRatio = ratioAt(change.position.x)
                                change.consume()
                            }
                        }
                    } finally {
                        if (!cancelledByVerticalScroll) {
                            val releaseRatio = if (horizontalDragStarted) dragRatio else ratioAt(downX)
                            val nextValue = (releaseRatio * lastIndex).roundToInt().coerceIn(0, lastIndex)
                            latestOnValueChange(nextValue)
                            snapJob = scope.launch {
                                ratio.snapTo(releaseRatio)
                                isDragging = false
                                val target = nextValue.toFloat() / lastIndex.toFloat()
                                if (reduceMotion) {
                                    ratio.snapTo(target)
                                } else {
                                    ratio.animateTo(
                                        targetValue = target,
                                        animationSpec = tween(
                                            durationMillis = SnapDurationMillis,
                                            easing = SnapEasing,
                                        ),
                                    )
                                }
                            }
                        } else if (isDragging) {
                            isDragging = false
                        }
                    }
                }
            }
            .semantics {
                this.contentDescription = contentDescription
                stateDescription = stops[safeValue]
                progressBarRangeInfo = ProgressBarRangeInfo(
                    current = safeValue.toFloat(),
                    range = 0f..lastIndex.toFloat(),
                    steps = lastIndex,
                )
                setProgress { target ->
                    val nextValue = target.roundToInt().coerceIn(0, lastIndex)
                    if (nextValue != safeValue) {
                        latestOnValueChange(nextValue)
                        animateToValue(nextValue)
                    }
                    true
                }
            },
    ) {
        val travel = (maxWidth - ThumbSize).coerceAtLeast(0.dp)

        Canvas(
            modifier = Modifier
                .fillMaxWidth()
                .height(ThumbSize)
                .align(Alignment.Center),
        ) {
            val radius = size.height / 2f
            drawRoundRect(
                color = trackColor,
                cornerRadius = CornerRadius(radius, radius),
            )
            val fillWidth = (ThumbSize.toPx() / 2f + travel.toPx() * visualRatio)
                .coerceIn(0f, size.width)
            if (fillWidth > 0f && visualRatio > MinVisibleRatio) {
                drawRoundRect(
                    color = fillColor,
                    size = Size(fillWidth, size.height),
                    cornerRadius = CornerRadius(radius, radius),
                )
            }

            val thumbRadius = ThumbSize.toPx() / 2f
            val stepTravel = (size.width - ThumbSize.toPx()).coerceAtLeast(0f)
            stops.indices.forEach { index ->
                val stepRatio = index.toFloat() / lastIndex.toFloat()
                val stepColor = if (stepRatio <= visualRatio) {
                    trackColor.copy(alpha = StepIndicatorAlpha)
                } else {
                    fillColor.copy(alpha = StepIndicatorAlpha)
                }
                drawCircle(
                    color = stepColor,
                    radius = StepIndicatorRadius.toPx(),
                    center = Offset(
                        x = thumbRadius + stepTravel * stepRatio,
                        y = size.height / 2f,
                    ),
                )
            }
        }

        Box(
            modifier = Modifier
                .offset(x = travel * visualRatio)
                .size(ThumbSize)
                .align(Alignment.CenterStart)
                .drawBehind {
                    if (hasFocus) {
                        drawCircle(
                            color = focusColor,
                            radius = size.minDimension / 2f + FocusRingGap.toPx(),
                            style = Stroke(width = FocusRingStroke.toPx()),
                        )
                    }
                }
                .shadow(
                    elevation = ThumbElevation,
                    shape = CircleShape,
                    clip = false,
                )
                .graphicsLayer {
                    scaleX = thumbScale
                    scaleY = thumbScale
                }
                .background(thumbColor, CircleShape)
                .border(1.dp, fillColor.copy(alpha = 0.25f), CircleShape),
        )
    }
}

private val MinimumTouchTarget = 48.dp
private val ThumbSize = 22.4.dp
private val ThumbElevation = 2.dp
private val StepIndicatorRadius = 2.dp
private const val StepIndicatorAlpha = 0.35f
private val FocusRingGap = 3.dp
private val FocusRingStroke = 2.dp
private const val HeldThumbScale = 1.06f
private const val MinVisibleRatio = 0.001f
private const val GrabDurationMillis = 180
private const val SnapDurationMillis = 380
private val GrabEasing = CubicBezierEasing(0.22f, 1f, 0.36f, 1f)
private val SnapEasing = CubicBezierEasing(0.34f, 1.45f, 0.64f, 1f)
private val DefaultMagneticSliderStops = listOf("Off", "Low", "Medium", "High", "Max")
