package com.nikonlink.app.camera.gallery.export.np3

import java.nio.charset.StandardCharsets

/**
 * Nikon Flexible Color Picture Control (.NP3) 只读解析器。
 *
 * 协议来源：MIT 开源项目 ssssota/nikon-flexible-color-picture-control
 * (https://github.com/ssssota/nikon-flexible-color-picture-control) 的 offset.ts / deserialize.ts。
 * 本实现只做解析，不写回 NP3、不向相机写入任何数据 —— 只用于手机端试色与出片。
 *
 * 布局要点：
 * - 固定基区 0x188 字节（392B），magic "NCP\0"；
 * - 名称 0x18 起 19 字节 ASCII，以 NUL 结束；
 * - 注释为可选 chunk：0x185/0x186 同为 1 时，0x180 起 4 字节为 payload 长度（偶数字节），
 *   0x184 起为 UTF-8 注释内容，以 NUL 填充；chunk 末尾 4 字节为下一段类型（0x02 = 色调曲线）；
 * - 自定义色调曲线 257 个大端 u16 (0..32767) + 最多 20 个 (x,y) 控制点；
 * - 使用色调曲线时，contrast/highlights/shadows/whiteLevel/blackLevel 在 NP3 中不保存，一律按 0 处理。
 */
data class Np3Recipe(
    val name: String,
    val comment: String? = null,
    val sharpening: Float = 0f,
    val midRangeSharpening: Float = 0f,
    val clarity: Float = 0f,
    val contrast: Int = 0,
    val highlights: Int = 0,
    val shadows: Int = 0,
    val whiteLevel: Int = 0,
    val blackLevel: Int = 0,
    val saturation: Int = 0,
    val colorBlender: Map<HueBand, BlenderValues> = emptyMap(),
    val colorGrading: ColorGrading? = null,
    /** 257 项，0..32767；null = 未启用自定义曲线 */
    val toneCurve: IntArray? = null,
    val toneCurvePoints: List<CurvePoint> = emptyList()
) {
    data class BlenderValues(val hue: Int, val chroma: Int, val brightness: Int)
    data class ColorGradingValues(val hue: Int, val chroma: Int, val brightness: Int)
    data class ColorGrading(
        val highlights: ColorGradingValues,
        val midTone: ColorGradingValues,
        val shadows: ColorGradingValues,
        /** 0..100 */
        val blending: Int,
        /** -100..100 */
        val balance: Int
    )
    data class CurvePoint(val x: Int, val y: Int)

    enum class HueBand(val centerDeg: Float) {
        RED(0f), ORANGE(30f), YELLOW(60f), GREEN(120f),
        CYAN(180f), BLUE(240f), PURPLE(270f), MAGENTA(300f)
    }

    private fun signed(v: Int): String = if (v >= 0) "+$v" else "$v"

    private fun signed1(v: Float): String {
        val s = String.format(java.util.Locale.US, "%.1f", v)
        return if (v >= 0f) "+$s" else s
    }

    /** 生成用于配方库列表的一行参数摘要。 */
    fun summary(): String = buildList {
        add("饱和 ${signed(saturation)}")
        if (toneCurve != null) {
            add("自定义曲线 ${toneCurvePoints.size} 点")
        } else {
            add("对比 ${signed(contrast)}")
            if (highlights != 0) add("高光 ${signed(highlights)}")
            if (shadows != 0) add("阴影 ${signed(shadows)}")
        }
        if (clarity != 0f) add("清晰 ${signed1(clarity)}")
        val blended = colorBlender.count { (_, v) -> v.hue != 0 || v.chroma != 0 || v.brightness != 0 }
        if (blended > 0) add("混色 $blended 区")
        colorGrading?.let { g ->
            val graded = listOf(g.highlights, g.midTone, g.shadows)
                .count { it.hue != 0 || it.chroma != 0 || it.brightness != 0 }
            if (graded > 0) add("分级 $graded 区")
        }
    }.joinToString(" · ")
}

object Np3Parser {
    private const val BASE_LENGTH = 0x188
    private const val TONE_CURVE_EXTENSION_LENGTH = 0x3D2 - BASE_LENGTH
    private const val TONE_CURVE_CHUNK_TYPE = 0x02

