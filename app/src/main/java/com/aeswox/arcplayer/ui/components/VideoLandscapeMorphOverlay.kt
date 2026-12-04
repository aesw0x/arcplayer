package com.aeswox.arcplayer.ui.components

import android.provider.Settings
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.spring
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import androidx.compose.ui.util.lerp
import kotlin.math.pow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull

data class VideoLandscapeMorphSession(
    val itemId: String,
    val sourceBounds: Rect,
    val sourceCornerRadiusPx: Float,
    val sessionId: Long,
    val isClosing: Boolean = false,
    val startFromOpen: Boolean = false,
    val expectPortraitOnClose: Boolean = true,
    val startFromLandscape: Boolean = true,
)

private data class VideoMorphVisualState(
    val center: Offset,
    val localWidth: Float,
    val localHeight: Float,
    val scale: Float,
    val rotationDeg: Float,
    val cornerPx: Float,
    val scrimAlpha: Float,
    val openFactor: Float,
)

private val VideoArcLeadEasing = CubicBezierEasing(0.18f, 0.92f, 0.32f, 1.0f)
private val VideoRotationEasing = CubicBezierEasing(0.20f, 0.92f, 0.30f, 1.0f)
private val MorphCardBorderColor = Color.White.copy(alpha = 0.14f)

/**
 * Port of Spotlight's portrait-card-to-landscape-player hero morph using GPU-layer rotation,
 * scaling, and RoundRect clipping around the real `movableContentOf` card artwork.
 */
