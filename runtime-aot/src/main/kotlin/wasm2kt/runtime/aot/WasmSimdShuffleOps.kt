@file:JvmName("WasmSimdShuffleOps")
@file:OptIn(InternalWasm2KtApi::class)

package wasm2kt.runtime.aot

import wasm2kt.runtime.canonical.InternalWasm2KtApi

/**
 * Stateless static helpers for WebAssembly SIMD128 byte-lane permutation instructions
 * (`i8x16.shuffle`, `i8x16.swizzle`) operating on 64-bit half-vectors (ADR-0029).
 */

@InternalWasm2KtApi
fun i8x8ShuffleHalf(aLo: Long, aHi: Long, bLo: Long, bHi: Long, mask8: Long): Long {
    var res = 0L
    var shift = 0
    while (shift < 64) {
        val idx = ((mask8 ushr shift) and 0xFFL).toInt()
        val byteVal = when {
            idx < 8 -> (aLo ushr (idx shl 3)) and 0xFFL
            idx < 16 -> (aHi ushr ((idx - 8) shl 3)) and 0xFFL
            idx < 24 -> (bLo ushr ((idx - 16) shl 3)) and 0xFFL
            else -> (bHi ushr ((idx - 24) shl 3)) and 0xFFL
        }
        res = res or (byteVal shl shift)
        shift += 8
    }
    return res
}

@InternalWasm2KtApi
fun i8x8SwizzleHalf(tableLo: Long, tableHi: Long, idx8: Long): Long {
    var res = 0L
    var shift = 0
    while (shift < 64) {
        val idx = ((idx8 ushr shift) and 0xFFL).toInt()
        val byteVal = when {
            idx < 8 -> (tableLo ushr (idx shl 3)) and 0xFFL
            idx < 16 -> (tableHi ushr ((idx - 8) shl 3)) and 0xFFL
            else -> 0L
        }
        res = res or (byteVal shl shift)
        shift += 8
    }
    return res
}
