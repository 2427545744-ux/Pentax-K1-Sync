package com.pentax.k1sync.image

import android.graphics.Bitmap
import org.json.JSONObject
import java.util.Locale
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sqrt

enum class LocalMaskType(val label: String) {
    RADIAL("径向蒙版"),
    LINEAR("线性渐变")
}

/**
 * Photographer-controlled local darkroom mask evaluated directly inside PostDarkroomAdjuster's
 * streaming strip pass for zero full-frame RAM overhead and 100% 36.4MP export parity.
 * All coordinates are normalized [0f..1f] relative to the cropped image canvas.
 */
data class LocalMaskItem(
    val id: String,
    val type: LocalMaskType = LocalMaskType.RADIAL,
    val enabled: Boolean = true,
    val inverted: Boolean = false,
    val centerX: Float = 0.50f,
    val centerY: Float = 0.50f,
    val radiusX: Float = 0.28f,
    val radiusY: Float = 0.28f,
    val endX: Float = 0.50f,
    val endY: Float = 0.58f,
    val feather: Float = 0.55f,
    val exposureEv: Float = 0f,
    val highlights: Float = 0f,
    val shadows: Float = 0f,
    val temperature: Float = 0f,
    val saturation: Float = 0f,
    val clarity: Float = 0f
) {
    val hasToneOrColorChange: Boolean
        get() = abs(exposureEv) >= 0.01f ||
            abs(highlights) >= 0.01f ||
            abs(shadows) >= 0.01f ||
            abs(temperature) >= 0.01f ||
            abs(saturation) >= 0.01f

    val hasClarityChange: Boolean
        get() = abs(clarity) >= 0.01f

    val isIdentity: Boolean
        get() = !enabled || (!hasToneOrColorChange && !hasClarityChange)

    fun toJson(): JSONObject = JSONObject().apply {
        put("id", id)
        put("type", type.name)
        put("enabled", enabled)
        put("inverted", inverted)
        put("centerX", centerX.toDouble())
        put("centerY", centerY.toDouble())
        put("radiusX", radiusX.toDouble())
        put("radiusY", radiusY.toDouble())
        put("endX", endX.toDouble())
        put("endY", endY.toDouble())
        put("feather", feather.toDouble())
        put("exposureEv", exposureEv.toDouble())
        put("highlights", highlights.toDouble())
        put("shadows", shadows.toDouble())
        put("temperature", temperature.toDouble())
        put("saturation", saturation.toDouble())
        put("clarity", clarity.toDouble())
    }

    companion object {
        const val MAX_MASKS = 4

        fun defaultRadial(id: String): LocalMaskItem = LocalMaskItem(
            id = id,
            type = LocalMaskType.RADIAL,
            centerX = 0.50f,
            centerY = 0.48f,
            radiusX = 0.28f,
            radiusY = 0.28f,
            feather = 0.58f
        )

        fun defaultLinear(id: String): LocalMaskItem = LocalMaskItem(
            id = id,
            type = LocalMaskType.LINEAR,
            centerX = 0.50f,
            centerY = 0.10f,
            endX = 0.50f,
            endY = 0.52f,
            feather = 0.72f
        )

        fun fromJson(obj: JSONObject?): LocalMaskItem? {
            if (obj == null) return null
            val id = obj.optString("id").ifBlank { "mask_${System.nanoTime()}" }
            val type = LocalMaskType.entries.firstOrNull { it.name == obj.optString("type") } ?: LocalMaskType.RADIAL
            return LocalMaskItem(
                id = id,
                type = type,
                enabled = obj.optBoolean("enabled", true),
                inverted = obj.optBoolean("inverted", false),
                centerX = obj.optDouble("centerX", 0.50).toFloat().coerceIn(0f, 1f),
                centerY = obj.optDouble("centerY", 0.50).toFloat().coerceIn(0f, 1f),
                radiusX = obj.optDouble("radiusX", 0.28).toFloat().coerceIn(0.04f, 0.95f),
                radiusY = obj.optDouble("radiusY", 0.28).toFloat().coerceIn(0.04f, 0.95f),
                endX = obj.optDouble("endX", 0.50).toFloat().coerceIn(0f, 1f),
                endY = obj.optDouble("endY", 0.58).toFloat().coerceIn(0f, 1f),
                feather = obj.optDouble("feather", 0.55).toFloat().coerceIn(0.05f, 1f),
                exposureEv = obj.optDouble("exposureEv", 0.0).toFloat().coerceIn(-2f, 2f),
                highlights = obj.optDouble("highlights", 0.0).toFloat().coerceIn(-1f, 1f),
                shadows = obj.optDouble("shadows", 0.0).toFloat().coerceIn(-1f, 1f),
                temperature = obj.optDouble("temperature", 0.0).toFloat().coerceIn(-1f, 1f),
                saturation = obj.optDouble("saturation", 0.0).toFloat().coerceIn(-1f, 1f),
                clarity = obj.optDouble("clarity", 0.0).toFloat().coerceIn(-1f, 1f)
            )
        }
    }
}

