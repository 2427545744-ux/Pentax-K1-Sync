package com.pentax.k1sync.ui.watermark

import android.graphics.Bitmap
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.pentax.k1sync.image.LocalMaskItem
import com.pentax.k1sync.image.LocalMaskType
import com.pentax.k1sync.image.WhiteBalanceEyedropperSolver
import com.pentax.k1sync.ui.theme.HairlineBorder
import com.pentax.k1sync.ui.theme.InkPrimary
import com.pentax.k1sync.ui.theme.InkSecondary
import com.pentax.k1sync.ui.theme.MatteCard
import com.pentax.k1sync.ui.theme.ObsidianBg
import com.pentax.k1sync.ui.theme.PentaxGreen
import com.pentax.k1sync.ui.theme.PentaxRed
import com.pentax.k1sync.ui.theme.SubtleDivider
import com.pentax.k1sync.ui.theme.WarmAmber
import com.pentax.k1sync.viewmodel.MainViewModel
import com.pentax.k1sync.viewmodel.WatermarkEditorState
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.min

/**
 * Computes the exact ContentScale.Fit rendered rectangle of a [bmpW]x[bmpH] image
 * inside a [containerW]x[containerH] Compose container.
 */
internal fun computeFitImageRect(
    containerW: Float,
    containerH: Float,
    bmpW: Int,
    bmpH: Int
): Rect {
    if (containerW <= 1f || containerH <= 1f || bmpW <= 0 || bmpH <= 0) {
        return Rect(0f, 0f, containerW.coerceAtLeast(1f), containerH.coerceAtLeast(1f))
    }
    val scale = min(containerW / bmpW.toFloat(), containerH / bmpH.toFloat())
    val drawW = bmpW * scale
    val drawH = bmpH * scale
    val left = (containerW - drawW) * 0.5f
    val top = (containerH - drawH) * 0.5f
    return Rect(left, top, left + drawW, top + drawH)
}

/**
 * Interactive White Balance Eyedropper overlay displayed directly over the un-framed preview.
 * Tap any neutral grey/white surface to calibrate immediately, or drag with live magnified swatch.
 */
