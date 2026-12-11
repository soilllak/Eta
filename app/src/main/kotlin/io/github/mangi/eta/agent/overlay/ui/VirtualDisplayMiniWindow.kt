package io.github.mangi.eta.agent.overlay.ui

import android.os.SystemClock
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.mangi.eta.R
import io.github.mangi.eta.agent.overlay.AgentOverlayPhase
import io.github.mangi.eta.agent.overlay.AgentOverlayState
import io.github.mangi.eta.agent.overlay.localizedText
import io.github.mangi.eta.agent.virtualdisplay.VirtualDisplaySnapshot
import kotlin.math.hypot
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.IconButton
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.icon.MiuixIcons
import top.yukonga.miuix.kmp.icon.symbol.Close1
import top.yukonga.miuix.kmp.icon.symbol.Pause
import top.yukonga.miuix.kmp.icon.symbol.Play
import top.yukonga.miuix.kmp.symbol.VariableSymbol
import top.yukonga.miuix.kmp.symbol.rememberSymbolPainter

import top.yukonga.miuix.kmp.theme.MiuixTheme

/**
 * HyperOS 风格小窗：浮在物理主屏上的圆角小窗，实时呈现后台虚拟屏画面，
 * 顶部一条极简标题栏承载状态、暂停/继续、全屏与关闭，右上角可拖动，右下角可缩放。
 *
 * 与旧版顶部胶囊不同，这里不再占据状态栏下方的整条横带：
 * 它是一块紧凑的独立窗口，位置与尺寸都由用户决定，状态文字仍留在标题栏里。
 */
@Composable
internal fun VirtualDisplayMiniWindow(
    state: AgentOverlayState,
    snapshot: VirtualDisplaySnapshot,
    dimmed: Boolean,
    onDrag: (Float, Float) -> Unit,
    onDragEnd: () -> Unit,
    onResize: (Float, Float) -> Unit,
    onPauseToggle: () -> Unit,
    onFullscreen: () -> Unit,
    onClose: () -> Unit,
    onTapCanvas: (Float, Float, Boolean) -> Unit,
    onSwipeCanvas: (Float, Float, Float, Float, Int) -> Unit,
) {
    val paused = state.phase == AgentOverlayPhase.PAUSED
    val accent = overlayPhaseAccent(state.phase)
    val shellShape = RoundedCornerShape(22.dp)
    val canvasShape = RoundedCornerShape(16.dp)
    val statusText = state.status.localizedText()
    val appLabel = snapshot.appName.ifBlank { stringResource(R.string.overlay_virtual_canvas_auto) }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .graphicsLayer { alpha = if (dimmed) 0f else 1f }
            .shadow(elevation = 16.dp, shape = shellShape, clip = false)
            .clip(shellShape)
            .background(MiuixTheme.colorScheme.surfaceContainer.copy(alpha = 0.98f))
            .border(
                width = 0.75.dp,
                color = MiuixTheme.colorScheme.onSurface.copy(alpha = 0.08f),
                shape = shellShape,
            ),
    ) {
        Column(modifier = Modifier.fillMaxSize()) {
            MiniWindowHeader(
                statusText = statusText,
                appLabel = appLabel,
                paused = paused,
                accent = accent,
                onDrag = onDrag,
                onDragEnd = onDragEnd,
                onPauseToggle = onPauseToggle,
                onFullscreen = onFullscreen,
                onClose = onClose,
            )
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f)
                    .padding(start = 5.dp, end = 5.dp, bottom = 5.dp)
                    .clip(canvasShape)
                    .background(MiuixTheme.colorScheme.surfaceContainerHigh)
                    .pointerInput(snapshot.displayId, paused) {
                        val touchSlopPx = viewConfiguration.touchSlop
                        val longPressTimeoutMs = viewConfiguration.longPressTimeoutMillis
                        awaitEachGesture {
                            val down = awaitFirstDown(requireUnconsumed = false)
                            down.consume()
                            val startPos = down.position
                            val downAt = SystemClock.uptimeMillis()
                            var lastPos = startPos
                            var dragged = false
                            do {
                                val event = awaitPointerEvent()
                                val change = event.changes.firstOrNull { it.id == down.id }
                                    ?: event.changes.firstOrNull()
                                if (change != null) {
                                    lastPos = change.position
                                    if (hypot(
                                            lastPos.x - startPos.x,
                                            lastPos.y - startPos.y,
                                        ) > touchSlopPx
                                    ) {
                                        dragged = true
                                    }
                                    change.consume()
                                }
                            } while (event.changes.any { it.pressed })

                            val w = size.width.toFloat().coerceAtLeast(1f)
                            val h = size.height.toFloat().coerceAtLeast(1f)
                            val elapsed = (SystemClock.uptimeMillis() - downAt).toInt()
                            if (dragged) {
                                onSwipeCanvas(
                                    (startPos.x / w).coerceIn(0f, 1f),
                                    (startPos.y / h).coerceIn(0f, 1f),
                                    (lastPos.x / w).coerceIn(0f, 1f),
                                    (lastPos.y / h).coerceIn(0f, 1f),
                                    elapsed.coerceIn(180, 900),
                                )
                            } else {
                                onTapCanvas(
                                    (lastPos.x / w).coerceIn(0f, 1f),
                                    (lastPos.y / h).coerceIn(0f, 1f),
                                    elapsed >= longPressTimeoutMs,
                                )
                            }
                        }
                    },
            ) {
                val frame = snapshot.frame
                if (frame != null) {
                    Image(
                        bitmap = frame,
                        contentDescription = appLabel,
                        contentScale = ContentScale.FillBounds,
                        modifier = Modifier.fillMaxSize(),
                    )
                } else {
                    Text(
                        text = appLabel,
                        color = MiuixTheme.colorScheme.onSurfaceVariantSummary.copy(alpha = 0.6f),
                        fontSize = 12.sp,
                        modifier = Modifier.align(Alignment.Center),
                    )
                }
                VirtualTouchEffectOverlay(effect = snapshot.touchEffect, accent = accent)
            }
        }

        // 右下角缩放把手：HyperOS 小窗的尺寸调整热区，拖动只改宽度，高度按虚拟屏比例跟随
        Box(
            modifier = Modifier
                .align(Alignment.BottomEnd)
                .size(30.dp)
                .pointerInput(Unit) {
                    detectDragGestures { change, dragAmount ->
                        change.consume()
                        onResize(dragAmount.x, dragAmount.y)
                    }
                },
            contentAlignment = Alignment.Center,
        ) {
            Box(
                modifier = Modifier
                    .size(14.dp)
                    .clip(RoundedCornerShape(4.dp))
                    .border(
                        width = 1.2.dp,
                        color = MiuixTheme.colorScheme.onSurface.copy(alpha = 0.22f),
                        shape = RoundedCornerShape(4.dp),
                    ),
            )
        }
    }
}