/**
 * Clean linear-light + BT.709 luminance-preserving local mask math.
 * Avoids sRGB saturation blow-up, muddy highlight greys, and HSV dark-blue halos.
 */
object LocalMaskProcessor {

    private const val LUT_SIZE = 1024

    private val srgbToLinLut: FloatArray = FloatArray(LUT_SIZE + 1) { i ->
        val c = i.toFloat() / LUT_SIZE.toFloat()
        if (c <= 0.04045f) c / 12.92f else ((c + 0.055f) / 1.055f).pow(2.4f)
    }

    private val linToSrgbLut: FloatArray = FloatArray(LUT_SIZE + 1) { i ->
        val c = i.toFloat() / LUT_SIZE.toFloat()
        if (c <= 0.0031308f) 12.92f * c else (1.055f * c.pow(1f / 2.4f) - 0.055f).coerceIn(0f, 1f)
    }

    class PreparedMask(
        val isRadial: Boolean,
        val inverted: Boolean,
        val cx: Float,
        val cy: Float,
        val invRx: Float,
        val invRy: Float,
        val dirX: Float,
        val dirY: Float,
        val invLenSq: Float,
        val radialInner: Float,
        val radialOuter: Float,
        val linearEdge0: Float,
        val linearEdge1: Float,
        val exposureEv: Float,
        val highlights: Float,
        val shadows: Float,
        val temperature: Float,
        val saturation: Float,
        val clarity: Float
    )

    fun prepare(masks: List<LocalMaskItem>): List<PreparedMask> {
        if (masks.isEmpty()) return emptyList()
        val active = ArrayList<PreparedMask>(masks.size)
        for (m in masks) {
            if (m.isIdentity) continue
            val cx = m.centerX.coerceIn(0f, 1f)
            val cy = m.centerY.coerceIn(0f, 1f)
            val rx = m.radiusX.coerceIn(0.04f, 0.95f)
            val ry = m.radiusY.coerceIn(0.04f, 0.95f)
            val ex = m.endX.coerceIn(0f, 1f)
            val ey = m.endY.coerceIn(0f, 1f)
            val dx = ex - cx
            val dy = ey - cy
            val lenSq = (dx * dx + dy * dy).coerceAtLeast(1e-4f)
            val feather = m.feather.coerceIn(0.05f, 1f)
            val radialInner = (1f - feather * 0.85f).coerceIn(0.02f, 0.96f)
            val radialOuter = 1f + feather * 0.35f
            val halfSpan = 0.5f * feather.coerceIn(0.12f, 1f)
            active.add(
                PreparedMask(
                    isRadial = (m.type == LocalMaskType.RADIAL),
                    inverted = m.inverted,
                    cx = cx,
                    cy = cy,
                    invRx = 1f / rx,
                    invRy = 1f / ry,
                    dirX = dx,
                    dirY = dy,
                    invLenSq = 1f / lenSq,
                    radialInner = radialInner,
                    radialOuter = radialOuter,
                    linearEdge0 = 0.5f - halfSpan,
                    linearEdge1 = 0.5f + halfSpan,
                    exposureEv = m.exposureEv.coerceIn(-2f, 2f),
                    highlights = m.highlights.coerceIn(-1f, 1f),
                    shadows = m.shadows.coerceIn(-1f, 1f),
                    temperature = m.temperature.coerceIn(-1f, 1f),
                    saturation = m.saturation.coerceIn(-1f, 1f),
                    clarity = m.clarity.coerceIn(-1f, 1f)
                )
            )
            if (active.size >= LocalMaskItem.MAX_MASKS) break
        }
        return active
    }

    fun evaluateWeight(m: PreparedMask, nx: Float, ny: Float): Float {
        val raw = if (m.isRadial) {
            val dx = (nx - m.cx) * m.invRx
            val dy = (ny - m.cy) * m.invRy
            val dist = sqrt(dx * dx + dy * dy)
            1f - smoothstep(m.radialInner, m.radialOuter, dist)
        } else {
            val proj = ((nx - m.cx) * m.dirX + (ny - m.cy) * m.dirY) * m.invLenSq
            1f - smoothstep(m.linearEdge0, m.linearEdge1, proj)
        }
        return if (m.inverted) (1f - raw) else raw
    }