@Composable
internal fun EyedropperPreviewOverlay(
    bitmap: Bitmap,
    isRawMode: Boolean,
    onSampleCommit: (Float, Float) -> Unit,
    onExit: () -> Unit,
    modifier: Modifier = Modifier
) {
    val latestBitmap by rememberUpdatedState(bitmap)
    val latestCommit by rememberUpdatedState(onSampleCommit)

    var normX by remember { mutableFloatStateOf(0.5f) }
    var normY by remember { mutableFloatStateOf(0.5f) }
    var hasSample by remember { mutableStateOf(false) }
    var isDragging by remember { mutableStateOf(false) }
    var swatchArgb by remember { mutableIntStateOf(0xFF808080.toInt()) }
    var swatchHex by remember { mutableStateOf("#808080") }

    val density = LocalDensity.current
    val loupeOffsetPx = with(density) { 46.dp.toPx() }
    val loupeRadiusPx = with(density) { 18.dp.toPx() }
    val crossArmPx = with(density) { 11.dp.toPx() }
    val crossGapPx = with(density) { 4.dp.toPx() }

    fun updateAtTouch(pos: Offset, boxW: Float, boxH: Float): Pair<Float, Float>? {
        val bmp = latestBitmap
        if (bmp.isRecycled) return null
        val rect = computeFitImageRect(boxW, boxH, bmp.width, bmp.height)
        if (rect.width <= 1f || rect.height <= 1f) return null
        val nx = ((pos.x - rect.left) / rect.width).coerceIn(0f, 1f)
        val ny = ((pos.y - rect.top) / rect.height).coerceIn(0f, 1f)
        normX = nx
        normY = ny
        hasSample = true
        val (argb, hex) = WhiteBalanceEyedropperSolver.samplePreviewColor(bmp, nx, ny)
        swatchArgb = argb
        swatchHex = hex
        return nx to ny
    }

    Box(modifier = modifier.fillMaxSize()) {
        Canvas(
            modifier = Modifier
                .fillMaxSize()
                .pointerInput(Unit) {
                    detectTapGestures { tap ->
                        val norm = updateAtTouch(tap, size.width.toFloat(), size.height.toFloat())
                        if (norm != null) latestCommit(norm.first, norm.second)
                    }
                }
                .pointerInput(Unit) {
                    detectDragGestures(
                        onDragStart = { start ->
                            isDragging = true
                            updateAtTouch(start, size.width.toFloat(), size.height.toFloat())
                        },
                        onDrag = { change, _ ->
                            change.consume()
                            updateAtTouch(change.position, size.width.toFloat(), size.height.toFloat())
                        },
                        onDragEnd = {
                            isDragging = false
                            if (hasSample) latestCommit(normX, normY)
                        },
                        onDragCancel = {
                            isDragging = false
                        }
                    )
                }
        ) {
            val bmp = latestBitmap
            if (bmp.isRecycled) return@Canvas
            val rect = computeFitImageRect(size.width, size.height, bmp.width, bmp.height)
            // Subtle frame around active sampling image area
            drawRect(
                color = WarmAmber.copy(alpha = 0.55f),
                topLeft = Offset(rect.left, rect.top),
                size = Size(rect.width, rect.height),
                style = Stroke(width = 1.5f)
            )

            if (hasSample) {
                val px = rect.left + normX * rect.width
                val py = rect.top + normY * rect.height

                // Dual-contrast crosshair (black outer + white inner)
                fun drawCross(color: Color, stroke: Float) {
                    drawLine(color, Offset(px - crossArmPx, py), Offset(px - crossGapPx, py), stroke)
                    drawLine(color, Offset(px + crossGapPx, py), Offset(px + crossArmPx, py), stroke)
                    drawLine(color, Offset(px, py - crossArmPx), Offset(px, py - crossGapPx), stroke)
                    drawLine(color, Offset(px, py + crossGapPx), Offset(px, py + crossArmPx), stroke)
                }
                drawCross(Color.Black.copy(alpha = 0.85f), 4f)
                drawCross(Color.White, 1.8f)

                if (isDragging) {
                    val ly = if (py - loupeOffsetPx > loupeRadiusPx + 6f) py - loupeOffsetPx else py + loupeOffsetPx
                    val lx = px.coerceIn(loupeRadiusPx + 6f, (size.width - loupeRadiusPx - 6f).coerceAtLeast(loupeRadiusPx + 6f))
                    drawCircle(Color(swatchArgb), radius = loupeRadiusPx, center = Offset(lx, ly))
                    drawCircle(Color.Black.copy(alpha = 0.8f), radius = loupeRadiusPx + 1.5f, center = Offset(lx, ly), style = Stroke(3.5f))
                    drawCircle(WarmAmber, radius = loupeRadiusPx, center = Offset(lx, ly), style = Stroke(2f))
                }
            }
        }

        // Bottom floating guide & exit pill
        Row(
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .padding(bottom = 4.dp)
                .clip(RoundedCornerShape(18.dp))
                .background(Color(0xE00C0D10))
                .border(0.7.dp, WarmAmber.copy(alpha = 0.8f), RoundedCornerShape(18.dp))
                .padding(horizontal = 10.dp, vertical = 5.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            if (hasSample) {
                Box(
                    modifier = Modifier
                        .size(12.dp)
                        .clip(CircleShape)
                        .background(Color(swatchArgb))
                        .border(0.7.dp, Color.White, CircleShape)
                )
            }
            Text(
                text = if (hasSample) {
                    "已采样 $swatchHex · 点选其他灰区可重校"
                } else {
                    if (isRawMode) "点选/拖动中性灰区校准 RAW 色温" else "点选/拖动中性灰或白色区域校准白平衡"
                },
                color = InkPrimary,
                fontSize = 10.sp,
                fontFamily = FontFamily.Monospace
            )
            Text(
                text = "完成",
                color = Color(0xFF04170B),
                fontSize = 10.sp,
                fontWeight = FontWeight.Bold,
                modifier = Modifier
                    .clip(RoundedCornerShape(10.dp))
                    .background(PentaxGreen)
                    .clickable { onExit() }
                    .padding(horizontal = 9.dp, vertical = 2.dp)
            )
        }
    }
}

private enum class MaskDragHandle {
    NONE,
    CENTER,
    RADIAL_X,
    RADIAL_Y,
    LINEAR_START,
    LINEAR_END,
    LINEAR_PAN
}

/**
 * Interactive preview wireframe & handles for Photographer-Controlled Local Masks (Radial & Linear).
 */
@Composable
internal fun LocalMaskPreviewOverlay(
    bitmap: Bitmap,
    masks: List<LocalMaskItem>,
    selectedMaskId: String?,
    showOverlay: Boolean,
    onSelectMask: (String) -> Unit,
    onUpdateMask: (String, String, (LocalMaskItem) -> LocalMaskItem) -> Unit,
    modifier: Modifier = Modifier
) {
    if (masks.isEmpty()) return
    val activeMask = masks.firstOrNull { it.id == selectedMaskId } ?: masks.lastOrNull() ?: return

    val latestBitmap by rememberUpdatedState(bitmap)
    val latestMasks by rememberUpdatedState(masks)
    val latestActive by rememberUpdatedState(activeMask)
    val latestSelect by rememberUpdatedState(onSelectMask)
    val latestUpdate by rememberUpdatedState(onUpdateMask)

    val density = LocalDensity.current
    val hitSlopPx = with(density) { 26.dp.toPx() }
    val handleRadiusPx = with(density) { 6.5.dp.toPx() }
    val dashEffect = remember { PathEffect.dashPathEffect(floatArrayOf(12f, 8f), 0f) }
    val featherDashEffect = remember { PathEffect.dashPathEffect(floatArrayOf(5f, 9f), 0f) }

    var activeHandle by remember { mutableStateOf(MaskDragHandle.NONE) }
    var dragMaskId by remember { mutableStateOf<String?>(null) }
    var panLastNormX by remember { mutableFloatStateOf(0f) }
    var panLastNormY by remember { mutableFloatStateOf(0f) }

    Canvas(
        modifier = modifier
            .fillMaxSize()
            .pointerInput(showOverlay) {
                if (!showOverlay) return@pointerInput
                detectTapGestures { tap ->
                    val bmp = latestBitmap
                    if (bmp.isRecycled) return@detectTapGestures
                    val rect = computeFitImageRect(size.width.toFloat(), size.height.toFloat(), bmp.width, bmp.height)
                    // Allow tapping another mask's center dot to switch selection quickly
                    for (m in latestMasks) {
                        val cx = rect.left + m.centerX * rect.width
                        val cy = rect.top + m.centerY * rect.height
                        if (hypot(tap.x - cx, tap.y - cy) <= hitSlopPx) {
                            latestSelect(m.id)
                            break
                        }
                    }
                }
            }
            .pointerInput(showOverlay) {
                if (!showOverlay) return@pointerInput
                detectDragGestures(
                    onDragStart = { start ->
                        val bmp = latestBitmap
                        if (bmp.isRecycled) {
                            activeHandle = MaskDragHandle.NONE
                            return@detectDragGestures
                        }
                        val rect = computeFitImageRect(size.width.toFloat(), size.height.toFloat(), bmp.width, bmp.height)
                        val m = latestActive
                        dragMaskId = m.id
                        panLastNormX = ((start.x - rect.left) / rect.width.coerceAtLeast(1f)).coerceIn(0f, 1f)
                        panLastNormY = ((start.y - rect.top) / rect.height.coerceAtLeast(1f)).coerceIn(0f, 1f)

                        if (m.type == LocalMaskType.RADIAL) {
                            val cx = rect.left + m.centerX * rect.width
                            val cy = rect.top + m.centerY * rect.height
                            val rxSign = if (m.centerX + m.radiusX <= 0.96f) 1f else -1f
                            val rySign = if (m.centerY + m.radiusY <= 0.96f) 1f else -1f
                            val hx = rect.left + (m.centerX + rxSign * m.radiusX) * rect.width
                            val hy = rect.top + (m.centerY + rySign * m.radiusY) * rect.height

                            val dCenter = hypot(start.x - cx, start.y - cy)
                            val dRx = hypot(start.x - hx, start.y - cy)
                            val dRy = hypot(start.x - cx, start.y - hy)

                            activeHandle = when {
                                dRx <= hitSlopPx && dRx <= dCenter && dRx <= dRy -> MaskDragHandle.RADIAL_X
                                dRy <= hitSlopPx && dRy <= dCenter -> MaskDragHandle.RADIAL_Y
                                else -> MaskDragHandle.CENTER
                            }
                        } else {
                            val sx = rect.left + m.centerX * rect.width
                            val sy = rect.top + m.centerY * rect.height
                            val ex = rect.left + m.endX * rect.width
                            val ey = rect.top + m.endY * rect.height
                            val dStart = hypot(start.x - sx, start.y - sy)
                            val dEnd = hypot(start.x - ex, start.y - ey)

                            activeHandle = when {
                                dStart <= hitSlopPx && dStart <= dEnd -> MaskDragHandle.LINEAR_START
                                dEnd <= hitSlopPx -> MaskDragHandle.LINEAR_END
                                else -> MaskDragHandle.LINEAR_PAN
                            }
                        }
                    },
                    onDrag = { change, _ ->
                        val targetId = dragMaskId ?: return@detectDragGestures
                        if (activeHandle == MaskDragHandle.NONE) return@detectDragGestures
                        change.consume()
                        val bmp = latestBitmap
                        if (bmp.isRecycled) return@detectDragGestures
                        val rect = computeFitImageRect(size.width.toFloat(), size.height.toFloat(), bmp.width, bmp.height)
                        val nx = ((change.position.x - rect.left) / rect.width.coerceAtLeast(1f)).coerceIn(0f, 1f)
                        val ny = ((change.position.y - rect.top) / rect.height.coerceAtLeast(1f)).coerceIn(0f, 1f)

                        when (activeHandle) {
                            MaskDragHandle.CENTER -> {
                                latestUpdate(targetId, "mask_geom") { it.copy(centerX = nx, centerY = ny) }
                            }
                            MaskDragHandle.RADIAL_X -> {
                                latestUpdate(targetId, "mask_geom") {
                                    it.copy(radiusX = abs(nx - it.centerX).coerceIn(0.05f, 0.92f))
                                }
                            }
                            MaskDragHandle.RADIAL_Y -> {
                                latestUpdate(targetId, "mask_geom") {
                                    it.copy(radiusY = abs(ny - it.centerY).coerceIn(0.05f, 0.92f))
                                }
                            }
                            MaskDragHandle.LINEAR_START -> {
                                latestUpdate(targetId, "mask_geom") { it.copy(centerX = nx, centerY = ny) }
                            }
                            MaskDragHandle.LINEAR_END -> {
                                latestUpdate(targetId, "mask_geom") { it.copy(endX = nx, endY = ny) }
                            }
                            MaskDragHandle.LINEAR_PAN -> {
                                val dx = nx - panLastNormX
                                val dy = ny - panLastNormY
                                panLastNormX = nx
                                panLastNormY = ny
                                latestUpdate(targetId, "mask_geom") {
                                    it.copy(
                                        centerX = (it.centerX + dx).coerceIn(0f, 1f),
                                        centerY = (it.centerY + dy).coerceIn(0f, 1f),
                                        endX = (it.endX + dx).coerceIn(0f, 1f),
                                        endY = (it.endY + dy).coerceIn(0f, 1f)
                                    )
                                }
                            }
                            MaskDragHandle.NONE -> Unit
                        }
                    },
                    onDragEnd = {
                        activeHandle = MaskDragHandle.NONE
                        dragMaskId = null
                    },
                    onDragCancel = {
                        activeHandle = MaskDragHandle.NONE
                        dragMaskId = null
                    }
                )
            }
    ) {
        if (!showOverlay) return@Canvas
        val bmp = latestBitmap
        if (bmp.isRecycled) return@Canvas
        val rect = computeFitImageRect(size.width, size.height, bmp.width, bmp.height)

        for (m in latestMasks) {
            val isSel = (m.id == latestActive.id)
            val accent = when {
                !m.enabled -> Color(0x889CA3AF)
                m.inverted -> WarmAmber
                else -> PentaxGreen
            }
            val alpha = if (isSel) 0.92f else 0.35f

            if (m.type == LocalMaskType.RADIAL) {
                val cx = rect.left + m.centerX * rect.width
                val cy = rect.top + m.centerY * rect.height
                val rxPx = m.radiusX * rect.width
                val ryPx = m.radiusY * rect.height

                // Main ellipse outline
                drawOval(
                    color = accent.copy(alpha = alpha),
                    topLeft = Offset(cx - rxPx, cy - ryPx),
                    size = Size(rxPx * 2f, ryPx * 2f),
                    style = Stroke(width = if (isSel) 2.2f else 1.2f, pathEffect = dashEffect)
                )

                if (isSel) {
                    // Subtle outer feather falloff boundary
                    val fScale = 1f + m.feather * 0.35f
                    drawOval(
                        color = accent.copy(alpha = 0.32f),
                        topLeft = Offset(cx - rxPx * fScale, cy - ryPx * fScale),
                        size = Size(rxPx * 2f * fScale, ryPx * 2f * fScale),
                        style = Stroke(width = 1.2f, pathEffect = featherDashEffect)
                    )

                    // Edge resize handles (flip inward automatically near border so never clipped)
                    val rxSign = if (m.centerX + m.radiusX <= 0.96f) 1f else -1f
                    val rySign = if (m.centerY + m.radiusY <= 0.96f) 1f else -1f
                    val hx = cx + rxSign * rxPx
                    val hy = cy + rySign * ryPx

                    drawCircle(Color(0xE60A0B0E), radius = handleRadiusPx, center = Offset(hx, cy))
                    drawCircle(accent, radius = handleRadiusPx, center = Offset(hx, cy), style = Stroke(2.2f))

                    drawCircle(Color(0xE60A0B0E), radius = handleRadiusPx, center = Offset(cx, hy))
                    drawCircle(accent, radius = handleRadiusPx, center = Offset(cx, hy), style = Stroke(2.2f))
                }

                // Center pin
                drawCircle(Color(0xE60A0B0E), radius = if (isSel) handleRadiusPx + 1.5f else 5f, center = Offset(cx, cy))
                drawCircle(
                    color = if (isSel) Color.White else accent.copy(alpha = 0.7f),
                    radius = if (isSel) handleRadiusPx * 0.55f else 3f,
                    center = Offset(cx, cy)
                )
                drawCircle(accent.copy(alpha = alpha), radius = if (isSel) handleRadiusPx + 1.5f else 5f, center = Offset(cx, cy), style = Stroke(2f))
            } else {
                val sx = rect.left + m.centerX * rect.width
                val sy = rect.top + m.centerY * rect.height
                val ex = rect.left + m.endX * rect.width
                val ey = rect.top + m.endY * rect.height
                val vx = ex - sx
                val vy = ey - sy
                val len = hypot(vx, vy).coerceAtLeast(1f)
                // Unit perpendicular vector for gradient plane lines
                val pxUnit = -vy / len
                val pyUnit = vx / len
                val span = min(rect.width, rect.height) * 0.45f

                // Gradient vector axis
                drawLine(
                    color = accent.copy(alpha = alpha),
                    start = Offset(sx, sy),
                    end = Offset(ex, ey),
                    strokeWidth = if (isSel) 2.2f else 1.2f
                )

                if (isSel) {
                    val mx = (sx + ex) * 0.5f
                    val my = (sy + ey) * 0.5f
                    // Start (100% effect) & End (0% effect) parallel boundary lines
                    drawLine(
                        color = accent.copy(alpha = 0.65f),
                        start = Offset(sx - pxUnit * span, sy - pyUnit * span),
                        end = Offset(sx + pxUnit * span, sy + pyUnit * span),
                        strokeWidth = 1.6f,
                        pathEffect = dashEffect
                    )
                    drawLine(
                        color = accent.copy(alpha = 0.35f),
                        start = Offset(mx - pxUnit * span * 0.7f, my - pyUnit * span * 0.7f),
                        end = Offset(mx + pxUnit * span * 0.7f, my + pyUnit * span * 0.7f),
                        strokeWidth = 1.1f,
                        pathEffect = featherDashEffect
                    )
                    drawLine(
                        color = Color.White.copy(alpha = 0.55f),
                        start = Offset(ex - pxUnit * span, ey - pyUnit * span),
                        end = Offset(ex + pxUnit * span, ey + pyUnit * span),
                        strokeWidth = 1.4f,
                        pathEffect = dashEffect
                    )
                }

                // Start handle (solid = 100% effect zone)
                drawCircle(accent.copy(alpha = alpha), radius = if (isSel) handleRadiusPx + 1f else 4.5f, center = Offset(sx, sy))
                drawCircle(Color.White.copy(alpha = alpha), radius = if (isSel) handleRadiusPx + 1f else 4.5f, center = Offset(sx, sy), style = Stroke(1.8f))

                // End handle (hollow = 0% falloff edge)
                if (isSel) {
                    drawCircle(Color(0xE60A0B0E), radius = handleRadiusPx, center = Offset(ex, ey))
                    drawCircle(Color.White, radius = handleRadiusPx, center = Offset(ex, ey), style = Stroke(2.2f))
                }
            }
        }
    }
}

/**
 * Photographer-Controlled Local Mask Panel embedded as a clean sub-tab inside PsColorGradingPanel.
 */
@Composable
internal fun LocalMaskPanel(
    state: WatermarkEditorState,
    viewModel: MainViewModel
) {
    val masks = state.postTone.localMasks
    val activeMask = masks.firstOrNull { it.id == state.selectedLocalMaskId } ?: masks.lastOrNull()
    val canAddMore = masks.size < LocalMaskItem.MAX_MASKS

    Column(verticalArrangement = Arrangement.spacedBy(9.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Box(
                modifier = Modifier
                    .weight(1f)
                    .clip(RoundedCornerShape(9.dp))
                    .background(if (canAddMore) PentaxGreen.copy(alpha = 0.18f) else ObsidianBg)
                    .border(0.6.dp, if (canAddMore) PentaxGreen else HairlineBorder, RoundedCornerShape(9.dp))
                    .clickable(enabled = canAddMore) { viewModel.addLocalMask(LocalMaskType.RADIAL) }
                    .padding(vertical = 7.dp),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = "+ 径向蒙版",
                    color = if (canAddMore) PentaxGreen else InkSecondary,
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Bold
                )
            }
            Box(
                modifier = Modifier
                    .weight(1f)
                    .clip(RoundedCornerShape(9.dp))
                    .background(if (canAddMore) WarmAmber.copy(alpha = 0.16f) else ObsidianBg)
                    .border(0.6.dp, if (canAddMore) WarmAmber else HairlineBorder, RoundedCornerShape(9.dp))
                    .clickable(enabled = canAddMore) { viewModel.addLocalMask(LocalMaskType.LINEAR) }
                    .padding(vertical = 7.dp),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = "+ 线性渐变",
                    color = if (canAddMore) WarmAmber else InkSecondary,
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Bold
                )
            }
            if (masks.isNotEmpty()) {
                Box(
                    modifier = Modifier
                        .clip(RoundedCornerShape(9.dp))
                        .background(if (state.showLocalMaskOverlay) MatteCard else ObsidianBg)
                        .border(0.6.dp, if (state.showLocalMaskOverlay) PentaxGreen.copy(alpha = 0.6f) else HairlineBorder, RoundedCornerShape(9.dp))
                        .clickable { viewModel.toggleLocalMaskOverlay() }
                        .padding(horizontal = 9.dp, vertical = 7.dp)
                ) {
                    Text(
                        text = if (state.showLocalMaskOverlay) "隐藏线框" else "显示线框",
                        color = if (state.showLocalMaskOverlay) PentaxGreen else InkSecondary,
                        fontSize = 10.sp,
                        fontWeight = FontWeight.Medium
                    )
                }
            }
        }

        if (masks.isEmpty()) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(11.dp))
                    .background(MatteCard)
                    .border(0.5.dp, HairlineBorder, RoundedCornerShape(11.dp))
                    .padding(horizontal = 12.dp, vertical = 10.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                Text("摄影师自主控制局部光影（最多叠加 4 层）", color = InkPrimary, fontSize = 11.sp, fontWeight = FontWeight.SemiBold)
                Text(
                    text = "• 径向蒙版：拖动圆心定位主体，拖动边缘绿点调整横纵范围；点「反选」即可压暗环境衬托主体。\n• 线性渐变：拖动实心起点与空心终点控制天空/前景的平滑压暗或冷暖过渡。\n• 全程线性光 + BT.709 亮度保护，36.4MP 全分辨率导出 100% 一致。",
                    color = InkSecondary,
                    fontSize = 10.sp,
                    lineHeight = 15.sp
                )
            }
        } else {
            LazyRow(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                itemsIndexed(masks, key = { _, m -> m.id }) { idx, m ->
                    val sel = (m.id == activeMask?.id)
                    val accent = if (m.inverted) WarmAmber else PentaxGreen
                    Row(
                        modifier = Modifier
                            .clip(RoundedCornerShape(9.dp))
                            .background(if (sel) accent.copy(alpha = 0.20f) else MatteCard)
                            .border(0.7.dp, if (sel) accent else HairlineBorder, RoundedCornerShape(9.dp))
                            .clickable { viewModel.selectLocalMask(m.id) }
                            .padding(horizontal = 9.dp, vertical = 6.dp),
                        horizontalArrangement = Arrangement.spacedBy(5.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Box(
                            modifier = Modifier
                                .size(6.dp)
                                .clip(CircleShape)
                                .background(if (!m.enabled) InkSecondary.copy(alpha = 0.4f) else if (!m.isIdentity) accent else InkSecondary)
                        )
                        Text(
                            text = buildString {
                                append(if (m.type == LocalMaskType.RADIAL) "径向 ${idx + 1}" else "渐变 ${idx + 1}")
                                if (m.inverted) append("·反")
                            },
                            color = if (sel) accent else InkPrimary,
                            fontSize = 11.sp,
                            fontWeight = if (sel) FontWeight.Bold else FontWeight.Medium
                        )
                    }
                }
                if (masks.size >= 2) {
                    item {
                        Text(
                            text = "清空全部",
                            color = PentaxRed,
                            fontSize = 10.sp,
                            modifier = Modifier
                                .clip(RoundedCornerShape(8.dp))
                                .background(PentaxRed.copy(alpha = 0.14f))
                                .clickable { viewModel.clearAllLocalMasks() }
                                .padding(horizontal = 8.dp, vertical = 6.dp)
                        )
                    }
                }
            }

            if (activeMask != null) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Box(
                        modifier = Modifier
                            .clip(RoundedCornerShape(8.dp))
                            .background(if (activeMask.enabled) PentaxGreen.copy(alpha = 0.18f) else ObsidianBg)
                            .border(0.5.dp, if (activeMask.enabled) PentaxGreen else HairlineBorder, RoundedCornerShape(8.dp))
                            .clickable {
                                viewModel.updateLocalMask(activeMask.id, "mask_toggle") { it.copy(enabled = !it.enabled) }
                            }
                            .padding(horizontal = 9.dp, vertical = 5.dp)
                    ) {
                        Text(
                            text = if (activeMask.enabled) "已启用" else "已关闭",
                            color = if (activeMask.enabled) PentaxGreen else InkSecondary,
                            fontSize = 10.sp,
                            fontWeight = FontWeight.SemiBold
                        )
                    }
                    Box(
                        modifier = Modifier
                            .clip(RoundedCornerShape(8.dp))
                            .background(if (activeMask.inverted) WarmAmber.copy(alpha = 0.22f) else ObsidianBg)
                            .border(0.5.dp, if (activeMask.inverted) WarmAmber else HairlineBorder, RoundedCornerShape(8.dp))
                            .clickable {
                                viewModel.updateLocalMask(activeMask.id, "mask_invert") { it.copy(inverted = !it.inverted) }
                            }
                            .padding(horizontal = 9.dp, vertical = 5.dp)
                    ) {
                        Text(
                            text = if (activeMask.inverted) "反选：作用于外部" else "正向：作用于内部",
                            color = if (activeMask.inverted) WarmAmber else InkPrimary,
                            fontSize = 10.sp,
                            fontWeight = FontWeight.Medium
                        )
                    }
                    Spacer(Modifier.weight(1f))
                    Text(
                        text = "归零参数",
                        color = InkSecondary,
                        fontSize = 10.sp,
                        modifier = Modifier
                            .clip(RoundedCornerShape(7.dp))
                            .background(ObsidianBg)
                            .border(0.5.dp, HairlineBorder, RoundedCornerShape(7.dp))
                            .clickable {
                                viewModel.updateLocalMask(activeMask.id, "mask_reset") {
                                    it.copy(
                                        exposureEv = 0f,
                                        highlights = 0f,
                                        shadows = 0f,
                                        temperature = 0f,
                                        saturation = 0f,
                                        clarity = 0f
                                    )
                                }
                            }
                            .padding(horizontal = 7.dp, vertical = 5.dp)
                    )
                    Text(
                        text = "删除",
                        color = PentaxRed,
                        fontSize = 10.sp,
                        fontWeight = FontWeight.SemiBold,
                        modifier = Modifier
                            .clip(RoundedCornerShape(7.dp))
                            .background(PentaxRed.copy(alpha = 0.14f))
                            .clickable { viewModel.removeLocalMask(activeMask.id) }
                            .padding(horizontal = 7.dp, vertical = 5.dp)
                    )
                }

                HorizontalDivider(thickness = 0.5.dp, color = SubtleDivider)

                DarkroomSliderCard(
                    label = "羽化过渡 (Feather)",
                    valueLabel = "${(activeMask.feather * 100f).toInt()}%",
                    value = activeMask.feather,
                    range = 0.05f..1f,
                    defaultValue = if (activeMask.type == LocalMaskType.RADIAL) 0.58f else 0.72f
                ) { v ->
                    viewModel.updateLocalMask(activeMask.id, "mask_feather") { it.copy(feather = v) }
                }

                DarkroomSliderCard(
                    label = "局部曝光 (Exposure · 线性光)",
                    valueLabel = "${"%+.2f".format(activeMask.exposureEv)} EV",
                    value = activeMask.exposureEv,
                    range = -2f..2f
                ) { v ->
                    viewModel.updateLocalMask(activeMask.id, "mask_ev") { it.copy(exposureEv = v) }
                }

                DarkroomSliderCard(
                    label = "局部高光 (Highlights · 保留纯白锚点)",
                    valueLabel = "${"%+.0f".format(activeMask.highlights * 100f)}",
                    value = activeMask.highlights,
                    range = -1f..1f
                ) { v ->
                    viewModel.updateLocalMask(activeMask.id, "mask_hi") { it.copy(highlights = v) }
                }

                DarkroomSliderCard(
                    label = "局部阴影 (Shadows)",
                    valueLabel = "${"%+.0f".format(activeMask.shadows * 100f)}",
                    value = activeMask.shadows,
                    range = -1f..1f
                ) { v ->
                    viewModel.updateLocalMask(activeMask.id, "mask_sh") { it.copy(shadows = v) }
                }

                DarkroomSliderCard(
                    label = "局部色温 (Temp · 冷蓝 ↔ 暖光)",
                    valueLabel = "${"%+.0f".format(activeMask.temperature * 100f)}",
                    value = activeMask.temperature,
                    range = -1f..1f
                ) { v ->
                    viewModel.updateLocalMask(activeMask.id, "mask_temp") { it.copy(temperature = v) }
                }

                DarkroomSliderCard(
                    label = "局部饱和度 (Saturation · 护色保亮度)",
                    valueLabel = "${"%+.0f".format(activeMask.saturation * 100f)}",
                    value = activeMask.saturation,
                    range = -1f..1f
                ) { v ->
                    viewModel.updateLocalMask(activeMask.id, "mask_sat") { it.copy(saturation = v) }
                }

                DarkroomSliderCard(
                    label = "局部清晰度 (Clarity · 局部质感)",
                    valueLabel = "${"%+.0f".format(activeMask.clarity * 100f)}",
                    value = activeMask.clarity,
                    range = -1f..1f
                ) { v ->
                    viewModel.updateLocalMask(activeMask.id, "mask_clarity") { it.copy(clarity = v) }
                }
            }
        }
    }
}
