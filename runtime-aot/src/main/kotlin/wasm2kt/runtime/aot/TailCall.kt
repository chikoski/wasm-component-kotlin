@file:OptIn(InternalWasm2KtApi::class)

package wasm2kt.runtime.aot

import wasm2kt.runtime.canonical.InternalWasm2KtApi
import java.util.Arrays

/**
 * Contract implemented by compiled `CoreNInstance` classes that contain trampoline-dispatched
 * tail calls (ADR-0032), allowing [TailCallTrampoline] to execute single steps across both local
 * and cross-module mutual tail recursion in constant JVM stack space.
 */
@InternalWasm2KtApi
interface TailCallableCoreModule : CoreModuleInstance {
    fun invokeTailStep(funcIndex: Int, frame: TailCallFrame)
}

/**
 * Per-invocation carrier allocated on the JVM stack frame of a trampoline entry method and passed
 * explicitly through `$tail` step methods, split helpers, and [TailCallableCoreModule.invokeTailStep].
 *
 * Keeping the frame as a method argument rather than an instance field or `ThreadLocal` ensures
 * nested normal calls and `AsyncAbi` multi-threaded `StackSwitching` continuations never interfere.
 */
@InternalWasm2KtApi
class TailCallFrame {
    @JvmField
    var hasPending: Boolean = false

    @JvmField
    var targetOwner: Any? = null

    @JvmField
    var targetFuncIndex: Int = -1

    @JvmField
    var targetSignature: String? = null

    @JvmField
    var i32Buf: IntArray = EMPTY_INT

    @JvmField
    var i64Buf: LongArray = EMPTY_LONG

    @JvmField
    var f32Buf: FloatArray = EMPTY_FLOAT

    @JvmField
    var f64Buf: DoubleArray = EMPTY_DOUBLE

    @JvmField
    var refBuf: Array<Any?> = EMPTY_REF

    /** Flattened `v128` buffer (`lo` at `2 * index`, `hi` at `2 * index + 1`). */
    @JvmField
    var v128Buf: LongArray = EMPTY_LONG

    @JvmField
    var refCount: Int = 0

    @JvmField
    var resI32: Int = 0

    @JvmField
    var resI64: Long = 0L

    @JvmField
    var resF32: Float = 0.0f

    @JvmField
    var resF64: Double = 0.0

    @JvmField
    var resV128Lo: Long = 0L

    @JvmField
    var resV128Hi: Long = 0L

    @JvmField
    var resRef: Any? = null

    fun ensureI32(count: Int): IntArray {
        if (i32Buf.size < count) {
            i32Buf = IntArray(growCapacity(i32Buf.size, count))
        }
        return i32Buf
    }

    fun ensureI64(count: Int): LongArray {
        if (i64Buf.size < count) {
            i64Buf = LongArray(growCapacity(i64Buf.size, count))
        }
        return i64Buf
    }

    fun ensureF32(count: Int): FloatArray {
        if (f32Buf.size < count) {
            f32Buf = FloatArray(growCapacity(f32Buf.size, count))
        }
        return f32Buf
    }

    fun ensureF64(count: Int): DoubleArray {
        if (f64Buf.size < count) {
            f64Buf = DoubleArray(growCapacity(f64Buf.size, count))
        }
        return f64Buf
    }

    fun ensureRef(count: Int): Array<Any?> {
        if (refBuf.size < count) {
            refBuf = arrayOfNulls(growCapacity(refBuf.size, count))
        }
        refCount = count
        return refBuf
    }

    fun ensureV128(count: Int): LongArray {
        val needed = count * 2
        if (v128Buf.size < needed) {
            v128Buf = LongArray(growCapacity(v128Buf.size, needed))
        }
        return v128Buf
    }

    fun clearRefs() {
        val n = refCount
        if (n > 0) {
            Arrays.fill(refBuf, 0, n, null)
            refCount = 0
        }
    }

    fun setCoreTarget(owner: Any, funcIndex: Int, signature: String) {
        targetOwner = owner
        targetFuncIndex = funcIndex
        targetSignature = signature
        hasPending = true
    }

    fun setTargetFromFuncRef(ref: FuncRef) {
        when (val resolved = unwrapCoreImportChain(ref)) {
            is FuncRef.Core -> {
                targetOwner = resolved.owner
                targetFuncIndex = resolved.funcIndex
                targetSignature = resolved.signature
            }
            is FuncRef.Host -> {
                targetOwner = resolved
                targetFuncIndex = -1
                targetSignature = resolved.signature
            }
        }
        hasPending = true
    }