    fun evaluateLocalClarity(masks: List<PreparedMask>, nx: Float, ny: Float): Float {
        var acc = 0f
        for (i in masks.indices) {
            val m = masks[i]
            if (abs(m.clarity) < 0.005f) continue
            val w = evaluateWeight(m, nx, ny)
            if (w > 0.001f) acc += m.clarity * w
        }
        return acc.coerceIn(-1.2f, 1.2f)
    }

    /**
     * Applies combined local Exposure, Temperature, Highlights, Shadows, and BT.709 Saturation
     * in-place on [rgb] (`float[3]` in `[0..1]` sRGB). Returns true if any pixel value changed.
     */
    fun applyToneAndColorInPlace(
        masks: List<PreparedMask>,
        nx: Float,
        ny: Float,
        rgb: FloatArray
    ): Boolean {
        var effEv = 0f
        var effHi = 0f
        var effSh = 0f
        var effTemp = 0f
        var effSat = 0f

        for (i in masks.indices) {
            val m = masks[i]
            val w = evaluateWeight(m, nx, ny)
            if (w <= 0.001f) continue
            effEv += m.exposureEv * w
            effHi += m.highlights * w
            effSh += m.shadows * w
            effTemp += m.temperature * w
            effSat += m.saturation * w
        }

        effEv = effEv.coerceIn(-2.5f, 2.5f)
        effHi = effHi.coerceIn(-1.2f, 1.2f)
        effSh = effSh.coerceIn(-1.2f, 1.2f)
        effTemp = effTemp.coerceIn(-1.2f, 1.2f)
        effSat = effSat.coerceIn(-1.0f, 1.2f)

        val doLin = abs(effEv) >= 0.005f || abs(effTemp) >= 0.005f
        val doTone = abs(effHi) >= 0.005f || abs(effSh) >= 0.005f
        val doSat = abs(effSat) >= 0.005f
        if (!doLin && !doTone && !doSat) return false

        var r = rgb[0]
        var g = rgb[1]
        var b = rgb[2]

        // 1. Linear-light Exposure EV (with C1 highlight shoulder) + Luminance-preserving Linear WB
        if (doLin) {
            var lr = fastSrgbToLin(r)
            var lg = fastSrgbToLin(g)
            var lb = fastSrgbToLin(b)

            if (abs(effEv) >= 0.005f) {
                val gain = exp(effEv * 0.6931472f)
                lr *= gain
                lg *= gain
                lb *= gain
                if (gain > 1f) {
                    lr = softShoulderLin(lr)
                    lg = softShoulderLin(lg)
                    lb = softShoulderLin(lb)
                } else {
                    lr = lr.coerceIn(0f, 1f)
                    lg = lg.coerceIn(0f, 1f)
                    lb = lb.coerceIn(0f, 1f)
                }
            }

            if (abs(effTemp) >= 0.005f) {
                val lum0 = 0.2126f * lr + 0.7152f * lg + 0.0722f * lb
                if (lum0 > 1e-6f) {
                    val wbR = exp(effTemp * 0.30f)
                    val wbB = exp(-effTemp * 0.34f)
                    var nr = lr * wbR
                    var ng = lg
                    var nb = lb * wbB
                    val lum1 = 0.2126f * nr + 0.7152f * ng + 0.0722f * nb
                    val sc = lum0 / lum1.coerceAtLeast(1e-6f)
                    nr *= sc
                    ng *= sc
                    nb *= sc
                    val maxLin = max(nr, max(ng, nb))
                    if (maxLin > 1f) {
                        val blend = ((1f - lum0) / (maxLin - lum0).coerceAtLeast(1e-5f)).coerceIn(0f, 1f)
                        nr = lum0 + (nr - lum0) * blend
                        ng = lum0 + (ng - lum0) * blend
                        nb = lum0 + (nb - lum0) * blend
                    }
                    lr = nr.coerceIn(0f, 1f)
                    lg = ng.coerceIn(0f, 1f)
                    lb = nb.coerceIn(0f, 1f)
                }
            }

            r = fastLinToSrgb(lr)
            g = fastLinToSrgb(lg)
            b = fastLinToSrgb(lb)
        }

        // 2. White-anchored Highlights & Black-anchored Shadows (prevents muddy grey whites)
        if (doTone) {
            val lumaIn = (0.2126f * r + 0.7152f * g + 0.0722f * b).coerceIn(0f, 1f)
            var lOut = lumaIn
            if (abs(effSh) >= 0.005f) {
                val mask = (1f - lOut).pow(2.4f)
                val ramp = (lOut * 4f).coerceIn(0f, 1f)
                lOut = (lOut + effSh * 0.32f * mask * ramp).coerceIn(0f, 1f)
            }
            if (abs(effHi) >= 0.005f) {
                val hiWeight = if (effHi < 0f) {
                    lOut.pow(1.85f) * (1f - lOut).pow(0.45f) * 1.95f
                } else {
                    lOut.pow(2.2f) * (1f - lOut).pow(0.25f) * 1.35f
                }
                lOut = (lOut + effHi * 0.28f * hiWeight).coerceIn(0f, 1f)
            }
            val deltaL = lOut - lumaIn
            if (abs(deltaL) > 1e-5f) {
                var nr: Float
                var ng: Float
                var nb: Float
                if (deltaL > 0f) {
                    val wMul = smoothstep(0.02f, 0.16f, lumaIn)
                    val invW = 1f - wMul
                    val ratio = lOut / lumaIn.coerceAtLeast(0.02f)
                    nr = (r + deltaL) * invW + (r * ratio) * wMul
                    ng = (g + deltaL) * invW + (g * ratio) * wMul
                    nb = (b + deltaL) * invW + (b * ratio) * wMul
                } else {
                    val ratio = if (lumaIn > 1e-5f) (lOut / lumaIn).coerceIn(0f, 1f) else 0f
                    nr = r * ratio
                    ng = g * ratio
                    nb = b * ratio
                }
                val maxCh = max(nr, max(ng, nb))
                if (maxCh > 1f) {
                    val blend = ((1f - lOut) / (maxCh - lOut).coerceAtLeast(1e-5f)).coerceIn(0f, 1f)
                    nr = lOut + (nr - lOut) * blend
                    ng = lOut + (ng - lOut) * blend
                    nb = lOut + (nb - lOut) * blend
                }
                r = nr.coerceIn(0f, 1f)
                g = ng.coerceIn(0f, 1f)
                b = nb.coerceIn(0f, 1f)
            }
        }

        // 3. BT.709 Luminance-Preserving Saturation (zero dark-blue bright halo!)
        if (doSat) {
            val l = (0.2126f * r + 0.7152f * g + 0.0722f * b).coerceIn(0f, 1f)
            val satMult = (1f + effSat).coerceIn(0f, 1.85f)
            var nr = l + (r - l) * satMult
            var ng = l + (g - l) * satMult
            var nb = l + (b - l) * satMult
            val maxC = max(nr, max(ng, nb))
            if (maxC > 1f) {
                val sc = ((1f - l) / (maxC - l).coerceAtLeast(1e-5f)).coerceIn(0f, 1f)
                nr = l + (nr - l) * sc
                ng = l + (ng - l) * sc
                nb = l + (nb - l) * sc
            }
            val minC = min(nr, min(ng, nb))
            if (minC < 0f) {
                val sc = (l / (l - minC).coerceAtLeast(1e-5f)).coerceIn(0f, 1f)
                nr = l + (nr - l) * sc
                ng = l + (ng - l) * sc
                nb = l + (nb - l) * sc
            }
            r = nr.coerceIn(0f, 1f)
            g = ng.coerceIn(0f, 1f)
            b = nb.coerceIn(0f, 1f)
        }

        rgb[0] = r
        rgb[1] = g
        rgb[2] = b
        return true
    }