@Composable
private fun MiniWindowHeader(
    statusText: String,
    appLabel: String,
    paused: Boolean,
    accent: Color,
    onDrag: (Float, Float) -> Unit,
    onDragEnd: () -> Unit,
    onPauseToggle: () -> Unit,
    onFullscreen: () -> Unit,
    onClose: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .height(44.dp)
            .pointerInput(Unit) {
                detectDragGestures(
                    onDragEnd = onDragEnd,
                    onDragCancel = onDragEnd,
                ) { change, dragAmount ->
                    change.consume()
                    onDrag(dragAmount.x, dragAmount.y)
                }
            }
            .padding(start = 14.dp, end = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.Start,
    ) {
        Box(
            modifier = Modifier
                .size(7.dp)
                .clip(CircleShape)
                .background(accent),
        )
        Spacer(Modifier.width(8.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = statusText,
                color = MiuixTheme.colorScheme.onSurface,
                fontSize = 13.sp,
                fontWeight = FontWeight.Medium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = appLabel,
                color = MiuixTheme.colorScheme.onSurfaceVariantSummary.copy(alpha = 0.75f),
                fontSize = 10.5.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        MiniWindowButton(
            label = stringResource(R.string.overlay_virtual_fullscreen),
            onClick = onFullscreen,
        )
        Spacer(Modifier.width(4.dp))
        MiniWindowAction(
            icon = if (paused) MiuixIcons.Symbol.Play else MiuixIcons.Symbol.Pause,
            label = stringResource(if (paused) R.string.overlay_resume else R.string.overlay_pause),
            tint = if (paused) MiuixTheme.colorScheme.primary else MiuixTheme.colorScheme.onSurface,
            onClick = onPauseToggle,
        )
        Spacer(Modifier.width(4.dp))
        MiniWindowAction(
            icon = MiuixIcons.Symbol.Close1,
            label = stringResource(R.string.action_stop),
            tint = MiuixTheme.colorScheme.error,
            onClick = onClose,
        )
    }
}

@Composable
private fun MiniWindowAction(
    icon: VariableSymbol,
    label: String,
    tint: Color,
    onClick: () -> Unit,
) {
    IconButton(
        onClick = onClick,
        backgroundColor = MiuixTheme.colorScheme.surfaceContainerHigh,
        minWidth = 34.dp,
        minHeight = 30.dp,
        cornerRadius = 15.dp,
    ) {
        Icon(
            painter = rememberSymbolPainter(icon),
            contentDescription = label,
            modifier = Modifier.size(16.dp),
            tint = tint,
        )
    }
}

@Composable
private fun MiniWindowButton(
    label: String,
    onClick: () -> Unit,
) {
    Box(
        modifier = Modifier
            .height(26.dp)
            .clip(RoundedCornerShape(13.dp))
            .background(MiuixTheme.colorScheme.surfaceContainerHigh)
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                onClick = onClick,
            )
            .padding(horizontal = 10.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = label,
            color = MiuixTheme.colorScheme.onSurface,
            fontSize = 11.sp,
            fontWeight = FontWeight.Medium,
            maxLines = 1,
        )
    }
}