    /**
     * Resolves a direct `return_call` targeting an imported function. Follows re-exported core
     * import chains through intermediate modules (including non-tail-callable relay modules). When
     * the terminal target belongs to a [TailCallableCoreModule], dispatches directly to the real
     * owner so cross-module mutual recursion stays in constant stack space; otherwise routes
     * through [currentInst]'s own import bridge on the trampoline so host imports (including `v128`
     * / reference types) execute outside the caller's `try_table` without `LongArray` marshaling
     * limits.
     */
    fun setImportedTarget(currentInst: Any, impFuncIndex: Int, importedRef: FuncRef, signature: String) {
        val resolved = unwrapCoreImportChain(importedRef)
        if (shouldForwardCoreTarget(currentInst, resolved)) {
            val core = resolved as FuncRef.Core
            targetOwner = core.owner
            targetFuncIndex = core.funcIndex
            targetSignature = core.signature
        } else {
            targetOwner = currentInst
            targetFuncIndex = impFuncIndex
            targetSignature = signature
        }
        hasPending = true
    }

    /**
     * Used at the head of `invokeTailStep` for imported function candidates to forward re-exported
     * cross-module tail calls without unpacking arguments or growing the JVM stack.
     */
    fun tryForwardImported(currentInst: Any, importedRef: FuncRef): Boolean {
        val resolved = unwrapCoreImportChain(importedRef)
        if (shouldForwardCoreTarget(currentInst, resolved)) {
            val core = resolved as FuncRef.Core
            targetOwner = core.owner
            targetFuncIndex = core.funcIndex
            targetSignature = core.signature
            hasPending = true
            return true
        }
        return false
    }

    private companion object {
        const val MAX_IMPORT_CHAIN_HOPS = 64
        val EMPTY_INT = IntArray(0)
        val EMPTY_LONG = LongArray(0)
        val EMPTY_FLOAT = FloatArray(0)
        val EMPTY_DOUBLE = DoubleArray(0)
        val EMPTY_REF = emptyArray<Any?>()

        fun shouldForwardCoreTarget(currentInst: Any, resolved: FuncRef): Boolean =
            resolved is FuncRef.Core &&
                resolved.owner is TailCallableCoreModule &&
                (resolved.owner !== currentInst || resolved.owner.importedFuncRefOrNull(resolved.funcIndex) == null)

        fun unwrapCoreImportChain(ref: FuncRef): FuncRef {
            var cur: FuncRef = ref
            var hops = 0
            while (cur is FuncRef.Core && hops < MAX_IMPORT_CHAIN_HOPS) {
                val owner = cur.owner as? CoreModuleInstance ?: break
                val next = owner.importedFuncRefOrNull(cur.funcIndex) ?: break
                if (next !is FuncRef.Core || next === cur) break
                cur = next
                hops++
            }
            return cur
        }

        fun growCapacity(current: Int, needed: Int): Int {
            var cap = if (current <= 0) 4 else current
            while (cap < needed) {
                val next = cap shl 1
                if (next <= cap) return needed
                cap = next
            }
            return cap
        }
    }
}

/**
 * Exception-free trampoline driver executing pending tail calls stored in [TailCallFrame] until a
 * step completes normally (or throws a trap / `WasmException`).
 */
@InternalWasm2KtApi
object TailCallTrampoline {
    @JvmStatic
    fun run(frame: TailCallFrame) {
        while (frame.hasPending) {
            frame.hasPending = false
            val owner = frame.targetOwner
            val funcIndex = frame.targetFuncIndex
            val sig = frame.targetSignature
            frame.targetOwner = null
            frame.targetSignature = null
            when (owner) {
                is TailCallableCoreModule -> owner.invokeTailStep(funcIndex, frame)
                is CoreModuleInstance -> invokeNonTailCore(
                    owner = owner,
                    funcIndex = funcIndex,
                    sig = sig ?: error("Missing target signature for non-tail core module tail call"),
                    frame = frame,
                )
                is FuncRef.Host -> invokeHostTarget(owner, frame)
                else -> error("Invalid tail-call target owner: ${owner?.javaClass?.name}")
            }
        }
    }