    internal fun fastSrgbToLin(c: Float): Float {
        val f = c.coerceIn(0f, 1f) * LUT_SIZE
        val i0 = f.toInt().coerceIn(0, LUT_SIZE - 1)
        val frac = f - i0
        return srgbToLinLut[i0] + (srgbToLinLut[i0 + 1] - srgbToLinLut[i0]) * frac
    }

    private fun fastLinToSrgb(c: Float): Float {
        val f = c.coerceIn(0f, 1f) * LUT_SIZE
        val i0 = f.toInt().coerceIn(0, LUT_SIZE - 1)
        val frac = f - i0
        return linToSrgbLut[i0] + (linToSrgbLut[i0 + 1] - linToSrgbLut[i0]) * frac
    }

    private fun softShoulderLin(x: Float): Float {
        if (x <= 0.82f) return x.coerceAtLeast(0f)
        return (0.82f + 0.18f * (1f - exp(-(x - 0.82f) / 0.18f))).coerceIn(0f, 1f)
    }

    private fun smoothstep(edge0: Float, edge1: Float, x: Float): Float {
        val t = ((x - edge0) / (edge1 - edge0).coerceAtLeast(1e-5f)).coerceIn(0f, 1f)
        return t * t * (3f - 2f * t)
    }
}

data class EyedropperSampleResult(
    val sampledColorArgb: Int,
    val sampledHex: String,
    val isWarning: Boolean = false,
    val warningMessage: String? = null,
    val newPostTemp: Float? = null,
    val newPostTint: Float? = null,
    val newRawTempKelvin: Float? = null,
    val newRawTint: Float? = null
)

