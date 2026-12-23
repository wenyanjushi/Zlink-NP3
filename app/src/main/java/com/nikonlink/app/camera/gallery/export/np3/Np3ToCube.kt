package com.nikonlink.app.camera.gallery.export.np3

import java.util.Locale
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min

/**
 * 把 NP3 配方参数近似转换为标准 3D `.cube` LUT，供现有 [com.nikonlink.app.camera.gallery.export.CubeLut] 使用。
 *
 * 边界必须说清：这是**基于配方数值的近似渲染**，不是尼康机身内的成像引擎，
 * 也不修改原片或相机设置；清晰度、锐化、中范围锐化属于空间域处理，无法用 3D LUT 表达，
 * 因此在手机端试色中不计入。颜色效果与 Z6III 机内直出可能有可见差异，
 * 以机身实际直出为准。
 */
object Np3ToCube {
    private const val SIZE = 17

    /** 生成 `.cube` 文本；其输出可直接送进 CubeLut.parse()。 */
    fun toCubeText(recipe: Np3Recipe): String {
        val sb = StringBuilder(64 * 1024)
        sb.append("TITLE \"").append(recipe.name.replace('"', ' ')).append("\"\n")
        sb.append("LUT_3D_SIZE $SIZE\n")
        sb.append("DOMAIN_MIN 0.0 0.0 0.0\n")
        sb.append("DOMAIN_MAX 1.0 1.0 1.0\n")
        val n = SIZE - 1
        for (b in 0..n) {
            for (g in 0..n) {
                for (r in 0..n) {
                    val out = transform(
                        recipe,
                        r.toFloat() / n,
                        g.toFloat() / n,
                        b.toFloat() / n
                    )
                    sb.append(' ').append(fmt(out[0]))
                    sb.append(' ').append(fmt(out[1]))
                    sb.append(' ').append(fmt(out[2])).append('\n')
                }
            }
        }
        return sb.toString()
    }

    private fun fmt(v: Float): String = String.format(Locale.US, "%.6f", v)

    private fun transform(recipe: Np3Recipe, r0: Float, g0: Float, b0: Float): FloatArray {
        var r = r0
        var g = g0
        var b = b0

        // 1) 影调：自定义曲线优先（NP3 规范：有曲线时 tone 五项不保存）
        val curve = recipe.toneCurve
        if (curve != null && curve.size == 257) {
            r = sampleCurve(curve, r)
            g = sampleCurve(curve, g)
            b = sampleCurve(curve, b)
        } else {
            r = applyTone(recipe, r)
            g = applyTone(recipe, g)
            b = applyTone(recipe, b)
        }

        // 2) 饱和度：以亮度为轴
        val luma = 0.2126f * r + 0.7152f * g + 0.0722f * b
        val sat = 1f + recipe.saturation / 100f
        if (sat != 1f) {
            r = luma + (r - luma) * sat
            g = luma + (g - luma) * sat
            b = luma + (b - luma) * sat
        }

        // 3) 8 色色彩混合器：按色相角做平滑加权，近似 Nikon Color Blender
        val hsl = rgbToHsl(r, g, b)
        var h = hsl[0]
        var s = hsl[1]
        var l = hsl[2]
        if (s > 0.01f) {
            for ((band, v) in recipe.colorBlender) {
                if (v.hue == 0 && v.chroma == 0 && v.brightness == 0) continue
                val w = hueWeight(h, band.centerDeg)
                if (w <= 0.001f) continue
                h = (h + (v.hue / 100f) * 24f * w + 360f) % 360f
                s = (s * (1f + (v.chroma / 100f) * 0.75f * w)).clamp01()
                l = (l + (v.brightness / 100f) * 0.22f * w).clamp01()
            }
        }

        // 4) 3 区色彩分级：按亮度分高光/中间调/阴影，并做 blending / balance
        recipe.colorGrading?.let { grading ->
            val y = 0.2126f * r + 0.7152f * g + 0.0722f * b
            val ws = zoneWeight(y, 0.22f, 0.42f)
            val wm = zoneWeight(y, 0.50f, 0.32f)
            val wh = zoneWeight(y, 0.78f, 0.42f)
            val blend = 1f - (grading.blending / 100f) * 0.5f
            val zones = listOf(
                Triple(grading.shadows, ws, -1f),
                Triple(grading.midTone, wm, 0f),
                Triple(grading.highlights, wh, 1f)
            )
            for ((gv, w, balanceSign) in zones) {
                if (w <= 0.001f) continue
                if (gv.hue != 0) h = (h + (gv.hue - 180f) * 0.25f * w * blend + 360f) % 360f
                if (gv.chroma != 0) s = (s * (1f + gv.chroma / 100f * 0.7f * w * blend)).clamp01()
                var dl = (gv.brightness / 100f) * 0.18f * w * blend
                if (grading.balance != 0) dl += (grading.balance / 100f) * 0.10f * w * balanceSign
                l = (l + dl).clamp01()
            }
        }

        val out = hslToRgb(h, s, l)
        out[0] = out[0].clamp01()
        out[1] = out[1].clamp01()
        out[2] = out[2].clamp01()
        return out
    }

