package com.pentax.k1sync.viewmodel

import android.graphics.Bitmap
import com.pentax.k1sync.image.CropStraightenConfig
import com.pentax.k1sync.image.CubeLutEngine
import com.pentax.k1sync.image.ImageCropStraighten
import com.pentax.k1sync.image.LutPreset
import com.pentax.k1sync.image.PostDarkroomAdjuster
import com.pentax.k1sync.image.PostToneConfig
import com.pentax.k1sync.spektra.SpektraNativeBridge
import com.pentax.k1sync.watermark.PentaxWatermarkRenderer
import com.pentax.k1sync.watermark.WatermarkConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlin.math.roundToInt

/**
 * Unified, stateless Darkroom Rendering Engine shared identically across:
 *   1. Live Interactive Preview (1600px / 1800px)
 *   2. 2800px HD Inspection & Split-Wiper
 *   3. 2400px Color-Managed Sharing
 *   4. 36.4MP Full-Resolution Single Export
 *   5. Camera / Local Batch Darkroom & Transfer-Queue Auto-Watermark
 *
 * Guarantees a single source of truth for Mired 85B pre-emulsion WB, Push/Pull photochemistry,
 * deterministic Viewing-Surround Adaptation, Crop/Straighten, PS Color Grading, and Watermarking.
 */
object DarkroomPipelineEngine {

    fun scaleBitmapToMaxEdge(src: Bitmap, maxLongEdge: Int): Bitmap {
        val longEdge = maxOf(src.width, src.height)
        if (longEdge <= maxLongEdge) return src
        val scale = maxLongEdge.toFloat() / longEdge.toFloat()
        val dstW = (src.width * scale).roundToInt().coerceAtLeast(16)
        val dstH = (src.height * scale).roundToInt().coerceAtLeast(16)
        return Bitmap.createScaledBitmap(src, dstW, dstH, true)
    }

    /**
     * Optical pre-emulsion Wratten 85B white-balance shift for 14-bit RAW on Tungsten cinema stocks:
     * Because the K-1 already balanced scene light near D65, a restrained +24 Mired warming shift
     * BEFORE 3200K emulsion exposure neutralizes cyan-blue cast while keeping paper whites clean.
     */
    fun resolveEffectiveRawWb(state: WatermarkEditorState): Triple<Boolean, Float, Float> {
        val p = state.spektraParams
        val baseK = if (p.rawCustomWb) p.rawTempKelvin else state.asShotTempKelvin
        val baseT = if (p.rawCustomWb) p.rawTint else state.asShotTint
        if (!state.isRawSource || !p.tungsten85bActive) {
            return Triple(p.rawCustomWb, baseK, baseT)
        }
        val mired0 = 1_000_000f / baseK.coerceIn(2200f, 12000f)
        val warmedK = (1_000_000f / (mired0 - 24f).coerceAtLeast(88f)).coerceIn(2400f, 11000f)
        val warmedT = (baseT + 2.5f).coerceIn(-100f, 100f)
        return Triple(true, warmedK, warmedT)
    }

    /**
     * Couples realistic film photochemistry into linear-light finishing identically across preview, export & batch:
     * - Wratten 85B: on 14-bit RAW it ran pre-emulsion in LibRaw; on JPG it applies a calibrated +0.22 temp / +0.03 tint shift.
     * - Push (+1/+2): steeper H&D contrast, firmer blacks, gentle highlight restraint.
     * - Pull (-1): softer contrast, lifted open shadows, silky highlight roll-off.
     */
    fun resolveEffectivePostTone(state: WatermarkEditorState): PostToneConfig {
        if (state.colorGradeMode != ColorGradeMode.SPEKTRA_DARKROOM) return state.postTone
        val spkP = state.spektraParams
        val needJpg85b = spkP.tungsten85bActive && !state.isRawSource
        val pushStops = spkP.pushPullStops.coerceIn(-1, 2)
        if (!needJpg85b && pushStops == 0) return state.postTone

        val pushF = pushStops.toFloat()
        val addTemp = if (needJpg85b) 0.22f else 0f
        val addTint = if (needJpg85b) 0.03f else 0f
        val addContrast = pushF * 0.12f
        val addBlacks = if (pushStops > 0) -pushF * 0.07f else 0f
        val addShadows = if (pushStops < 0) 0.10f else 0f
        val addHighlights = if (pushStops < 0) -0.08f else if (pushStops > 0) -pushF * 0.04f else 0f

        return state.postTone.copy(
            temperature = (state.postTone.temperature + addTemp).coerceIn(-1f, 1f),
            tint = (state.postTone.tint + addTint).coerceIn(-1f, 1f),
            contrast = (state.postTone.contrast + addContrast).coerceIn(-1f, 1f),
            blacks = (state.postTone.blacks + addBlacks).coerceIn(-1f, 1f),
            shadows = (state.postTone.shadows + addShadows).coerceIn(-1f, 1f),
            highlights = (state.postTone.highlights + addHighlights).coerceIn(-1f, 1f)
        )
    }

