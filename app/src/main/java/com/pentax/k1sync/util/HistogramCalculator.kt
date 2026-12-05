package com.pentax.k1sync.util

import android.graphics.Bitmap
import com.pentax.k1sync.model.HistogramData
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlin.math.max
import kotlin.math.roundToInt

object HistogramCalculator {

    suspend fun compute(bitmap: Bitmap, bins: Int = 64): HistogramData = withContext(Dispatchers.Default) {
        if (bitmap.isRecycled || bitmap.width <= 0 || bitmap.height <= 0) {
            return@withContext HistogramData(
                luma = FloatArray(bins),
                red = FloatArray(bins),
                green = FloatArray(bins),
                blue = FloatArray(bins)
            )
        }
        val sampleW = 160
        val sampleH = (bitmap.height.toFloat() / bitmap.width.coerceAtLeast(1) * sampleW)
            .toInt().coerceIn(60, 220)
        val scaled = Bitmap.createScaledBitmap(bitmap, sampleW, sampleH, false)
        val pixels = IntArray(sampleW * sampleH)
        scaled.getPixels(pixels, 0, sampleW, 0, 0, sampleW, sampleH)
        if (scaled !== bitmap) scaled.recycle()

        val luma = IntArray(bins)
        val red = IntArray(bins)
        val green = IntArray(bins)
        val blue = IntArray(bins)
        val luma256 = IntArray(256)
        var clipHighCount = 0
        var clipSingleHighCount = 0
        var clipLowCount = 0

        for (px in pixels) {
            val r = (px shr 16) and 0xFF
            val g = (px shr 8) and 0xFF
            val b = px and 0xFF
            val y = (0.2126f * r + 0.7152f * g + 0.0722f * b).toInt().coerceIn(0, 255)
            luma256[y]++
            luma[(y * bins / 256).coerceIn(0, bins - 1)]++
            red[(r * bins / 256).coerceIn(0, bins - 1)]++
            green[(g * bins / 256).coerceIn(0, bins - 1)]++
            blue[(b * bins / 256).coerceIn(0, bins - 1)]++

            if (r >= 252 && g >= 252 && b >= 252) {
                clipHighCount++
            } else if (max(r, max(g, b)) >= 253) {
                clipSingleHighCount++
            } else if (r <= 3 && g <= 3 && b <= 3) {
                clipLowCount++
            }
        }

        val total = pixels.size.coerceAtLeast(1)
        val p05 = percentileFrom256(luma256, total, 0.05f)
        val p50 = percentileFrom256(luma256, total, 0.50f)
        val p95 = percentileFrom256(luma256, total, 0.95f)
        val toneKeyLabel = classifyAnselZoneKey(p05, p50, p95)

        var interiorMax = 1
        for (i in 1 until (bins - 1)) {
            interiorMax = max(interiorMax, max(max(luma[i], red[i]), max(green[i], blue[i])))
        }
        val edgeMax = max(
            max(max(luma[0], red[0]), max(green[0], blue[0])),
            max(max(luma[bins - 1], red[bins - 1]), max(green[bins - 1], blue[bins - 1]))
        )
        val normMax = if (interiorMax > 4) {
            max(interiorMax, edgeMax / 3).coerceAtLeast(1).toFloat()
        } else {
            max(interiorMax, edgeMax).coerceAtLeast(1).toFloat()
        }

        HistogramData(
            luma = FloatArray(bins) { (luma[it] / normMax).coerceIn(0f, 1f) },
            red = FloatArray(bins) { (red[it] / normMax).coerceIn(0f, 1f) },
            green = FloatArray(bins) { (green[it] / normMax).coerceIn(0f, 1f) },
            blue = FloatArray(bins) { (blue[it] / normMax).coerceIn(0f, 1f) },
            toneKeyLabel = toneKeyLabel,
            clipHighPct = clipHighCount * 100f / total,
            clipLowPct = clipLowCount * 100f / total,
            singleChannelClipPct = clipSingleHighCount * 100f / total
        )
    }

    private fun percentileFrom256(hist: IntArray, total: Int, fraction: Float): Int {
        val target = (total * fraction).toInt().coerceIn(0, total - 1)
        var acc = 0
        for (i in 0..255) {
            acc += hist[i]
            if (acc > target) return i
        }
        return 255
    }

    /**
     * Classifies the image according to Ansel Adams' Ten-Zone System (Z0–Z10):
     * - Key (高/中/低) from median brightness p50
     * - Dynamic span (长/中/短调) from effective 5%–95% tonal range
     */
    private fun classifyAnselZoneKey(p05: Int, p50: Int, p95: Int): String {
        val span = (p95 - p05).coerceAtLeast(0)
        val medZone = (p50 / 25.5f).roundToInt().coerceIn(0, 10)
        val toneType = when {
            p05 <= 18 && p95 >= 236 && p50 in 92..162 -> "全长调"
            else -> {
                val height = when {
                    p50 >= 165 -> "高"
                    p50 <= 90 -> "低"
                    else -> "中"
                }
                val range = when {
                    span >= 192 -> "长调"
                    span <= 112 -> "短调"
                    else -> "中调"
                }
                "$height$range"
            }
        }
        return "$toneType · Z$medZone"
    }
}
