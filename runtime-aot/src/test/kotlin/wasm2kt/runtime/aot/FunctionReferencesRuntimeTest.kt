@file:OptIn(InternalWasm2KtApi::class)

package wasm2kt.runtime.aot

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import wasm2kt.runtime.ComponentTrapException
import wasm2kt.runtime.canonical.InternalWasm2KtApi

class FunctionReferencesRuntimeTest {
    @Test
    fun requireNonNullFuncRefReturnsNonNullAndTrapsOnNull() {
        val dummy = FuncRef.host("()V", HostTrampoline { null })
        assertSame(dummy, AotOps.requireNonNullFuncRef(dummy))

        val ex = assertThrows(ComponentTrapException::class.java) {
            AotOps.requireNonNullFuncRef(null)
        }
        assertEquals(true, ex.message?.contains("null function reference"))
    }

    @Test
    fun parseSignatureSupportsExtendedRefTokensAndDigestPrefixes() {
        // Legacy 1-char signatures remain unchanged
        val legacy = AotDispatchSupport.parseSignature("(IJFDXRENZ)V")
        assertEquals("IJFDXRENZ", String(legacy.paramCodes, Charsets.US_ASCII))
        assertEquals("", String(legacy.resultCodes, Charsets.US_ASCII))

        // Non-null abstract references
        val nonNullAbstract = AotDispatchSupport.parseSignature("(!R!E!N!Z)!R!E!N!Z")
        assertEquals("renn", String(nonNullAbstract.paramCodes, Charsets.US_ASCII))
        assertEquals("renn", String(nonNullAbstract.resultCodes, Charsets.US_ASCII))

        // Concrete digest references whose Base64URL digests start with R, E, N, Z must not collide with !R/!E/!N/!Z
        val dR = "R0123456789abcdefghijklmnopqrstuvwxyzABCDEF"
        val dE = "E0123456789abcdefghijklmnopqrstuvwxyzABCDEF"
        val dN = "N0123456789abcdefghijklmnopqrstuvwxyzABCDEF"
        val dZ = "Z0123456789abcdefghijklmnopqrstuvwxyzABCDEF"
        val sig = "(?#$dR;!#$dE;?#$dN;!#$dZ;?@0;!@0;I)!#$dR;?$dE" // check malformed below
        val validSig = "(?#$dR;!#$dE;?#$dN;!#$dZ;?@0;!@0;I)!#$dR;?#$dE;!@0;"
        val parsed = AotDispatchSupport.parseSignature(validSig)
        assertEquals("RrRrRrI", String(parsed.paramCodes, Charsets.US_ASCII))
        assertEquals("rRr", String(parsed.resultCodes, Charsets.US_ASCII))

        // Malformed signatures are rejected
        for (bad in listOf(
            "",
            "()!",
            "(!)",
            "(?R)V",
            "(?@;)V",
            "(!#;)V",
            "(?#abc)V",
            "(?#a(b);)V",
            "(?#a)b;)V",
            "(I)VI",
            sig,
        )) {
            assertThrows(IllegalStateException::class.java, {
                AotDispatchSupport.parseSignature(bad)
            }, "Expected malformed signature to fail: $bad")
        }
    }

    @Test
    fun tailCallTrampolineSupportsConcreteAndNonNullRefsToNonTailCoreModule() {
        val digest = "Raaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"
        val sig = "(!#$digest;I)!R!E"
        val calleeFuncRef = FuncRef.host("()V", HostTrampoline { null })
        val returnedFuncRef = FuncRef.host("(I)I", HostTrampoline { it })
        val returnedExtern = Any()

        val targetModule = object : CoreModuleInstance {
            override fun invokeIndirect(funcIndex: Int, args: Array<Any?>): Array<Any?> {
                assertEquals(7, funcIndex)
                assertSame(calleeFuncRef, args[0])
                assertEquals(42, args[1])
                return arrayOf(returnedFuncRef, returnedExtern)
            }
        }

        val frame = TailCallFrame()
        frame.ensureRef(1)[0] = calleeFuncRef
        frame.ensureI32(1)[0] = 42
        frame.setCoreTarget(targetModule, 7, sig)
        TailCallTrampoline.run(frame)

        assertSame(returnedFuncRef, frame.refBuf[0])
        assertSame(returnedExtern, frame.refBuf[1])
    }

    @Test
    fun longArrayBoundariesRejectNonNullReferencesEvenWhenNullOrZero() {
        val nonNullParamHost = FuncRef.host("(!R)V", HostTrampoline { null })
        assertThrows(IllegalStateException::class.java) {
            AotDispatchSupport.invokeExternal(nonNullParamHost, arrayOf<Any?>(null))
        }

        val nonNullResultHost = FuncRef.host("()!E", HostTrampoline { longArrayOf(0L) })
        assertThrows(IllegalStateException::class.java) {
            AotDispatchSupport.invokeExternal(nonNullResultHost, emptyArray())
        }

        val dummyCore = object : CoreModuleInstance {
            override fun invokeIndirect(funcIndex: Int, args: Array<Any?>): Array<Any?> = arrayOf(null)
        }
        val nonNullCoreParam = FuncRef.core(dummyCore, 0, "(!@0;)V")
        assertThrows(IllegalStateException::class.java) {
            AotDispatchSupport.invokeExternalRaw(nonNullCoreParam, longArrayOf(0L))
        }

        val nonNullCoreResult = FuncRef.core(dummyCore, 0, "()!N")
        assertThrows(IllegalStateException::class.java) {
            AotDispatchSupport.invokeExternalRaw(nonNullCoreResult, LongArray(0))
        }

        val frameParam = TailCallFrame()
        frameParam.ensureRef(1)[0] = null
        frameParam.setTargetFromFuncRef(nonNullParamHost)
        assertThrows(IllegalStateException::class.java) {
            TailCallTrampoline.run(frameParam)
        }

        val frameResult = TailCallFrame()
        frameResult.setTargetFromFuncRef(nonNullResultHost)
        assertThrows(IllegalStateException::class.java) {
            TailCallTrampoline.run(frameResult)
        }
    }
}