@Composable
fun VideoLandscapeMorphOverlay(
    session: VideoLandscapeMorphSession,
    artworkSlot: FrostedHeroArtworkSlot,
    onRequestLandscape: () -> Unit = {},
    onFinishOpen: () -> Unit,
    onFinishDismiss: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val density = LocalDensity.current
    val latestOnRequestLandscape by rememberUpdatedState(onRequestLandscape)
    val latestOnFinishOpen by rememberUpdatedState(onFinishOpen)
    val latestOnFinishDismiss by rememberUpdatedState(onFinishDismiss)

    val reduceMotion = remember(context) {
        runCatching {
            Settings.Global.getFloat(
                context.contentResolver,
                Settings.Global.ANIMATOR_DURATION_SCALE,
                1f,
            ) == 0f
        }.getOrDefault(false)
    }

    val animProgress = remember(session.sessionId) { Animatable(0f) }
    var hasInitialized by remember(session.sessionId) { mutableStateOf(false) }

    var targetIsOpen by remember(session.sessionId) { mutableStateOf(!session.startFromOpen) }
    var anchorOpenFactor by remember(session.sessionId) {
        mutableFloatStateOf(if (session.startFromOpen) 1f else 0f)
    }
    var anchorScrimAlpha by remember(session.sessionId) {
        mutableFloatStateOf(if (session.startFromOpen) 1f else 0f)
    }
    var anchorRotationDeg by remember(session.sessionId) { mutableFloatStateOf(0f) }

    BoxWithConstraints(modifier = modifier.fillMaxSize()) {
        val fullW = constraints.maxWidth.toFloat().coerceAtLeast(1f)
        val fullH = constraints.maxHeight.toFloat().coerceAtLeast(1f)
        val needsRotation = fullW < fullH

        val landscapeW = if (needsRotation) fullH else fullW
        val landscapeH = if (needsRotation) fullW else fullH
        val landscapeWDp = if (needsRotation) maxHeight else maxWidth
        val landscapeHDp = if (needsRotation) maxWidth else maxHeight
        val destRotationDeg = if (needsRotation) 90f else 0f

        val latestPortraitReady by rememberUpdatedState(needsRotation)
        val latestFullW by rememberUpdatedState(fullW)
        val latestFullH by rememberUpdatedState(fullH)
        val latestLandscapeW by rememberUpdatedState(landscapeW)
        val latestLandscapeH by rememberUpdatedState(landscapeH)
        val latestDestRot by rememberUpdatedState(destRotationDeg)

        val sourceBounds = remember(session.sourceBounds, fullW, fullH) {
            if (session.sourceBounds.width > 1f && session.sourceBounds.height > 1f) {
                session.sourceBounds
            } else {
                Rect(fullW * 0.15f, fullH * 0.22f, fullW * 0.85f, fullH * 0.36f)
            }
        }

        val sourceCornerPx = if (session.sourceCornerRadiusPx > 0f) {
            session.sourceCornerRadiusPx
        } else {
            with(density) { 22.dp.toPx() }
        }
        val borderStrokeWidthBase = remember(density) { with(density) { 1.dp.toPx() } }

        var anchorCenter by remember(session.sessionId) {
            mutableStateOf(
                if (session.startFromOpen) Offset(fullW * 0.5f, fullH * 0.5f) else sourceBounds.center
            )
        }
        var anchorLocalW by remember(session.sessionId) {
            mutableFloatStateOf(if (session.startFromOpen) landscapeW else sourceBounds.width)
        }
        var anchorLocalH by remember(session.sessionId) {
            mutableFloatStateOf(if (session.startFromOpen) landscapeH else sourceBounds.height)
        }
        var anchorCornerPx by remember(session.sessionId) {
            mutableFloatStateOf(if (session.startFromOpen) 0f else sourceCornerPx)
        }

        fun computeVisualState(): VideoMorphVisualState {
            val p = animProgress.value.coerceIn(0f, 1.12f)
            val pClamped = p.coerceIn(0f, 1f)

            val destCenter = if (targetIsOpen) Offset(fullW * 0.5f, fullH * 0.5f) else sourceBounds.center
            val destW = if (targetIsOpen) landscapeW else sourceBounds.width
            val destH = if (targetIsOpen) landscapeH else sourceBounds.height
            val destRot = if (targetIsOpen) destRotationDeg else 0f
            val destCorner = if (targetIsOpen) 0f else sourceCornerPx
            val destOpenFactor = if (targetIsOpen) 1f else 0f

            val tX: Float
            val tY: Float
            val tSize: Float
            val tRot: Float
            val tCorner: Float

            if (targetIsOpen) {
                tX = VideoArcLeadEasing.transform(pClamped)
                tY = p
                tSize = p
                tRot = VideoRotationEasing.transform(pClamped)
                tCorner = pClamped.pow(1.55f)
            } else {
                tX = p
                tY = pClamped.pow(0.76f)
                tSize = p
                tRot = pClamped.pow(0.82f)
                tCorner = pClamped.pow(0.66f)
            }

            val finalCenter = Offset(
                x = lerp(anchorCenter.x, destCenter.x, tX),
                y = lerp(anchorCenter.y, destCenter.y, tY),
            )
            val finalW = lerp(anchorLocalW, destW, tSize).coerceAtLeast(1f)
            val finalH = lerp(anchorLocalH, destH, tSize).coerceAtLeast(1f)
            val finalRot = lerp(anchorRotationDeg, destRot, tRot)
            val finalCorner = lerp(anchorCornerPx, destCorner, tCorner).coerceAtLeast(0f)
            val openFactor = lerp(anchorOpenFactor, destOpenFactor, pClamped).coerceIn(0f, 1f)
            val uniformScale = maxOf(finalW / landscapeW, finalH / landscapeH).coerceAtLeast(0.01f)

            val finalScrim = if (targetIsOpen) {
                lerp(anchorScrimAlpha, 1f, pClamped)
            } else {
                lerp(anchorScrimAlpha, 0f, pClamped.pow(0.85f))
            }.coerceIn(0f, 1f)

            return VideoMorphVisualState(
                center = finalCenter,
                localWidth = finalW,
                localHeight = finalH,
                scale = uniformScale,
                rotationDeg = finalRot,
                cornerPx = finalCorner,
                scrimAlpha = finalScrim,
                openFactor = openFactor,
            )
        }

        LaunchedEffect(session.sessionId, session.isClosing, reduceMotion) {
            if (!session.isClosing) {
                if (!hasInitialized) {
                    hasInitialized = true
                    anchorCenter = sourceBounds.center
                    anchorLocalW = sourceBounds.width
                    anchorLocalH = sourceBounds.height
                    anchorCornerPx = sourceCornerPx
                    anchorRotationDeg = 0f
                    anchorOpenFactor = 0f
                    anchorScrimAlpha = 0f
                    targetIsOpen = true
                    if (reduceMotion) {
                        animProgress.snapTo(1f)
                    } else {
                        animProgress.snapTo(0f)
                        animProgress.animateTo(
                            targetValue = 1f,
                            animationSpec = spring(dampingRatio = 0.86f, stiffness = 240f),
                        )
                    }
                    if (latestPortraitReady) {
                        latestOnRequestLandscape()
                        withTimeoutOrNull(450L) {
                            snapshotFlow { !latestPortraitReady }.first { it }
                        }
                    }
                    latestOnFinishOpen()
                }
            } else {
                hasInitialized = true
                if (session.startFromOpen) {
                    if (session.expectPortraitOnClose && !latestPortraitReady) {
                        // Hold the full-screen frame while Activity orientation returns to portrait so
                        // the 90° -> 0° collapse lands cleanly on the portrait Continue Watching slot.
                        anchorCenter = Offset(latestFullW * 0.5f, latestFullH * 0.5f)
                        anchorLocalW = latestLandscapeW
                        anchorLocalH = latestLandscapeH
                        anchorRotationDeg = if (session.startFromLandscape) latestDestRot else 0f
                        anchorCornerPx = 0f
                        anchorOpenFactor = 1f
                        anchorScrimAlpha = 1f
                        targetIsOpen = false
                        animProgress.snapTo(0f)
                        withTimeoutOrNull(350L) {
                            snapshotFlow { latestPortraitReady }.first { it }
                        }
                    }
                    anchorCenter = Offset(latestFullW * 0.5f, latestFullH * 0.5f)
                    anchorLocalW = latestLandscapeW
                    anchorLocalH = latestLandscapeH
                    anchorCornerPx = 0f
                    anchorRotationDeg = if (session.startFromLandscape) latestDestRot else 0f
                    anchorOpenFactor = 1f
                    anchorScrimAlpha = 1f
                } else {
                    val snapshot = computeVisualState()
                    anchorCenter = snapshot.center
                    anchorLocalW = snapshot.localWidth
                    anchorLocalH = snapshot.localHeight
                    anchorCornerPx = snapshot.cornerPx
                    anchorRotationDeg = snapshot.rotationDeg
                    anchorOpenFactor = snapshot.openFactor
                    anchorScrimAlpha = snapshot.scrimAlpha
                }
                targetIsOpen = false
                if (reduceMotion) {
                    animProgress.snapTo(1f)
                } else {
                    animProgress.snapTo(0f)
                    animProgress.animateTo(
                        targetValue = 1f,
                        animationSpec = spring(
                            dampingRatio = 0.88f,
                            stiffness = 285f,
                            visibilityThreshold = 0.008f,
                        ),
                    )
                }
                latestOnFinishDismiss()
            }
        }

        val clipPath = remember { Path() }

        Box(
            modifier = Modifier
                .fillMaxSize()
                .drawBehind {
                    val state = computeVisualState()
                    drawRect(Color.Black, alpha = state.scrimAlpha * 0.96f)
                }
        )

        Box(
            modifier = Modifier
                .align(Alignment.Center)
                .requiredSize(width = landscapeWDp, height = landscapeHDp)
                .graphicsLayer {
                    val state = computeVisualState()
                    transformOrigin = TransformOrigin.Center
                    translationX = state.center.x - fullW * 0.5f
                    translationY = state.center.y - fullH * 0.5f
                    rotationZ = state.rotationDeg
                    scaleX = state.scale
                    scaleY = state.scale
                }
                .drawWithContent {
                    val state = computeVisualState()
                    val scale = state.scale.coerceAtLeast(0.01f)
                    val unscaledW = (state.localWidth / scale).coerceIn(1f, size.width)
                    val unscaledH = (state.localHeight / scale).coerceIn(1f, size.height)
                    val unscaledR = (state.cornerPx / scale).coerceAtLeast(0f)
                    val clipLeft = (size.width - unscaledW) * 0.5f
                    val clipTop = (size.height - unscaledH) * 0.5f
                    clipPath.rewind()
                    clipPath.addRoundRect(
                        RoundRect(
                            left = clipLeft,
                            top = clipTop,
                            right = clipLeft + unscaledW,
                            bottom = clipTop + unscaledH,
                            cornerRadius = CornerRadius(unscaledR, unscaledR),
                        )
                    )
                    clipPath(clipPath) {
                        this@drawWithContent.drawContent()
                    }
                    if (state.cornerPx > 2f) {
                        drawPath(
                            path = clipPath,
                            color = MorphCardBorderColor,
                            style = Stroke(width = (borderStrokeWidthBase / scale).coerceAtLeast(1f)),
                        )
                    }
                }
                .background(Color.Black)
        ) {
            artworkSlot { computeVisualState().openFactor }
        }
    }
}