    /**
     * Renders a full-quality SpektraLab darkroom bitmap (both 14-bit RAW and sRGB Bitmap paths)
     * with deterministic Viewing-Surround Adaptation and full-frame Light Leak parity.
     */
    suspend fun renderSpektraExportBitmap(
        state: WatermarkEditorState,
        overrideSourceBitmap: Bitmap? = null,
        exportMaxEdgeOverride: Int? = null,
        paramsJsonOverride: String? = null,
        onStatus: (String) -> Unit = {}
    ): Result<Bitmap> = withContext(Dispatchers.IO) {
        val p = state.spektraParams
        val surroundMode = p.resolveViewingSurroundMode()
        val paramsJson = paramsJsonOverride ?: p.toEngineJson()

        if (state.isRawSource && !state.sourceRawPath.isNullOrBlank()) {
            val maxEdgePx = exportMaxEdgeOverride ?: if (state.config.highQualityExport) 0 else 2560
            onStatus(
                if (maxEdgePx > 0) "LibRaw 14-bit 高清暗房演算中 (${maxEdgePx}px)..."
                else "LibRaw 全分辨率 14-bit 分带暗房渲染中..."
            )
            val (expRawUseWb, expRawK, expRawT) = resolveEffectiveRawWb(state)
            val outBmp = SpektraNativeBridge.nativeRenderRawFullTiled(
                filePath = state.sourceRawPath,
                useHeadroom = false,
                useCustomWb = expRawUseWb,
                tempKelvin = expRawK.toDouble(),
                tint = expRawT.toDouble(),
                maxLongEdge = maxEdgePx,
                paramsJson = paramsJson,
                surroundMode = surroundMode
            )
            if (outBmp != null) {
                Result.success(outBmp)
            } else {
                val err = SpektraNativeBridge.nativeGetLastError().ifBlank { "全分辨率暗房渲染失败" }
                Result.failure(IllegalStateException(err))
            }
        } else {
            val baseBmp = overrideSourceBitmap ?: state.sourceBitmap
                ?: return@withContext Result.failure(IllegalStateException("无可用源图像"))
            val targetBmp = when {
                exportMaxEdgeOverride != null -> scaleBitmapToMaxEdge(baseBmp, exportMaxEdgeOverride)
                !state.config.highQualityExport -> scaleBitmapToMaxEdge(baseBmp, 2560)
                else -> baseBmp
            }
            onStatus("81 波长全分辨率分带渲染中 (${targetBmp.width}×${targetBmp.height})...")
            val outBmp = try {
                SpektraNativeBridge.nativeRenderBitmapFullTiled(targetBmp, paramsJson, surroundMode)
            } finally {
                if (targetBmp !== baseBmp) targetBmp.recycle()
            }
            if (outBmp != null) {
                Result.success(outBmp)
            } else {
                val err = SpektraNativeBridge.nativeGetLastError().ifBlank { "暗房分带渲染失败" }
                Result.failure(IllegalStateException(err))
            }
        }
    }

    /**
     * Unified finishing pass for any batch or transfer-queue image (Spektra or 3D LUT -> Crop -> PS Color -> Watermark).
     * Returns null if Spektra rendering fails (never silently falls back to an ungraded image).
     * Caller owns recycling the returned Bitmap when it differs from `sourceBitmap`.
     */
    suspend fun renderBatchBitmap(
        sourceBitmap: Bitmap,
        useSpektra: Boolean,
        batchSpektraJson: String,
        surroundMode: Int,
        lutPreset: LutPreset,
        lutIntensity: Float,
        cropConfig: CropStraightenConfig,
        effectivePostTone: PostToneConfig,
        watermarkConfig: WatermarkConfig,
        maxLongEdge: Int?
    ): Bitmap? {
        val working = if (maxLongEdge != null) scaleBitmapToMaxEdge(sourceBitmap, maxLongEdge) else sourceBitmap
        var current: Bitmap = working
        try {
            val graded: Bitmap = if (useSpektra) {
                SpektraNativeBridge.nativeRenderBitmapFullTiled(working, batchSpektraJson, surroundMode)
                    ?: run {
                        if (working !== sourceBitmap && !working.isRecycled) working.recycle()
                        return null
                    }
            } else {
                CubeLutEngine.applyLut(working, lutPreset, lutIntensity)
            }
            if (current !== sourceBitmap && graded !== current && !current.isRecycled) current.recycle()
            current = graded

            val cropped = ImageCropStraighten.apply(current, cropConfig)
            if (current !== sourceBitmap && cropped !== current && !current.isRecycled) current.recycle()
            current = cropped

            val toned = PostDarkroomAdjuster.apply(
                source = current,
                tone = effectivePostTone,
                showVintageDate = watermarkConfig.showVintageDateImprint,
                dateStringRaw = watermarkConfig.dateTime
            )
            if (current !== sourceBitmap && toned !== current && !current.isRecycled) current.recycle()
            current = toned

            val finalBmp = if (watermarkConfig.watermarkEnabled) {
                val marked = PentaxWatermarkRenderer.render(current, watermarkConfig, maxLongEdge = null)
                if (current !== sourceBitmap && marked !== current && !current.isRecycled) current.recycle()
                marked
            } else {
                current
            }
            return finalBmp
        } catch (t: Throwable) {
            if (current !== sourceBitmap && !current.isRecycled) current.recycle()
            throw t
        }
    }
}