    private fun invokeNonTailCore(
        owner: CoreModuleInstance,
        funcIndex: Int,
        sig: String,
        frame: TailCallFrame,
    ) {
        val parsed = AotDispatchSupport.parseSignature(sig)
        val paramCodes = parsed.paramCodes
        val resultCodes = parsed.resultCodes
        val objArgs = if (paramCodes.isEmpty()) {
            EMPTY_OBJECTS
        } else {
            var i32 = 0
            var i64 = 0
            var f32 = 0
            var f64 = 0
            var ref = 0
            var v128 = 0
            arrayOfNulls<Any?>(paramCodes.size).also { out ->
                for (i in paramCodes.indices) {
                    out[i] = when (paramCodes[i].toInt().toChar()) {
                        'I' -> frame.i32Buf[i32++]
                        'J' -> frame.i64Buf[i64++]
                        'F' -> frame.f32Buf[f32++]
                        'D' -> frame.f64Buf[f64++]
                        'R', 'r', 'E', 'e', 'N', 'n', 'Z' -> frame.refBuf[ref++]
                        'X' -> {
                            val base = v128++ * 2
                            V128Result(frame.v128Buf[base], frame.v128Buf[base + 1])
                        }
                        else -> error("Unsupported parameter signature code '${paramCodes[i].toInt().toChar()}' in '$sig'")
                    }
                }
            }
        }
        frame.clearRefs()
        val res = owner.invokeIndirect(funcIndex, objArgs)
        storeBoxedResults(resultCodes, sig, res, frame)
    }

    private fun invokeHostTarget(ref: FuncRef.Host, frame: TailCallFrame) {
        val sig = ref.signature
        val parsed = AotDispatchSupport.parseSignature(sig)
        val paramCodes = parsed.paramCodes
        val resultCodes = parsed.resultCodes
        val packed = if (paramCodes.isEmpty()) {
            AotDispatchSupport.EMPTY_LONGS
        } else {
            var i32 = 0
            var i64 = 0
            var f32 = 0
            var f64 = 0
            var refIdx = 0
            LongArray(paramCodes.size).also { out ->
                for (i in paramCodes.indices) {
                    out[i] = when (paramCodes[i].toInt().toChar()) {
                        'I' -> frame.i32Buf[i32++].toLong()
                        'J' -> frame.i64Buf[i64++]
                        'F' -> java.lang.Float.floatToRawIntBits(frame.f32Buf[f32++]).toLong()
                        'D' -> java.lang.Double.doubleToRawLongBits(frame.f64Buf[f64++])
                        'R', 'E' -> {
                            val r = frame.refBuf[refIdx++]
                            if (r == null) 0L
                            else error("HostTrampoline cannot marshal non-null reference arguments for signature '$sig'")
                        }
                        'r', 'e', 'n' -> error("HostTrampoline cannot marshal non-null reference arguments for signature '$sig'")
                        'X' -> error("HostTrampoline cannot marshal v128 arguments across LongArray boundary for signature '$sig'")
                        'N', 'Z' -> error("HostTrampoline cannot marshal exnref arguments across LongArray boundary for signature '$sig'")
                        else -> error("Unsupported parameter signature code '${paramCodes[i].toInt().toChar()}' in '$sig'")
                    }
                }
            }
        }
        frame.clearRefs()
        val rawResults = ref.trampoline.call(packed)
        storeRawResults(resultCodes, sig, rawResults, frame)
    }

    private fun storeBoxedResults(
        resultCodes: ByteArray,
        sig: String,
        res: Array<Any?>?,
        frame: TailCallFrame,
    ) {
        if (resultCodes.isEmpty()) return
        if (res == null || res.size != resultCodes.size) {
            error("Tail-call core result count mismatch for signature '$sig'")
        }
        if (resultCodes.size == 1) {
            val v = res[0]
            when (resultCodes[0].toInt().toChar()) {
                'I' -> frame.resI32 = (v as Number).toInt()
                'J' -> frame.resI64 = (v as Number).toLong()
                'F' -> frame.resF32 = (v as Number).toFloat()
                'D' -> frame.resF64 = (v as Number).toDouble()
                'R', 'r', 'E', 'e', 'N', 'n', 'Z' -> frame.resRef = v
                'X' -> {
                    val v128 = v as V128Result
                    frame.resV128Lo = v128.lo
                    frame.resV128Hi = v128.hi
                }
                else -> error("Unsupported result signature code '${resultCodes[0].toInt().toChar()}' in '$sig'")
            }
            return
        }

        var nI32 = 0
        var nI64 = 0
        var nF32 = 0
        var nF64 = 0
        var nRef = 0
        var nV128 = 0
        for (c in resultCodes) {
            when (c.toInt().toChar()) {
                'I' -> nI32++
                'J' -> nI64++
                'F' -> nF32++
                'D' -> nF64++
                'R', 'r', 'E', 'e', 'N', 'n', 'Z' -> nRef++
                'X' -> nV128++
                else -> error("Unsupported result signature code '${c.toInt().toChar()}' in '$sig'")
            }
        }
        val i32Out = if (nI32 > 0) frame.ensureI32(nI32) else null
        val i64Out = if (nI64 > 0) frame.ensureI64(nI64) else null
        val f32Out = if (nF32 > 0) frame.ensureF32(nF32) else null
        val f64Out = if (nF64 > 0) frame.ensureF64(nF64) else null
        val refOut = if (nRef > 0) frame.ensureRef(nRef) else null
        val v128Out = if (nV128 > 0) frame.ensureV128(nV128) else null

        var i32 = 0
        var i64 = 0
        var f32 = 0
        var f64 = 0
        var ref = 0
        var v128 = 0
        for (k in resultCodes.indices) {
            val v = res[k]
            when (resultCodes[k].toInt().toChar()) {
                'I' -> i32Out!![i32++] = (v as Number).toInt()
                'J' -> i64Out!![i64++] = (v as Number).toLong()
                'F' -> f32Out!![f32++] = (v as Number).toFloat()
                'D' -> f64Out!![f64++] = (v as Number).toDouble()
                'R', 'r', 'E', 'e', 'N', 'n', 'Z' -> refOut!![ref++] = v
                'X' -> {
                    val vec = v as V128Result
                    val base = v128++ * 2
                    v128Out!![base] = vec.lo
                    v128Out[base + 1] = vec.hi
                }
            }
        }
    }

