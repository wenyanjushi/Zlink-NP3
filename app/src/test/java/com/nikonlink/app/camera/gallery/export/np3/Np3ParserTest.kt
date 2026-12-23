package com.nikonlink.app.camera.gallery.export.np3

import com.nikonlink.app.camera.gallery.export.CubeLut
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.charset.StandardCharsets

class Np3ParserTest {

    /** 构造 0x188 字节基区合成 NP3（字段偏移与 ssssota/nikon-flexible-color-picture-control 一致） */
    private fun syntheticBase(): ByteArray {
        val b = ByteArray(0x188)
        b.fill(0x80.toByte()) // 中性值（先填中性值，再写 magic 与名称，避免覆盖）
        b[0] = 0x4E; b[1] = 0x43; b[2] = 0x50; b[3] = 0x00
        // 名称区 19 字节必须先清零（NUL 结尾），否则 0x80 尾巴会被解成乱码
        for (i in 0x18 until 0x18 + 19) b[i] = 0
        "TEST RECIPE".toByteArray(StandardCharsets.US_ASCII)
            .copyInto(b, 0x18, 0, minOf(19, "TEST RECIPE".length))
        b[0x52] = 0x80.toByte() // sharpening 0
        b[0xF2] = 0x80.toByte() // mid-range sharpening 0
        b[0x5C] = (0x80 + 8).toByte() // clarity +2.0
        b[0x110] = (0x80 + 20).toByte() // contrast +20
        b[0x11A] = (0x80 - 10).toByte() // highlights -10
        b[0x124] = (0x80 + 15).toByte() // shadows +15
        b[0x12E] = (0x80 + 5).toByte() // white level +5
        b[0x138] = (0x80 - 5).toByte() // black level -5
        b[0x142] = (0x80 + 12).toByte() // saturation +12
        return b
    }

    @Test
    fun parsesBaseFields() {
        val parsed = Np3Parser.parse(syntheticBase())
        assertNotNull(parsed)
        assertEquals("TEST RECIPE", parsed!!.name)
        assertEquals(2.0f, parsed.clarity, 0.001f)
        assertEquals(20, parsed.contrast)
        assertEquals(-10, parsed.highlights)
        assertEquals(15, parsed.shadows)
        assertEquals(5, parsed.whiteLevel)
        assertEquals(-5, parsed.blackLevel)
        assertEquals(12, parsed.saturation)
        assertNull(parsed.toneCurve)
        assertNull(parsed.comment)
    }

    @Test
    fun rejectsInvalidFiles() {
        assertNull(Np3Parser.parse(ByteArray(0)))
        assertNull(Np3Parser.parse(ByteArray(0x188)))
        val badMagic = syntheticBase().also { it[0] = 0x00 }
        assertNull(Np3Parser.parse(badMagic))
    }

    @Test
    fun convertsRecipeToValidCubeLut() {
        val parsed = Np3Parser.parse(syntheticBase())!!
        val text = Np3ToCube.toCubeText(parsed)
        val lut = CubeLut.parse(text)
        assertNotNull(lut)
        assertEquals(17, lut!!.size)
    }

    @Test
    fun neutralRecipeStaysNearIdentity() {
        val lut = CubeLut.parse(Np3ToCube.toCubeText(Np3ToCube.neutralRecipe()))
        assertNotNull(lut)
        // 对中性曲线，输入节点 (r, g, b) 应基本等于输出（允许量化误差）
        val size = lut!!.size
        val data = lut.data()
        for (r in 0 until size step 4) {
            val idx = (0 * size * size + 0 * size + r) * 3
            val expected = r.toFloat() / (size - 1)
            assertEquals(expected, data[idx], 0.01f)
            assertEquals(0f, data[idx + 1], 0.01f)
            assertEquals(0f, data[idx + 2], 0.01f)
        }
        val mid = (8 * size * size + 8 * size + 8) * 3
        assertEquals(8f / (size - 1), data[mid], 0.01f)
        assertEquals(8f / (size - 1), data[mid + 1], 0.01f)
        assertEquals(8f / (size - 1), data[mid + 2], 0.01f)
        assertTrue(data.isNotEmpty())
    }

    /** 反射访问 CubeLut 私有 data 仅用于测试；避免修改生产类可见性。 */
    private fun CubeLut.data(): FloatArray {
        val f = CubeLut::class.java.getDeclaredField("data")
        f.isAccessible = true
        return f.get(this) as FloatArray
    }
}
