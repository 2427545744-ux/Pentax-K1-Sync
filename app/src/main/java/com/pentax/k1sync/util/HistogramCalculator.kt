package com.pentax.k1sync.util

import android.graphics.Bitmap
import com.pentax.k1sync.model.HistogramData
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlin.math.max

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

        for (px in pixels) {
            val r = (px shr 16) and 0xFF
            val g = (px shr 8) and 0xFF
            val b = px and 0xFF
            val y = (0.2126f * r + 0.7152f * g + 0.0722f * b).toInt().coerceIn(0, 255)
            luma[(y * bins / 256).coerceIn(0, bins - 1)]++
            red[(r * bins / 256).coerceIn(0, bins - 1)]++
            green[(g * bins / 256).coerceIn(0, bins - 1)]++
            blue[(b * bins / 256).coerceIn(0, bins - 1)]++
        }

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
            blue = FloatArray(bins) { (blue[it] / normMax).coerceIn(0f, 1f) }
        )
    }
}
