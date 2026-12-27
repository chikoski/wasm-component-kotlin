@file:OptIn(InternalWasm2KtApi::class)

package wasm2kt.runtime.aot

import wasm2kt.runtime.canonical.InternalWasm2KtApi
import java.util.concurrent.ConcurrentHashMap

/**
 * Contract implemented by each generated `CoreNInstance` class so cross-module `call_indirect` can
 * invoke an exported or table-registered function owned by another module without reflection.
 */
@InternalWasm2KtApi
interface CoreModuleInstance {
    fun invokeIndirect(funcIndex: Int, args: Array<Any?>): Array<Any?>?

    /**
     * Returns the backing [FuncRef] when [funcIndex] is an imported function of this core module
     * instance, or `null` when [funcIndex] is a locally defined function.
     */
    fun importedFuncRefOrNull(funcIndex: Int): FuncRef? = null
}

/**
 * Extended contract implemented by compiled fused-adapter core modules that call `prepare-call`,
 * `sync-start-call`, or `async-start-call`, allowing `AsyncAbi` to invoke any imported or defined
 * function by raw core index using flat `LongArray` ABI values.
 */
@InternalWasm2KtApi
interface RawCallableCoreModule : CoreModuleInstance {
    fun invokeRaw(funcIndex: Int, args: LongArray): LongArray?
}

/**
 * Fallback dispatch support when a `call_indirect` table entry points to a foreign core module
 * instance or a [HostTrampoline].
 */
@InternalWasm2KtApi
object AotDispatchSupport {
    @JvmField
    val EMPTY_LONGS: LongArray = LongArray(0)

    private val EMPTY_BYTES: ByteArray = ByteArray(0)
    private val EMPTY_OBJECTS: Array<Any?> = emptyArray()

    internal class ParsedSignature(
        val paramCodes: ByteArray,
        val resultCodes: ByteArray,
    )

    private val signatureCache = ConcurrentHashMap<String, ParsedSignature>()

    @JvmStatic
    fun invokeExternal(ref: FuncRef, args: Array<Any?>): Array<Any?>? = when (ref) {
        is FuncRef.Core -> {
            val owner = ref.owner as? CoreModuleInstance
                ?: error("Invalid core function owner ${ref.owner.javaClass.name}")
            owner.invokeIndirect(ref.funcIndex, args)
        }
        is FuncRef.Host -> invokeHost(ref, args)
    }

    /**
     * Dispatches a foreign core module function or [HostTrampoline] using flat `LongArray` ABI
     * values, bypassing `Object[]` boxing and signature string parsing for [FuncRef.Host] and
     * [RawCallableCoreModule] targets.
     */
    @JvmStatic
    fun invokeExternalRaw(ref: FuncRef, args: LongArray): LongArray? = when (ref) {
        is FuncRef.Host -> ref.trampoline.call(args)
        is FuncRef.Core -> when (val owner = ref.owner) {
            is RawCallableCoreModule -> owner.invokeRaw(ref.funcIndex, args)
            is CoreModuleInstance -> invokeCoreViaIndirect(owner, ref.funcIndex, ref.signature, args)
            else -> error("Invalid core function owner ${ref.owner.javaClass.name}")
        }
    }

    /**
     * Dispatches via [invokeExternalRaw] and validates the returned result count against
     * [expectedResults].
     */
    @JvmStatic
    fun invokeExternalRaw(ref: FuncRef, args: LongArray, expectedResults: Int): LongArray? {
        val rawResults = invokeExternalRaw(ref, args)
        if (expectedResults == 0) return null
        if (rawResults == null || rawResults.size != expectedResults) {
            val kind = if (ref is FuncRef.Host) "host" else "core"
            error("Indirect $kind call result count mismatch for signature '${ref.signature}'")
        }
        return rawResults
    }

    private fun invokeHost(ref: FuncRef.Host, args: Array<Any?>): Array<Any?>? {
        val sig = ref.signature
        val parsed = parseSignature(sig)
        val paramCodes = parsed.paramCodes
        val resultCodes = parsed.resultCodes
        if (args.size != paramCodes.size) {
            error("Indirect host call argument count mismatch: expected ${paramCodes.size}, got ${args.size}")
        }
        val packed = if (paramCodes.isEmpty()) {
            EMPTY_LONGS
        } else {
            LongArray(paramCodes.size).also { out ->
                for (i in paramCodes.indices) {
                    out[i] = when (paramCodes[i].toInt().toChar()) {
                        'I' -> (args[i] as Int).toLong()
                        'J' -> args[i] as Long
                        'F' -> java.lang.Float.floatToRawIntBits(args[i] as Float).toLong()
                        'D' -> java.lang.Double.doubleToRawLongBits(args[i] as Double)
                        'R', 'E' -> {
                            if (args[i] == null) 0L
                            else error("HostTrampoline cannot marshal non-null reference arguments for signature '$sig'")
                        }
                        'X' -> error("HostTrampoline cannot marshal v128 arguments across LongArray boundary for signature '$sig'")
                        'N', 'Z' -> error("HostTrampoline cannot marshal exnref arguments across LongArray boundary for signature '$sig'")
                        else -> error("Unsupported parameter signature code '${paramCodes[i].toInt().toChar()}' in '$sig'")
                    }
                }
            }
        }
        val rawResults = ref.trampoline.call(packed)
        if (resultCodes.isEmpty()) return null
        if (rawResults == null || rawResults.size != resultCodes.size) {
            error("Indirect host call result count mismatch for signature '$sig'")
        }
        val out = arrayOfNulls<Any?>(resultCodes.size)
        for (i in resultCodes.indices) {
            out[i] = when (resultCodes[i].toInt().toChar()) {
                'I' -> rawResults[i].toInt()
                'J' -> rawResults[i]
                'F' -> java.lang.Float.intBitsToFloat(rawResults[i].toInt())
                'D' -> java.lang.Double.longBitsToDouble(rawResults[i])
                'R', 'E' -> if (rawResults[i] == 0L) null else error("HostTrampoline cannot return non-null references")
                'X' -> error("HostTrampoline cannot return v128 across LongArray boundary for signature '$sig'")
                'N', 'Z' -> error("HostTrampoline cannot return exnref across LongArray boundary for signature '$sig'")
                else -> error("Unsupported result signature code '${resultCodes[i].toInt().toChar()}' in '$sig'")
            }
        }
        return out
    }