    private const val OFFSET_NAME = 0x18
    private const val OFFSET_SHARPENING = 0x52
    private const val OFFSET_CLARITY = 0x5C
    private const val OFFSET_MID_RANGE_SHARPENING = 0xF2
    private const val OFFSET_CONTRAST = 0x110
    private const val OFFSET_HIGHLIGHTS = 0x11A
    private const val OFFSET_SHADOWS = 0x124
    private const val OFFSET_WHITE_LEVEL = 0x12E
    private const val OFFSET_BLACK_LEVEL = 0x138
    private const val OFFSET_SATURATION = 0x142
    private const val OFFSET_COLOR_GRADING_BLENDING = 0x180
    private const val OFFSET_COLOR_GRADING_BALANCE = 0x182
    private const val OFFSET_COMMENT_FLAG_A = 0x185
    private const val OFFSET_COMMENT_FLAG_B = 0x186
    private const val OFFSET_TONE_CURVE_FLAG = 0x187
    // 以下偏移在「色调曲线段起点」的基础上叠加；无注释 chunk 时起点 = BASE_LENGTH
    private const val OFFSET_TONE_CURVE_POINTS_FROM_START = 0x194 - BASE_LENGTH
    private const val OFFSET_TONE_CURVE_RAW_FROM_START = 0x1CC - BASE_LENGTH
    // 0x180=blending, 0x182=balance, 0x185/0x186=comment flag, 0x187=tone curve flag，均在 0x188 基区内

    private val BLENDER_OFFSETS = intArrayOf(0x14C, 0x14F, 0x152, 0x155, 0x158, 0x15B, 0x15E, 0x161)
    private val GRADING_OFFSETS = intArrayOf(0x170, 0x174, 0x178)

    /** 解析失败返回 null；调用方应提示「不是有效的 .NP3 配方」而不是崩溃。 */
    fun parse(bytes: ByteArray): Np3Recipe? = runCatching {
        require(bytes.size >= BASE_LENGTH) { "文件过短" }
        require(bytes[0] == 0x4E.toByte() && bytes[1] == 0x43.toByte() &&
            bytes[2] == 0x50.toByte() && bytes[3] == 0x00.toByte()) { "不是 NP3 文件" }

        val u8 = { off: Int -> bytes[off].toInt() and 0xFF }
        val name = String(bytes, OFFSET_NAME, 19, StandardCharsets.US_ASCII)
            .substringBefore('\u0000').trim()
        require(name.isNotEmpty()) { "配方名为空" }

        val toneCurveStart = getToneCurveStart(bytes, u8)
        val hasCurve = toneCurveStart != null
        val contrast = if (hasCurve) 0 else u8(OFFSET_CONTRAST) - 0x80
        val highlights = if (hasCurve) 0 else u8(OFFSET_HIGHLIGHTS) - 0x80
        val shadows = if (hasCurve) 0 else u8(OFFSET_SHADOWS) - 0x80
        val whiteLevel = if (hasCurve) 0 else u8(OFFSET_WHITE_LEVEL) - 0x80
        val blackLevel = if (hasCurve) 0 else u8(OFFSET_BLACK_LEVEL) - 0x80

        val blender = LinkedHashMap<Np3Recipe.HueBand, Np3Recipe.BlenderValues>()
        Np3Recipe.HueBand.values().forEachIndexed { i, band ->
            val o = BLENDER_OFFSETS[i]
            blender[band] = Np3Recipe.BlenderValues(u8(o) - 0x80, u8(o + 1) - 0x80, u8(o + 2) - 0x80)
        }

        fun gradingValues(offset: Int) = Np3Recipe.ColorGradingValues(
            hue = ((u8(offset) and 0x0F) shl 8) + u8(offset + 1),
            chroma = u8(offset + 2) - 0x80,
            brightness = u8(offset + 3) - 0x80
        )
        val grading = Np3Recipe.ColorGrading(
            highlights = gradingValues(GRADING_OFFSETS[0]),
            midTone = gradingValues(GRADING_OFFSETS[1]),
            shadows = gradingValues(GRADING_OFFSETS[2]),
            blending = u8(OFFSET_COLOR_GRADING_BLENDING) - 0x80,
            balance = u8(OFFSET_COLOR_GRADING_BALANCE) - 0x80
        )

        val rawCurve: IntArray?
        val points: List<Np3Recipe.CurvePoint>
        if (toneCurveStart != null) {
            val rawOff = toneCurveStart + OFFSET_TONE_CURVE_RAW_FROM_START
            require(rawOff + 257 * 2 <= bytes.size) { "曲线数据不完整" }
            rawCurve = IntArray(257) { i -> u16be(bytes, rawOff + i * 2) }
            val ptsOff = toneCurveStart + OFFSET_TONE_CURVE_POINTS_FROM_START
            val count = u8(ptsOff)
            require(ptsOff + 1 + count * 2 <= bytes.size) { "曲线控制点不完整" }
            points = (0 until count).map { i ->
                val p = ptsOff + 1 + i * 2
                Np3Recipe.CurvePoint(u8(p), u8(p + 1))
            }
        } else {
            rawCurve = null
            points = emptyList()
        }

        Np3Recipe(
            name = name,
            comment = readComment(bytes, u8),
            sharpening = (u8(OFFSET_SHARPENING) - 0x80) / 4f,
            midRangeSharpening = (u8(OFFSET_MID_RANGE_SHARPENING) - 0x80) / 4f,
            clarity = (u8(OFFSET_CLARITY) - 0x80) / 4f,
            contrast = contrast,
            highlights = highlights,
            shadows = shadows,
            whiteLevel = whiteLevel,
            blackLevel = blackLevel,
            saturation = u8(OFFSET_SATURATION) - 0x80,
            colorBlender = blender,
            colorGrading = grading,
            toneCurve = rawCurve,
            toneCurvePoints = points
        )
    }.getOrNull()

