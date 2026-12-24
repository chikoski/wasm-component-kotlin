@file:OptIn(InternalWasm2KtApi::class)

package wasm2kt.runtime.canonical

import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import kotlin.test.assertEquals

/**
 * Pure `:runtime-canonical` tests ported from `runtime-chicory`'s `VariantAndCachingTest`:
 * cached [WitType] / [FuncType] layout properties and [WitType.Unsupported] layout failures.
 */
class VariantAndCachingCanonicalTest {
    @Test
    fun `cached WitType and FuncType layouts stay stable across reads`() {
        val v = WitType.Variant(
            WitType.VariantKind.VARIANT,
            listOf(
                "num" to WitType.F32,
                "wide" to WitType.S64,
                "empty" to null,
            ),
        )
        assertEquals(1, v.discSize)
        assertEquals(8, v.maxCaseAlign)
        assertEquals(8, v.payloadOffset)
        assertEquals(16, v.size)
        assertEquals(8, v.align)
        assertEquals(listOf(CanonicalAbi.CoreType.I32, CanonicalAbi.CoreType.I64), v.flat)
        assertSame(v.flat, v.flat)

        val r = WitType.Record(
            listOf(
                "v" to v,
                "tail" to WitType.S32,
            ),
        )
        assertEquals(listOf(v, WitType.S32), r.fieldTypes)
        assertSame(r.fieldTypes, r.fieldTypes)
        assertEquals(8, r.align)
        assertEquals(24, r.size)

        val optStr = WitType.Variant(WitType.VariantKind.OPTION, listOf("none" to null, "some" to WitType.Str))
        assertEquals(1, optStr.discSize)
        assertEquals(4, optStr.maxCaseAlign)
        assertEquals(4, optStr.payloadOffset)
        assertEquals(12, optStr.size)
        assertEquals(4, optStr.align)
        assertEquals(listOf(CanonicalAbi.CoreType.I32, CanonicalAbi.CoreType.I32, CanonicalAbi.CoreType.I32), optStr.flat)
        assertSame(optStr.flat, optStr.flat)

        val ft = FuncType(listOf("a" to WitType.S32, "b" to WitType.Str), listOf(WitType.Bool))
        assertSame(ft.paramTypes, ft.paramTypes)
        assertSame(ft.paramTuple, ft.paramTuple)
        assertSame(ft.resultTuple, ft.resultTuple)
        assertEquals(3, ft.flatParamCount)
        assertEquals(1, ft.flatResultCount)

        val emptyFlags = WitType.Flags(emptyList())
        assertEquals(1, emptyFlags.align)
        assertEquals(0, emptyFlags.size)
        assertEquals(emptyList<CanonicalAbi.CoreType>(), emptyFlags.flat)
    }

    @Test
    fun `unsupported type fails eagerly on layout queries`() {
        val unsupported = WitType.Unsupported("future-or-stream")
        val badVariant = WitType.Variant(WitType.VariantKind.OPTION, listOf("none" to null, "some" to unsupported))
        val badRecord = WitType.Record(listOf("bad" to unsupported))
        val badFunc = FuncType(listOf("x" to unsupported), emptyList())
        assertThrows<UnsupportedOperationException> { unsupported.size }
        assertThrows<UnsupportedOperationException> { badVariant.align }
        assertThrows<UnsupportedOperationException> { badRecord.flat }
        assertThrows<UnsupportedOperationException> { badFunc.flatParamCount }
    }
}