    private fun invokeCoreViaIndirect(
        owner: CoreModuleInstance,
        funcIndex: Int,
        sig: String,
        args: LongArray,
    ): LongArray? {
        val parsed = parseSignature(sig)
        val paramCodes = parsed.paramCodes
        val resultCodes = parsed.resultCodes
        if (args.size != paramCodes.size) {
            error("Indirect core call argument count mismatch: expected ${paramCodes.size}, got ${args.size}")
        }
        val objArgs = if (paramCodes.isEmpty()) {
            EMPTY_OBJECTS
        } else {
            arrayOfNulls<Any?>(paramCodes.size).also { out ->
                for (i in paramCodes.indices) {
                    out[i] = when (paramCodes[i].toInt().toChar()) {
                        'I' -> args[i].toInt()
                        'J' -> args[i]
                        'F' -> java.lang.Float.intBitsToFloat(args[i].toInt())
                        'D' -> java.lang.Double.longBitsToDouble(args[i])
                        'R', 'E' -> if (args[i] == 0L) null else error("Cannot marshal non-null reference arguments across LongArray boundary for signature '$sig'")
                        'X' -> error("Cannot marshal v128 arguments across LongArray boundary for signature '$sig'")
                        'N', 'Z' -> error("Cannot marshal exnref arguments across LongArray boundary for signature '$sig'")
                        else -> error("Unsupported parameter signature code '${paramCodes[i].toInt().toChar()}' in '$sig'")
                    }
                }
            }
        }
        val res = owner.invokeIndirect(funcIndex, objArgs)
        if (resultCodes.isEmpty()) return null
        if (res == null || res.size != resultCodes.size) {
            error("Indirect core call result count mismatch for signature '$sig'")
        }
        val out = LongArray(resultCodes.size)
        for (i in resultCodes.indices) {
            out[i] = when (resultCodes[i].toInt().toChar()) {
                'I' -> (res[i] as Int).toLong()
                'J' -> res[i] as Long
                'F' -> java.lang.Float.floatToRawIntBits(res[i] as Float).toLong()
                'D' -> java.lang.Double.doubleToRawLongBits(res[i] as Double)
                'R', 'E' -> if (res[i] == null) 0L else error("Cannot marshal non-null reference results across LongArray boundary for signature '$sig'")
                'X' -> error("Cannot marshal v128 results across LongArray boundary for signature '$sig'")
                'N', 'Z' -> error("Cannot marshal exnref results across LongArray boundary for signature '$sig'")
                else -> error("Unsupported result signature code '${resultCodes[i].toInt().toChar()}' in '$sig'")
            }
        }
        return out
    }

    internal fun parseSignature(sig: String): ParsedSignature {
        signatureCache[sig]?.let { return it }
        val closeParen = sig.indexOf(')')
        if (sig.isEmpty() || sig[0] != '(' || closeParen < 1) {
            error("Malformed FuncRef signature '$sig'")
        }
        val paramLen = closeParen - 1
        val paramCodes = if (paramLen == 0) {
            EMPTY_BYTES
        } else {
            ByteArray(paramLen) { i ->
                val c = sig[1 + i]
                if (!isSupportedCode(c)) {
                    error("Unsupported parameter signature code '$c' in '$sig'")
                }
                c.code.toByte()
            }
        }
        val resStart = closeParen + 1
        val resLen = sig.length - resStart
        val resultCodes = if (resLen == 0 || (resLen == 1 && sig[resStart] == 'V')) {
            EMPTY_BYTES
        } else {
            ByteArray(resLen) { i ->
                val c = sig[resStart + i]
                if (!isSupportedCode(c)) {
                    error("Unsupported result signature code '$c' in '$sig'")
                }
                c.code.toByte()
            }
        }
        val parsed = ParsedSignature(paramCodes, resultCodes)
        signatureCache.putIfAbsent(sig, parsed)
        return parsed
    }

    private fun isSupportedCode(c: Char): Boolean =
        c == 'I' || c == 'J' || c == 'F' || c == 'D' || c == 'X' || c == 'R' || c == 'E' || c == 'N' || c == 'Z'
}