/**
 * Click-to-calibrate White Balance Eyedropper Solver.
 * Samples a 9×9 neighborhood in linear light, skips dead-black & blown-white outliers, and computes:
 *  - Exact analytical inverse of PostDarkroomAdjuster's linear WB gains for JPG / PS mode
 *  - Mired + green/magenta shift for 14-bit LibRaw DNG/PEF decoding in Spektra Darkroom mode
 */
object WhiteBalanceEyedropperSolver {

    fun samplePreviewColor(bitmap: Bitmap, normX: Float, normY: Float): Pair<Int, String> {
        if (bitmap.isRecycled || bitmap.width <= 0 || bitmap.height <= 0) {
            return 0xFF808080.toInt() to "#808080"
        }
        val w = bitmap.width
        val h = bitmap.height
        val cx = (normX.coerceIn(0f, 1f) * (w - 1)).toInt().coerceIn(0, w - 1)
        val cy = (normY.coerceIn(0f, 1f) * (h - 1)).toInt().coerceIn(0, h - 1)
        val step = (min(w, h) / 360).coerceAtLeast(1)

        var sumR = 0
        var sumG = 0
        var sumB = 0
        var count = 0
        for (dy in -2..2) {
            val py = (cy + dy * step).coerceIn(0, h - 1)
            for (dx in -2..2) {
                val px = (cx + dx * step).coerceIn(0, w - 1)
                val c = bitmap.getPixel(px, py)
                sumR += (c ushr 16) and 0xFF
                sumG += (c ushr 8) and 0xFF
                sumB += c and 0xFF
                count++
            }
        }
        val r = (sumR / count.coerceAtLeast(1)).coerceIn(0, 255)
        val g = (sumG / count.coerceAtLeast(1)).coerceIn(0, 255)
        val b = (sumB / count.coerceAtLeast(1)).coerceIn(0, 255)
        val argb = 0xFF000000.toInt() or (r shl 16) or (g shl 8) or b
        val hex = String.format(Locale.US, "#%02X%02X%02X", r, g, b)
        return argb to hex
    }

