@file:JvmName("WasmSimdMemOps")
@file:OptIn(InternalWasm2KtApi::class)

package wasm2kt.runtime.aot

import wasm2kt.runtime.canonical.InternalWasm2KtApi

/**
 * Stateless static helpers for 128-bit SIMD memory bounds checks, atomic 16-byte stores, and
 * widening load lane expansion (ADR-0029).
 *
 * Uses top-level `@file:JvmName` static functions (zero `INSTANCE` field, zero `<clinit>`, and
 * zero central dispatchers) so R8 strips unused methods cleanly on Android API 26+.
 */

// ---------------------------------------------------------------- 16-byte bounds checks

@InternalWasm2KtApi
fun checkV128Bounds(addr: Int, mem: LinearMemory): Int =
    checkBounds0(addr, 16, mem.byteLength())

@InternalWasm2KtApi
fun checkV128Bounds(addr: Int, mem: LinearMemory, offset: Int): Int =
    checkBoundsOffset(addr, offset, 16, mem.byteLength())

@InternalWasm2KtApi
fun checkV128Bounds(addr: Int, data: ByteArray): Int =
    checkBounds0(addr, 16, data.size)

@InternalWasm2KtApi
fun checkV128Bounds(addr: Int, data: ByteArray, offset: Int): Int =
    checkBoundsOffset(addr, offset, 16, data.size)

@InternalWasm2KtApi
fun checkV128BoundsBounded(addr: Int, byteLength: Int): Int =
    checkBounds0(addr, 16, byteLength)

@InternalWasm2KtApi
fun checkV128BoundsBounded(addr: Int, offset: Int, byteLength: Int): Int =
    checkBoundsOffset(addr, offset, 16, byteLength)

// ---------------------------------------------------------------- atomic 16-byte stores

@InternalWasm2KtApi
fun storeV128(addr: Int, lo: Long, hi: Long, mem: LinearMemory) {
    val ea = checkBounds0(addr, 16, mem.byteLength())
    val data = mem.backingArray()
    writeI64LE(data, ea, lo)
    writeI64LE(data, ea + 8, hi)
}

@InternalWasm2KtApi
fun storeV128(addr: Int, lo: Long, hi: Long, mem: LinearMemory, offset: Int) {
    val ea = checkBoundsOffset(addr, offset, 16, mem.byteLength())
    val data = mem.backingArray()
    writeI64LE(data, ea, lo)
    writeI64LE(data, ea + 8, hi)
}

@InternalWasm2KtApi
fun storeV128(addr: Int, lo: Long, hi: Long, data: ByteArray) {
    val ea = checkBounds0(addr, 16, data.size)
    writeI64LE(data, ea, lo)
    writeI64LE(data, ea + 8, hi)
}

@InternalWasm2KtApi
fun storeV128(addr: Int, lo: Long, hi: Long, data: ByteArray, offset: Int) {
    val ea = checkBoundsOffset(addr, offset, 16, data.size)
    writeI64LE(data, ea, lo)
    writeI64LE(data, ea + 8, hi)
}

@InternalWasm2KtApi
fun storeV128Bounded(addr: Int, lo: Long, hi: Long, data: ByteArray, byteLength: Int) {
    val ea = checkBounds0(addr, 16, byteLength)
    writeI64LE(data, ea, lo)
    writeI64LE(data, ea + 8, hi)
}

@InternalWasm2KtApi
fun storeV128Bounded(addr: Int, lo: Long, hi: Long, data: ByteArray, offset: Int, byteLength: Int) {
    val ea = checkBoundsOffset(addr, offset, 16, byteLength)
    writeI64LE(data, ea, lo)
    writeI64LE(data, ea + 8, hi)
}

// ---------------------------------------------------------------- widening 64-bit half-vector expansion

/** Sign-extends 4 packed `i8` lanes in [packed4] into 4 packed `i16` lanes in a 64-bit half-vector. */
@InternalWasm2KtApi
fun extendI8x4ToI16x4S(packed4: Int): Long {
    val b0 = (packed4.toByte().toInt() and 0xFFFF).toLong()
    val b1 = (((packed4 ushr 8).toByte().toInt() and 0xFFFF).toLong()) shl 16
    val b2 = (((packed4 ushr 16).toByte().toInt() and 0xFFFF).toLong()) shl 32
    val b3 = (((packed4 ushr 24).toByte().toInt() and 0xFFFF).toLong()) shl 48
    return b0 or b1 or b2 or b3
}

/** Zero-extends 4 packed `u8` lanes in [packed4] into 4 packed `i16` lanes in a 64-bit half-vector. */
@InternalWasm2KtApi
fun extendI8x4ToI16x4U(packed4: Int): Long {
    val b0 = (packed4 and 0xFF).toLong()
    val b1 = ((packed4 ushr 8) and 0xFF).toLong() shl 16
    val b2 = ((packed4 ushr 16) and 0xFF).toLong() shl 32
    val b3 = ((packed4 ushr 24) and 0xFF).toLong() shl 48
    return b0 or b1 or b2 or b3
}

/** Sign-extends 2 packed `i16` lanes in [packed2] into 2 packed `i32` lanes in a 64-bit half-vector. */
@InternalWasm2KtApi
fun extendI16x2ToI32x2S(packed2: Int): Long {
    val s0 = packed2.toShort().toInt().toLong() and 0xFFFF_FFFFL
    val s1 = (packed2 shr 16).toLong() shl 32
    return s0 or s1
}

/** Zero-extends 2 packed `u16` lanes in [packed2] into 2 packed `i32` lanes in a 64-bit half-vector. */
@InternalWasm2KtApi
fun extendI16x2ToI32x2U(packed2: Int): Long {
    val s0 = (packed2 and 0xFFFF).toLong()
    val s1 = ((packed2 ushr 16) and 0xFFFF).toLong() shl 32
    return s0 or s1
}
