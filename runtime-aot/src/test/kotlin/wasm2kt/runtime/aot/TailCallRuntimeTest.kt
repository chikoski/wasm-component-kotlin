@file:OptIn(InternalWasm2KtApi::class)

package wasm2kt.runtime.aot

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import wasm2kt.runtime.canonical.InternalWasm2KtApi

class TailCallRuntimeTest {
    @Test
    fun `trampoline runs deep mutual recursion in constant stack space`() {
        lateinit var modA: TailCallableCoreModule
        lateinit var modB: TailCallableCoreModule

        modA = object : TailCallableCoreModule {
            override fun invokeIndirect(funcIndex: Int, args: Array<Any?>): Array<Any?>? = null
            override fun invokeTailStep(funcIndex: Int, frame: TailCallFrame) {
                val n = frame.i64Buf[0]
                if (n == 0L) {
                    frame.resI32 = 44
                } else {
                    frame.ensureI64(1)[0] = n - 1L
                    frame.setCoreTarget(modB, 0, "(J)I")
                }
            }
        }
        modB = object : TailCallableCoreModule {
            override fun invokeIndirect(funcIndex: Int, args: Array<Any?>): Array<Any?>? = null
            override fun invokeTailStep(funcIndex: Int, frame: TailCallFrame) {
                val n = frame.i64Buf[0]
                if (n == 0L) {
                    frame.resI32 = 99
                } else {
                    frame.ensureI64(1)[0] = n - 1L
                    frame.setCoreTarget(modA, 0, "(J)I")
                }
            }
        }

        val frame = TailCallFrame()
        frame.ensureI64(1)[0] = 200_000L
        frame.setCoreTarget(modA, 0, "(J)I")
        TailCallTrampoline.run(frame)
        assertEquals(44, frame.resI32)
        assertNull(frame.targetOwner)
        assertNull(frame.targetSignature)
        assertFalse(frame.hasPending)
    }

    @Test
    fun `trampoline terminates on non-tail CoreModuleInstance with multi-value and v128`() {
        val tag = WasmTag("()V")
        val exn = WasmException(tag, null, null)
        val leaf = object : CoreModuleInstance {
            override fun invokeIndirect(funcIndex: Int, args: Array<Any?>): Array<Any?> {
                val a = args[0] as Int
                val v = args[1] as V128Result
                val e = args[2] as WasmException
                return arrayOf(a + 1, V128Result(v.lo xor 0xFFL, v.hi xor 0x55L), e)
            }
        }

        val frame = TailCallFrame()
        frame.ensureI32(1)[0] = 41
        val vbuf = frame.ensureV128(1)
        vbuf[0] = 0x1234L
        vbuf[1] = 0x5678L
        frame.ensureRef(1)[0] = exn
        frame.setCoreTarget(leaf, 3, "(IXN)IXN")
        TailCallTrampoline.run(frame)

        assertEquals(42, frame.i32Buf[0])
        assertEquals(0x1234L xor 0xFFL, frame.v128Buf[0])
        assertEquals(0x5678L xor 0x55L, frame.v128Buf[1])
        assertSame(exn, frame.refBuf[0])
    }

    @Test
    fun `trampoline terminates on FuncRef Host with direct LongArray marshaling`() {
        val host = FuncRef.host("(IF)DJ", HostTrampoline { args ->
            val a = args[0].toInt()
            val b = java.lang.Float.intBitsToFloat(args[1].toInt())
            longArrayOf(
                java.lang.Double.doubleToRawLongBits(a.toDouble() + b.toDouble()),
                a.toLong() * 10L,
            )
        })
        val frame = TailCallFrame()
        frame.ensureI32(1)[0] = 7
        frame.ensureF32(1)[0] = 2.5f
        frame.setTargetFromFuncRef(host)
        TailCallTrampoline.run(frame)

        assertEquals(9.5, frame.f64Buf[0])
        assertEquals(70L, frame.i64Buf[0])
    }

    @Test
    fun `setImportedTarget and tryForwardImported guard against self forwarding`() {
        lateinit var selfRef: FuncRef
        val self = object : TailCallableCoreModule {
            override fun invokeIndirect(funcIndex: Int, args: Array<Any?>): Array<Any?>? = null
            override fun invokeTailStep(funcIndex: Int, frame: TailCallFrame) {}
            override fun importedFuncRefOrNull(funcIndex: Int): FuncRef? = if (funcIndex == 0) selfRef else null
        }
        selfRef = FuncRef.core(self, 0, "()V")
        val other = object : TailCallableCoreModule {
            override fun invokeIndirect(funcIndex: Int, args: Array<Any?>): Array<Any?>? = null
            override fun invokeTailStep(funcIndex: Int, frame: TailCallFrame) {}
        }
        val frame = TailCallFrame()

        // Direct self-import cycle (funcIndex 0 is an import of self) must NOT forward
        assertFalse(frame.tryForwardImported(self, selfRef))
        frame.setImportedTarget(self, 0, selfRef, "()V")
        assertSame(self, frame.targetOwner)
        assertEquals(0, frame.targetFuncIndex)

        // Defined function on self (importedFuncRefOrNull(3) == null) forwards cleanly
        val selfDefinedRef = FuncRef.core(self, 3, "()V")
        assertTrue(frame.tryForwardImported(self, selfDefinedRef))
        assertSame(self, frame.targetOwner)
        assertEquals(3, frame.targetFuncIndex)

        val otherRef = FuncRef.core(other, 5, "()V")
        assertTrue(frame.tryForwardImported(self, otherRef))
        assertSame(other, frame.targetOwner)
        assertEquals(5, frame.targetFuncIndex)

        // Relay through a non-tail-callable CoreModuleInstance unwraps to the terminal TailCallableCoreModule
        val nonTailRelay = object : CoreModuleInstance {
            override fun invokeIndirect(funcIndex: Int, args: Array<Any?>): Array<Any?>? = null
            override fun importedFuncRefOrNull(funcIndex: Int): FuncRef? =
                if (funcIndex == 0) otherRef else null
        }
        val relayRef = FuncRef.core(nonTailRelay, 0, "()V")
        assertTrue(frame.tryForwardImported(self, relayRef))
        assertSame(other, frame.targetOwner)
        assertEquals(5, frame.targetFuncIndex)

        frame.setTargetFromFuncRef(relayRef)
        assertSame(other, frame.targetOwner)
        assertEquals(5, frame.targetFuncIndex)

        // Cyclic relay terminates safely without infinite looping
        var cyclicRef: FuncRef? = null
        val cyclicRelay = object : CoreModuleInstance {
            override fun invokeIndirect(funcIndex: Int, args: Array<Any?>): Array<Any?>? = null
            override fun importedFuncRefOrNull(funcIndex: Int): FuncRef? = cyclicRef
        }
        cyclicRef = FuncRef.core(cyclicRelay, 0, "()V")
        assertFalse(frame.tryForwardImported(self, cyclicRef))
    }

    @Test
    fun `clearRefs nulls all active reference slots`() {
        val frame = TailCallFrame()
        val buf = frame.ensureRef(3)
        buf[0] = "a"
        buf[1] = "b"
        buf[2] = "c"
        frame.clearRefs()
        assertEquals(0, frame.refCount)
        assertNull(frame.refBuf[0])
        assertNull(frame.refBuf[1])
        assertNull(frame.refBuf[2])
    }
}
