@file:OptIn(InternalWasm2KtApi::class)

package wasm2kt.runtime.aot.relaxedsimd

import org.junit.jupiter.api.Test
import wasm2kt.runtime.canonical.InternalWasm2KtApi
import java.lang.reflect.Modifier
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class WasmRelaxedSimdFmaOpsTest {
    @Test
    fun `f32RelaxedMadd and f32RelaxedNmadd perform single-rounding FMA`() {
        // 1 + 2^-23 squared minus (1 + 2^-22) is exactly 2^-46 with FMA, but 0.0f with double rounding.
        val onePlusUlp = java.lang.Float.intBitsToFloat(0x3F80_0001)
        val c = -(1.0f + 2.0f * (onePlusUlp - 1.0f))
        val expected = java.lang.Math.scalb(1.0f, -46)
        assertEquals(expected, f32RelaxedMadd(onePlusUlp, onePlusUlp, c))
        assertEquals(expected, f32RelaxedNmadd(-onePlusUlp, onePlusUlp, c))

        // Intermediate overflow cancels cleanly with -Inf or finite value in single-rounding FMA.
        assertEquals(Float.NEGATIVE_INFINITY, f32RelaxedMadd(1e38f, 1e38f, Float.NEGATIVE_INFINITY))
        assertEquals(Float.POSITIVE_INFINITY, f32RelaxedNmadd(1e38f, 1e38f, Float.POSITIVE_INFINITY))
        assertEquals(Float.MAX_VALUE, f32RelaxedMadd(Float.MAX_VALUE, 2.0f, -Float.MAX_VALUE))
        assertEquals(-Float.MAX_VALUE, f32RelaxedNmadd(Float.MAX_VALUE, 2.0f, Float.MAX_VALUE))
    }

    @Test
    fun `f64RelaxedMadd and f64RelaxedNmadd perform single-rounding FMA`() {
        // (1 + 2^-52)^2 - (1 + 2^-51) is exactly 2^-104 with FMA, but 0.0 with double rounding.
        val onePlusUlp = java.lang.Double.longBitsToDouble(0x3FF0_0000_0000_0001L)
        val c = -(1.0 + 2.0 * (onePlusUlp - 1.0))
        val expected = java.lang.Math.scalb(1.0, -104)
        assertEquals(expected, f64RelaxedMadd(onePlusUlp, onePlusUlp, c))
        assertEquals(expected, f64RelaxedNmadd(-onePlusUlp, onePlusUlp, c))

        // Intermediate overflow cancels cleanly with -Inf or finite value in single-rounding FMA.
        assertEquals(Double.NEGATIVE_INFINITY, f64RelaxedMadd(1e308, 1e308, Double.NEGATIVE_INFINITY))
        assertEquals(Double.POSITIVE_INFINITY, f64RelaxedNmadd(1e308, 1e308, Double.POSITIVE_INFINITY))
        assertEquals(Double.MAX_VALUE, f64RelaxedMadd(Double.MAX_VALUE, 2.0, -Double.MAX_VALUE))
        assertEquals(-Double.MAX_VALUE, f64RelaxedNmadd(Double.MAX_VALUE, 2.0, Double.MAX_VALUE))
    }

    @Test
    fun `f32RelaxedNmadd preserves IEEE 754 signed zero across all eight sign combinations`() {
        val zeros = floatArrayOf(+0.0f, -0.0f)
        for (a in zeros) {
            for (b in zeros) {
                for (c in zeros) {
                    val expectedProd = -(a * b)
                    val expected = expectedProd + c
                    val actual = f32RelaxedNmadd(a, b, c)
                    assertEquals(
                        java.lang.Float.floatToRawIntBits(expected),
                        java.lang.Float.floatToRawIntBits(actual),
                        "f32RelaxedNmadd($a, $b, $c) signed zero mismatch",
                    )
                }
            }
        }
        // Specifically verify (+0.0, +0.0, +0.0) yields +0.0 (not -0.0 from `-Math.fma(a, b, -c)`).
        assertEquals(0, java.lang.Float.floatToRawIntBits(f32RelaxedNmadd(+0.0f, +0.0f, +0.0f)))
    }

    @Test
    fun `f64RelaxedNmadd preserves IEEE 754 signed zero across all eight sign combinations`() {
        val zeros = doubleArrayOf(+0.0, -0.0)
        for (a in zeros) {
            for (b in zeros) {
                for (c in zeros) {
                    val expectedProd = -(a * b)
                    val expected = expectedProd + c
                    val actual = f64RelaxedNmadd(a, b, c)
                    assertEquals(
                        java.lang.Double.doubleToRawLongBits(expected),
                        java.lang.Double.doubleToRawLongBits(actual),
                        "f64RelaxedNmadd($a, $b, $c) signed zero mismatch",
                    )
                }
            }
        }
        assertEquals(0L, java.lang.Double.doubleToRawLongBits(f64RelaxedNmadd(+0.0, +0.0, +0.0)))
    }

    @Test
    fun `NaN and infinity edge cases produce canonical NaN or expected infinity`() {
        assertTrue(f32RelaxedMadd(Float.NaN, 1.0f, 1.0f).isNaN())
        assertTrue(f32RelaxedNmadd(Float.NaN, 1.0f, 1.0f).isNaN())
        assertTrue(f32RelaxedMadd(0.0f, Float.POSITIVE_INFINITY, 1.0f).isNaN())
        assertTrue(f32RelaxedNmadd(0.0f, Float.POSITIVE_INFINITY, 1.0f).isNaN())

        assertTrue(f64RelaxedMadd(Double.NaN, 1.0, 1.0).isNaN())
        assertTrue(f64RelaxedNmadd(Double.NaN, 1.0, 1.0).isNaN())
        assertTrue(f64RelaxedMadd(0.0, Double.POSITIVE_INFINITY, 1.0).isNaN())
        assertTrue(f64RelaxedNmadd(0.0, Double.POSITIVE_INFINITY, 1.0).isNaN())
    }

    @Test
    fun `WasmRelaxedSimdFmaOps is a minimal static-only class with no fields or non-FMA methods`() {
        val clazz = Class.forName("wasm2kt.runtime.aot.relaxedsimd.WasmRelaxedSimdFmaOps")
        assertTrue(Modifier.isFinal(clazz.modifiers), "Expected final utility class")
        assertEquals(0, clazz.declaredFields.size, "Expected no fields (no INSTANCE or static state)")
        assertEquals(0, clazz.declaredConstructors.size, "Expected no constructors")
        val methodNames = clazz.declaredMethods.map { it.name }.toSet()
        assertEquals(
            setOf(
                "f32RelaxedMadd",
                "f32RelaxedNmadd",
                "f64RelaxedMadd",
                "f64RelaxedNmadd",
                "f32x2RelaxedMadd",
                "f32x2RelaxedNmadd",
                "f64BitsRelaxedMadd",
                "f64BitsRelaxedNmadd",
            ),
            methodNames,
        )
        for (m in clazz.declaredMethods) {
            assertTrue(Modifier.isStatic(m.modifiers), "Method ${m.name} must be static")
            assertTrue(Modifier.isPublic(m.modifiers), "Method ${m.name} must be public")
        }
    }

    @Test
    fun `packed half-vector FMA helpers match single-rounding lane semantics and canonicalize NaN`() {
        val onePlusUlpF = java.lang.Float.intBitsToFloat(0x3F80_0001)
        val cF = -(1.0f + 2.0f * (onePlusUlpF - 1.0f))
        val expectedF = java.lang.Math.scalb(1.0f, -46)

        val aPack = (java.lang.Float.floatToRawIntBits(onePlusUlpF).toLong() and 0xFFFF_FFFFL) or
            (java.lang.Float.floatToRawIntBits(0.0f).toLong() shl 32)
        val bPack = (java.lang.Float.floatToRawIntBits(onePlusUlpF).toLong() and 0xFFFF_FFFFL) or
            (java.lang.Float.floatToRawIntBits(Float.POSITIVE_INFINITY).toLong() shl 32)
        val cPack = (java.lang.Float.floatToRawIntBits(cF).toLong() and 0xFFFF_FFFFL) or
            (java.lang.Float.floatToRawIntBits(1.0f).toLong() shl 32)

        val maddPack = f32x2RelaxedMadd(aPack, bPack, cPack)
        assertEquals(java.lang.Float.floatToRawIntBits(expectedF), maddPack.toInt())
        assertEquals(0x7FC0_0000, (maddPack ushr 32).toInt())

        val negAPack = (java.lang.Float.floatToRawIntBits(-onePlusUlpF).toLong() and 0xFFFF_FFFFL) or
            (0L shl 32)
        val nmaddPack = f32x2RelaxedNmadd(negAPack, bPack, cPack)
        assertEquals(java.lang.Float.floatToRawIntBits(expectedF), nmaddPack.toInt())
        assertEquals(0x7FC0_0000, (nmaddPack ushr 32).toInt())

        val onePlusUlpD = java.lang.Double.longBitsToDouble(0x3FF0_0000_0000_0001L)
        val cD = -(1.0 + 2.0 * (onePlusUlpD - 1.0))
        val expectedD = java.lang.Math.scalb(1.0, -104)
        assertEquals(
            java.lang.Double.doubleToRawLongBits(expectedD),
            f64BitsRelaxedMadd(
                java.lang.Double.doubleToRawLongBits(onePlusUlpD),
                java.lang.Double.doubleToRawLongBits(onePlusUlpD),
                java.lang.Double.doubleToRawLongBits(cD),
            ),
        )
        assertEquals(
            0x7FF8_0000_0000_0000L,
            f64BitsRelaxedNmadd(
                java.lang.Double.doubleToRawLongBits(0.0),
                java.lang.Double.doubleToRawLongBits(Double.POSITIVE_INFINITY),
                java.lang.Double.doubleToRawLongBits(1.0),
            ),
        )

        // Signed-zero preservation and non-canonical / negative NaN canonicalization on packed helpers
        val negZeroF = java.lang.Float.floatToRawIntBits(-0.0f).toLong() and 0xFFFF_FFFFL
        val payloadNegNanF = 0xFFC0_1234L
        val szMaddF = f32x2RelaxedMadd(negZeroF or (payloadNegNanF shl 32), 0L, negZeroF)
        assertEquals(java.lang.Float.floatToRawIntBits(-0.0f), szMaddF.toInt())
        assertEquals(0x7FC0_0000, (szMaddF ushr 32).toInt())

        val szNmaddF = f32x2RelaxedNmadd(0L, 0L, 0L)
        assertEquals(0, szNmaddF.toInt())
        assertEquals(0, (szNmaddF ushr 32).toInt())

        val negZeroD = java.lang.Double.doubleToRawLongBits(-0.0)
        assertEquals(negZeroD, f64BitsRelaxedMadd(negZeroD, 0L, negZeroD))
        assertEquals(0L, f64BitsRelaxedNmadd(0L, 0L, 0L))
        assertEquals(0x7FF8_0000_0000_0000L, f64BitsRelaxedMadd(0xFFF8_1234_5678_9ABCuL.toLong(), 0L, 0L))
        assertEquals(0x7FF8_0000_0000_0000L, f64BitsRelaxedNmadd(0xFFF8_1234_5678_9ABCuL.toLong(), 0L, 0L))
    }
}