    fun solveAt(
        bitmap: Bitmap,
        normX: Float,
        normY: Float,
        isRawDarkroomMode: Boolean,
        currentPostTemp: Float,
        currentPostTint: Float,
        currentRawTempKelvin: Float,
        currentRawTint: Float
    ): EyedropperSampleResult {
        if (bitmap.isRecycled || bitmap.width <= 0 || bitmap.height <= 0) {
            return EyedropperSampleResult(
                sampledColorArgb = 0xFF808080.toInt(),
                sampledHex = "#808080",
                isWarning = true,
                warningMessage = "当前预览图尚未就绪，请稍后再点选灰点"
            )
        }

        val w = bitmap.width
        val h = bitmap.height
        val cx = (normX.coerceIn(0f, 1f) * (w - 1)).toInt().coerceIn(0, w - 1)
        val cy = (normY.coerceIn(0f, 1f) * (h - 1)).toInt().coerceIn(0, h - 1)
        val step = (min(w, h) / 360).coerceAtLeast(1)

        var sumLinR = 0.0
        var sumLinG = 0.0
        var sumLinB = 0.0
        var sumR8 = 0
        var sumG8 = 0
        var sumB8 = 0
        var validCount = 0
        var clippedHighCount = 0
        var clippedLowCount = 0
        var totalCount = 0

        for (dy in -4..4) {
            val py = (cy + dy * step).coerceIn(0, h - 1)
            for (dx in -4..4) {
                val px = (cx + dx * step).coerceIn(0, w - 1)
                val c = bitmap.getPixel(px, py)
                val r8 = (c ushr 16) and 0xFF
                val g8 = (c ushr 8) and 0xFF
                val b8 = c and 0xFF
                totalCount++
                sumR8 += r8
                sumG8 += g8
                sumB8 += b8

                val maxCh = max(r8, max(g8, b8))
                val minCh = min(r8, min(g8, b8))
                if (minCh >= 249) {
                    clippedHighCount++
                } else if (maxCh <= 12) {
                    clippedLowCount++
                } else {
                    sumLinR += LocalMaskProcessor.fastSrgbToLin(r8 / 255f).toDouble()
                    sumLinG += LocalMaskProcessor.fastSrgbToLin(g8 / 255f).toDouble()
                    sumLinB += LocalMaskProcessor.fastSrgbToLin(b8 / 255f).toDouble()
                    validCount++
                }
            }
        }

        val avgR8 = (sumR8 / totalCount.coerceAtLeast(1)).coerceIn(0, 255)
        val avgG8 = (sumG8 / totalCount.coerceAtLeast(1)).coerceIn(0, 255)
        val avgB8 = (sumB8 / totalCount.coerceAtLeast(1)).coerceIn(0, 255)
        val argb = 0xFF000000.toInt() or (avgR8 shl 16) or (avgG8 shl 8) or avgB8
        val hex = String.format(Locale.US, "#%02X%02X%02X", avgR8, avgG8, avgB8)

        if (validCount < 8) {
            val msg = if (clippedHighCount >= clippedLowCount) {
                "采样区已死白过曝 ($hex)，请点选带纹理的灰墙/水泥地/浅白衣"
            } else {
                "采样区过暗接近死黑 ($hex)，请点选中性灰或亮部未溢出区域"
            }
            return EyedropperSampleResult(
                sampledColorArgb = argb,
                sampledHex = hex,
                isWarning = true,
                warningMessage = msg
            )
        }

        val linR = (sumLinR / validCount).coerceAtLeast(1e-4)
        val linG = (sumLinG / validCount).coerceAtLeast(1e-4)
        val linB = (sumLinB / validCount).coerceAtLeast(1e-4)

        val logBOverR = ln(linB / linR)
        val logG2OverRB = ln((linG * linG) / (linR * linB))

        return if (isRawDarkroomMode) {
            // Planckian Mired chromatic adaptation (damped 0.86x for film emulsion contrast):
            // linB > linR (too cool) -> negative deltaMired -> higher Kelvin (warmer)
            val deltaMired = (-110.0 * logBOverR * 0.86).coerceIn(-160.0, 160.0)
            val curMired = 1_000_000.0 / currentRawTempKelvin.coerceIn(2200f, 12000f).toDouble()
            val targetMired = (curMired + deltaMired).coerceIn(1_000_000.0 / 12000.0, 1_000_000.0 / 2200.0)
            val newK = (1_000_000.0 / targetMired).toFloat().coerceIn(2200f, 12000f)

            // Excess green (linG > sqrt(linR*linB)) -> positive tint (magenta)
            val deltaRawTint = (56.0 * logG2OverRB * 0.86).coerceIn(-65.0, 65.0)
            val newRawTint = (currentRawTint + deltaRawTint.toFloat()).coerceIn(-100f, 100f)

            EyedropperSampleResult(
                sampledColorArgb = argb,
                sampledHex = hex,
                newRawTempKelvin = newK,
                newRawTint = newRawTint
            )
        } else {
            // Exact 2x2 analytical inverse of PostDarkroomAdjuster linear WB gains:
            //   wbR = exp(0.32*T + 0.16*N), wbG = exp(-0.20*N), wbB = exp(-0.36*T + 0.14*N)
            //   0.68*dT + 0.02*dN = ln(linB / linR)
            //  -0.04*dT + 0.70*dN = ln(linG^2 / (linR * linB))
            val det = 0.4768
            val deltaT = ((0.70 * logBOverR - 0.02 * logG2OverRB) / det).toFloat().coerceIn(-1.1f, 1.1f)
            val deltaN = ((0.04 * logBOverR + 0.68 * logG2OverRB) / det).toFloat().coerceIn(-1.1f, 1.1f)
            val newT = (currentPostTemp + deltaT).coerceIn(-1f, 1f)
            val newN = (currentPostTint + deltaN).coerceIn(-1f, 1f)

            EyedropperSampleResult(
                sampledColorArgb = argb,
                sampledHex = hex,
                newPostTemp = newT,
                newPostTint = newN
            )
        }
    }
}