    private fun applyTone(recipe: Np3Recipe, v: Float): Float {
        var x = v
        // 白/黑电平重映射
        val white = recipe.whiteLevel / 100f * 0.25f
        val black = recipe.blackLevel / 100f * 0.25f
        val hi = 1f - white
        if (hi > 0.05f) x = (x - black) / (hi - black)
        // 对比度（S 曲线，保中点）
        val c = recipe.contrast / 100f
        if (c != 0f) {
            x = (x - 0.5f) * (1f + c * 0.7f) + 0.5f
        }
        // 高光 / 阴影
        if (recipe.highlights != 0) {
            val w = smoothstep(0.45f, 1f, x)
            x += recipe.highlights / 100f * 0.30f * w
        }
        if (recipe.shadows != 0) {
            val w = 1f - smoothstep(0f, 0.55f, x)
            x += recipe.shadows / 100f * 0.30f * w
        }
        return x.clamp01()
    }

    private fun sampleCurve(curve: IntArray, v: Float): Float {
        val pos = (v * 256f).coerceIn(0f, 256f)
        val i = pos.toInt().coerceIn(0, 255)
        val f = pos - i
        val a = curve[i] / 32767f
        val b = curve[i + 1] / 32767f
        return (a + (b - a) * f).clamp01()
    }

    /** 色相环形距离的高斯权重，用来模拟 8 色分区的柔和过渡。 */
    private fun hueWeight(hue: Float, center: Float): Float {
        var d = abs(hue - center)
        if (d > 180f) d = 360f - d
        return exp(-(d * d) / (2f * 26f * 26f))
    }

    private fun zoneWeight(y: Float, center: Float, sigma: Float): Float {
        val d = (y - center) / sigma
        return exp(-0.5f * d * d)
    }

    private fun smoothstep(edge0: Float, edge1: Float, x: Float): Float {
        val t = ((x - edge0) / (edge1 - edge0)).clamp01()
        return t * t * (3f - 2f * t)
    }

    private fun Float.clamp01(): Float = min(1f, max(0f, this))

    private fun rgbToHsl(r: Float, g: Float, b: Float): FloatArray {
        val max = maxOf(r, g, b)
        val min = minOf(r, g, b)
        val l = (max + min) / 2f
        val d = max - min
        if (d < 1e-6f) return floatArrayOf(0f, 0f, l)
        val s = if (l > 0.5f) d / (2f - max - min) else d / (max + min)
        val h = when (max) {
            r -> ((g - b) / d + if (g < b) 6f else 0f) * 60f
            g -> ((b - r) / d + 2f) * 60f
            else -> ((r - g) / d + 4f) * 60f
        }
        return floatArrayOf(h, s, l)
    }

    private fun hslToRgb(h: Float, s: Float, l: Float): FloatArray {
        if (s < 1e-6f) return floatArrayOf(l, l, l)
        val c = (1f - abs(2f * l - 1f)) * s
        val x = c * (1f - abs(((h / 60f) % 2f) - 1f))
        val m = l - c / 2f
        val sector = (h / 60f).toInt() % 6
        val (r1, g1, b1) = when (sector) {
            0 -> floatArrayOf(c, x, 0f)
            1 -> floatArrayOf(x, c, 0f)
            2 -> floatArrayOf(0f, c, x)
            3 -> floatArrayOf(0f, x, c)
            4 -> floatArrayOf(x, 0f, c)
            else -> floatArrayOf(c, 0f, x)
        }
        return floatArrayOf(r1 + m, g1 + m, b1 + m)
    }

    /** 构造中性配方（用于单元测试：换算后应接近恒等 LUT）。 */
    fun neutralRecipe(name: String = "Neutral"): Np3Recipe {
        val curve = IntArray(257) { i -> min(0x7FFF, i * 0x80) }
        return Np3Recipe(name = name, toneCurve = curve)
    }
}
