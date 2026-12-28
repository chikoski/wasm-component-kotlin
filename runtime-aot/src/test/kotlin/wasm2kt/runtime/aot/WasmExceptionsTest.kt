@file:OptIn(InternalWasm2KtApi::class)

package wasm2kt.runtime.aot

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import wasm2kt.runtime.ComponentTrapException
import wasm2kt.runtime.canonical.InternalWasm2KtApi
import wasm2kt.runtime.canonical.WasmCoreException
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class WasmExceptionsTest {
    @Test
    fun `WasmTag uses reference identity even with identical signatures`() {
        val tagA = WasmTag("(I)")
        val tagB = WasmTag("(I)")
        assertSame(tagA, tagA)
        assertNotEquals(tagA, tagB)
        assertFalse(tagA === tagB)
        assertEquals("(I)", tagA.signature)
    }

    @Test
    fun `WasmException is stackless WasmCoreException preserving tag and payload arrays`() {
        val tag = WasmTag("(IJ)")
        val nums = longArrayOf(42L, -1L)
        val refs = arrayOf<Any?>("ref")
        val ex = WasmException(tag, nums, refs)

        val coreEx: WasmCoreException = ex
        assertSame(ex, coreEx)
        assertSame(tag, ex.tag)
        assertSame(nums, ex.nums)
        assertSame(refs, ex.refs)
        assertEquals(0, ex.stackTrace.size)
        assertSame(ex, ex.fillInStackTrace())
    }

    @Test
    fun `ExnRefGlobal and ExnTable store and retrieve WasmException values`() {
        val tag = WasmTag("()")
        val ex = WasmException(tag, null, null)

        val global = ExnRefGlobal(null)
        assertNull(global.value)
        AotOps.setExnRefGlobal(ex, global)
        assertSame(ex, global.value)

        val table: ExnTable = WasmTable(2, 4)
        assertNull(AotOps.tableGetExnRef(0, table))
        table.set(1, ex)
        assertSame(ex, AotOps.tableGetExnRef(1, table))
        assertThrows<ComponentTrapException> { AotOps.tableGetExnRef(2, table) }
    }

    @Test
    fun `WasmValKind and AotDispatchSupport recognize exnref codes and reject LongArray boundary crossing`() {
        assertEquals('N', WasmValKind.EXNREF.code)
        assertEquals('Z', WasmValKind.NULLEXNREF.code)

        val dummyInstance = object : CoreModuleInstance {
            override fun invokeIndirect(funcIndex: Int, args: Array<Any?>): Array<Any?>? = arrayOf(null)
        }
        val exnFunc = FuncRef.core(dummyInstance, 0, "(N)")
        val errParam = assertThrows<IllegalStateException> {
            AotDispatchSupport.invokeExternalRaw(exnFunc, LongArray(1))
        }
        assertTrue(errParam.message!!.contains("exnref"), errParam.message)

        val exnRetFunc = FuncRef.core(dummyInstance, 0, "()Z")
        val errRet = assertThrows<IllegalStateException> {
            AotDispatchSupport.invokeExternalRaw(exnRetFunc, LongArray(0))
        }
        assertTrue(errRet.message!!.contains("exnref"), errRet.message)
    }
}