    private fun u16be(buf: ByteArray, offset: Int): Int =
        ((buf[offset].toInt() and 0xFF) shl 8) or (buf[offset + 1].toInt() and 0xFF)

    private fun u32be(buf: ByteArray, offset: Int): Long =
        ((u16be(buf, offset).toLong() shl 16) or u16be(buf, offset + 2).toLong())

    private fun hasCommentFlag(u8: (Int) -> Int): Boolean =
        u8(OFFSET_COMMENT_FLAG_A) == 1 && u8(OFFSET_COMMENT_FLAG_B) == 1

    private fun readCommentChunk(bytes: ByteArray, u8: (Int) -> Int): Pair<Int, Int>? {
        if (!hasCommentFlag(u8) || bytes.size < BASE_LENGTH + 8) return null
        val payloadLength = u32be(bytes, BASE_LENGTH)
        if (payloadLength == 0L || payloadLength % 2 != 0L || payloadLength > 1024L) return null
        val len = payloadLength.toInt()
        val nextChunkTypeOffset = BASE_LENGTH + 4 + len
        if (nextChunkTypeOffset + 4 > bytes.size) return null
        val terminator = (BASE_LENGTH + 4 until nextChunkTypeOffset).firstOrNull { u8(it) == 0 }
            ?: return null
        if ((terminator + 1 until nextChunkTypeOffset).any { u8(it) != 0 }) return null
        return len to u32be(bytes, nextChunkTypeOffset).toInt()
    }

    private fun readComment(bytes: ByteArray, u8: (Int) -> Int): String? {
        val chunk = readCommentChunk(bytes, u8) ?: return null
        val payload = bytes.copyOfRange(BASE_LENGTH + 4, BASE_LENGTH + 4 + chunk.first)
        val end = payload.indexOf(0.toByte()).let { if (it < 0) payload.size else it }
        return String(payload, 0, end, StandardCharsets.UTF_8).takeIf { it.isNotEmpty() }
    }

    private fun getToneCurveStart(bytes: ByteArray, u8: (Int) -> Int): Int? {
        val chunk = readCommentChunk(bytes, u8)
        if (chunk != null) {
            if (chunk.second != TONE_CURVE_CHUNK_TYPE) return null
            val start = BASE_LENGTH + 4 + chunk.first + 4
            return if (bytes.size >= start + TONE_CURVE_EXTENSION_LENGTH) start else null
        }
        if (bytes.size < BASE_LENGTH + TONE_CURVE_EXTENSION_LENGTH) return null
        return if (u8(OFFSET_TONE_CURVE_FLAG) == 0x02) BASE_LENGTH else null
    }
}