    private fun storeRawResults(
        resultCodes: ByteArray,
        sig: String,
        rawResults: LongArray?,
        frame: TailCallFrame,
    ) {
        if (resultCodes.isEmpty()) return
        if (rawResults == null || rawResults.size != resultCodes.size) {
            error("Tail-call host result count mismatch for signature '$sig'")
        }
        if (resultCodes.size == 1) {
            val raw = rawResults[0]
            when (resultCodes[0].toInt().toChar()) {
                'I' -> frame.resI32 = raw.toInt()
                'J' -> frame.resI64 = raw
                'F' -> frame.resF32 = java.lang.Float.intBitsToFloat(raw.toInt())
                'D' -> frame.resF64 = java.lang.Double.longBitsToDouble(raw)
                'R', 'E' -> {
                    if (raw == 0L) frame.resRef = null
                    else error("HostTrampoline cannot return non-null references for signature '$sig'")
                }
                'r', 'e', 'n' -> error("HostTrampoline cannot return non-null references for signature '$sig'")
                'X' -> error("HostTrampoline cannot return v128 across LongArray boundary for signature '$sig'")
                'N', 'Z' -> error("HostTrampoline cannot return exnref across LongArray boundary for signature '$sig'")
                else -> error("Unsupported result signature code '${resultCodes[0].toInt().toChar()}' in '$sig'")
            }
            return
        }

        var nI32 = 0
        var nI64 = 0
        var nF32 = 0
        var nF64 = 0
        var nRef = 0
        for (c in resultCodes) {
            when (c.toInt().toChar()) {
                'I' -> nI32++
                'J' -> nI64++
                'F' -> nF32++
                'D' -> nF64++
                'R', 'E' -> nRef++
                'r', 'e', 'n' -> error("HostTrampoline cannot return non-null references for signature '$sig'")
                'X' -> error("HostTrampoline cannot return v128 across LongArray boundary for signature '$sig'")
                'N', 'Z' -> error("HostTrampoline cannot return exnref across LongArray boundary for signature '$sig'")
                else -> error("Unsupported result signature code '${c.toInt().toChar()}' in '$sig'")
            }
        }
        val i32Out = if (nI32 > 0) frame.ensureI32(nI32) else null
        val i64Out = if (nI64 > 0) frame.ensureI64(nI64) else null
        val f32Out = if (nF32 > 0) frame.ensureF32(nF32) else null
        val f64Out = if (nF64 > 0) frame.ensureF64(nF64) else null
        val refOut = if (nRef > 0) frame.ensureRef(nRef) else null

        var i32 = 0
        var i64 = 0
        var f32 = 0
        var f64 = 0
        var ref = 0
        for (k in resultCodes.indices) {
            val raw = rawResults[k]
            when (resultCodes[k].toInt().toChar()) {
                'I' -> i32Out!![i32++] = raw.toInt()
                'J' -> i64Out!![i64++] = raw
                'F' -> f32Out!![f32++] = java.lang.Float.intBitsToFloat(raw.toInt())
                'D' -> f64Out!![f64++] = java.lang.Double.longBitsToDouble(raw)
                'R', 'E' -> {
                    if (raw == 0L) refOut!![ref++] = null
                    else error("HostTrampoline cannot return non-null references for signature '$sig'")
                }
            }
        }
    }

    private val EMPTY_OBJECTS: Array<Any?> = emptyArray()
}
