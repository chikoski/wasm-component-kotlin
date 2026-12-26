@file:JvmName("WasmSimdIntOps")
@file:OptIn(InternalWasm2KtApi::class)

package wasm2kt.runtime.aot

import wasm2kt.runtime.canonical.InternalWasm2KtApi

/**
 * Stateless static helpers for WebAssembly Fixed-Width SIMD128 integer lane operations
 * (`i8x16`, `i16x8`, `i32x4`, `i64x2`) operating on 64-bit half-vectors (ADR-0029).
 *
 * Uses top-level `@file:JvmName` static functions (zero `INSTANCE` field, zero `<clinit>`, zero
 * central dispatchers) so R8 tree-shakes unused SIMD operations cleanly on Android API 26+.
 */

// ---------------------------------------------------------------- i8x8 (half of i8x16)

@InternalWasm2KtApi
fun i8x8Eq(a: Long, b: Long): Long {
    var res = 0L
    var shift = 0
    while (shift < 64) {
        if (((a ushr shift) and 0xFFL) == ((b ushr shift) and 0xFFL)) res = res or (0xFFL shl shift)
        shift += 8
    }
    return res
}

@InternalWasm2KtApi
fun i8x8Ne(a: Long, b: Long): Long = i8x8Eq(a, b).inv()

@InternalWasm2KtApi
fun i8x8LtS(a: Long, b: Long): Long {
    var res = 0L
    var shift = 0
    while (shift < 64) {
        if ((a ushr shift).toByte().toInt() < (b ushr shift).toByte().toInt()) res = res or (0xFFL shl shift)
        shift += 8
    }
    return res
}

@InternalWasm2KtApi
fun i8x8LtU(a: Long, b: Long): Long {
    var res = 0L
    var shift = 0
    while (shift < 64) {
        if (((a ushr shift).toInt() and 0xFF) < ((b ushr shift).toInt() and 0xFF)) res = res or (0xFFL shl shift)
        shift += 8
    }
    return res
}

@InternalWasm2KtApi
fun i8x8GtS(a: Long, b: Long): Long = i8x8LtS(b, a)

@InternalWasm2KtApi
fun i8x8GtU(a: Long, b: Long): Long = i8x8LtU(b, a)

@InternalWasm2KtApi
fun i8x8LeS(a: Long, b: Long): Long = i8x8LtS(b, a).inv()

@InternalWasm2KtApi
fun i8x8LeU(a: Long, b: Long): Long = i8x8LtU(b, a).inv()

@InternalWasm2KtApi
fun i8x8GeS(a: Long, b: Long): Long = i8x8LtS(a, b).inv()

@InternalWasm2KtApi
fun i8x8GeU(a: Long, b: Long): Long = i8x8LtU(a, b).inv()

@InternalWasm2KtApi
fun i8x8Abs(a: Long): Long {
    var res = 0L
    var shift = 0
    while (shift < 64) {
        val v = (a ushr shift).toByte().toInt()
        val r = if (v < 0) -v else v
        res = res or ((r.toLong() and 0xFFL) shl shift)
        shift += 8
    }
    return res
}

@InternalWasm2KtApi
fun i8x8Neg(a: Long): Long = i8x8Sub(0L, a)

@InternalWasm2KtApi
fun i8x8Popcnt(a: Long): Long {
    var x = a - ((a ushr 1) and 0x5555_5555_5555_5555L)
    x = (x and 0x3333_3333_3333_3333L) + ((x ushr 2) and 0x3333_3333_3333_3333L)
    return (x + (x ushr 4)) and 0x0F0F_0F0F_0F0F_0F0FL
}

@InternalWasm2KtApi
fun i8x16AllTrue(lo: Long, hi: Long): Int {
    val loZero = (lo - 0x0101_0101_0101_0101L) and lo.inv() and -0x7F7F_7F7F_7F7F_7F80L
    val hiZero = (hi - 0x0101_0101_0101_0101L) and hi.inv() and -0x7F7F_7F7F_7F7F_7F80L
    return if ((loZero or hiZero) == 0L) 1 else 0
}

@InternalWasm2KtApi
fun i8x16Bitmask(lo: Long, hi: Long): Int {
    var mask = 0
    for (i in 0..7) {
        val bitShift = i * 8 + 7
        if (((lo ushr bitShift) and 1L) != 0L) mask = mask or (1 shl i)
        if (((hi ushr bitShift) and 1L) != 0L) mask = mask or (1 shl (i + 8))
    }
    return mask
}

@InternalWasm2KtApi
fun i8x8Shl(a: Long, shift: Int): Long {
    val s = shift and 7
    val mask = ((0xFF shl s) and 0xFF).toLong() * 0x0101_0101_0101_0101L
    return (a shl s) and mask
}

@InternalWasm2KtApi
fun i8x8ShrU(a: Long, shift: Int): Long {
    val s = shift and 7
    val mask = (0xFF ushr s).toLong() * 0x0101_0101_0101_0101L
    return (a ushr s) and mask
}

@InternalWasm2KtApi
fun i8x8ShrS(a: Long, shift: Int): Long {
    val s = shift and 7
    var res = 0L
    var bit = 0
    while (bit < 64) {
        val r = ((a ushr bit).toByte().toInt() shr s) and 0xFF
        res = res or (r.toLong() shl bit)
        bit += 8
    }
    return res
}

@InternalWasm2KtApi
fun i8x8Add(a: Long, b: Long): Long {
    val loSum = (a and 0x7F7F_7F7F_7F7F_7F7FL) + (b and 0x7F7F_7F7F_7F7F_7F7FL)
    return loSum xor ((a xor b) and -0x7F7F_7F7F_7F7F_7F80L)
}

@InternalWasm2KtApi
fun i8x8Sub(a: Long, b: Long): Long {
    val diff = (a or -0x7F7F_7F7F_7F7F_7F80L) - (b and 0x7F7F_7F7F_7F7F_7F7FL)
    return diff xor ((a xor b.inv()) and -0x7F7F_7F7F_7F7F_7F80L)
}

@InternalWasm2KtApi
fun i8x8AddSatS(a: Long, b: Long): Long {
    var res = 0L
    var shift = 0
    while (shift < 64) {
        val sum = (a ushr shift).toByte().toInt() + (b ushr shift).toByte().toInt()
        val sat = if (sum > 127) 127 else if (sum < -128) -128 else sum
        res = res or ((sat.toLong() and 0xFFL) shl shift)
        shift += 8
    }
    return res
}

@InternalWasm2KtApi
fun i8x8AddSatU(a: Long, b: Long): Long {
    var res = 0L
    var shift = 0
    while (shift < 64) {
        val sum = ((a ushr shift).toInt() and 0xFF) + ((b ushr shift).toInt() and 0xFF)
        val sat = if (sum > 255) 255 else sum
        res = res or (sat.toLong() shl shift)
        shift += 8
    }
    return res
}

@InternalWasm2KtApi
fun i8x8SubSatS(a: Long, b: Long): Long {
    var res = 0L
    var shift = 0
    while (shift < 64) {
        val diff = (a ushr shift).toByte().toInt() - (b ushr shift).toByte().toInt()
        val sat = if (diff > 127) 127 else if (diff < -128) -128 else diff
        res = res or ((sat.toLong() and 0xFFL) shl shift)
        shift += 8
    }
    return res
}

@InternalWasm2KtApi
fun i8x8SubSatU(a: Long, b: Long): Long {
    var res = 0L
    var shift = 0
    while (shift < 64) {
        val diff = ((a ushr shift).toInt() and 0xFF) - ((b ushr shift).toInt() and 0xFF)
        val sat = if (diff < 0) 0 else diff
        res = res or (sat.toLong() shl shift)
        shift += 8
    }
    return res
}

@InternalWasm2KtApi
fun i8x8MinS(a: Long, b: Long): Long {
    var res = 0L
    var shift = 0
    while (shift < 64) {
        val va = (a ushr shift).toByte().toInt()
        val vb = (b ushr shift).toByte().toInt()
        res = res or (((if (va < vb) va else vb).toLong() and 0xFFL) shl shift)
        shift += 8
    }
    return res
}

@InternalWasm2KtApi
fun i8x8MinU(a: Long, b: Long): Long {
    var res = 0L
    var shift = 0
    while (shift < 64) {
        val va = (a ushr shift).toInt() and 0xFF
        val vb = (b ushr shift).toInt() and 0xFF
        res = res or ((if (va < vb) va else vb).toLong() shl shift)
        shift += 8
    }
    return res
}

@InternalWasm2KtApi
fun i8x8MaxS(a: Long, b: Long): Long {
    var res = 0L
    var shift = 0
    while (shift < 64) {
        val va = (a ushr shift).toByte().toInt()
        val vb = (b ushr shift).toByte().toInt()
        res = res or (((if (va > vb) va else vb).toLong() and 0xFFL) shl shift)
        shift += 8
    }
    return res
}

@InternalWasm2KtApi
fun i8x8MaxU(a: Long, b: Long): Long {
    var res = 0L
    var shift = 0
    while (shift < 64) {
        val va = (a ushr shift).toInt() and 0xFF
        val vb = (b ushr shift).toInt() and 0xFF
        res = res or ((if (va > vb) va else vb).toLong() shl shift)
        shift += 8
    }
    return res
}

@InternalWasm2KtApi
fun i8x8AvgrU(a: Long, b: Long): Long {
    var res = 0L
    var shift = 0
    while (shift < 64) {
        val va = (a ushr shift).toInt() and 0xFF
        val vb = (b ushr shift).toInt() and 0xFF
        res = res or (((va + vb + 1) ushr 1).toLong() shl shift)
        shift += 8
    }
    return res
}

@InternalWasm2KtApi
fun i8x8NarrowI16x8S(lo: Long, hi: Long): Long {
    var res = 0L
    for (i in 0..3) {
        val vLo = (lo ushr (i * 16)).toShort().toInt()
        val sLo = if (vLo > 127) 127 else if (vLo < -128) -128 else vLo
        res = res or ((sLo.toLong() and 0xFFL) shl (i * 8))
        val vHi = (hi ushr (i * 16)).toShort().toInt()
        val sHi = if (vHi > 127) 127 else if (vHi < -128) -128 else vHi
        res = res or ((sHi.toLong() and 0xFFL) shl ((i + 4) * 8))
    }
    return res
}

@InternalWasm2KtApi
fun i8x8NarrowI16x8U(lo: Long, hi: Long): Long {
    var res = 0L
    for (i in 0..3) {
        val vLo = (lo ushr (i * 16)).toShort().toInt()
        val sLo = if (vLo > 255) 255 else if (vLo < 0) 0 else vLo
        res = res or (sLo.toLong() shl (i * 8))
        val vHi = (hi ushr (i * 16)).toShort().toInt()
        val sHi = if (vHi > 255) 255 else if (vHi < 0) 0 else vHi
        res = res or (sHi.toLong() shl ((i + 4) * 8))
    }
    return res
}

// ---------------------------------------------------------------- i16x4 (half of i16x8)

@InternalWasm2KtApi
fun i16x4Eq(a: Long, b: Long): Long {
    var res = 0L
    var shift = 0
    while (shift < 64) {
        if (((a ushr shift) and 0xFFFFL) == ((b ushr shift) and 0xFFFFL)) res = res or (0xFFFFL shl shift)
        shift += 16
    }
    return res
}

@InternalWasm2KtApi
fun i16x4Ne(a: Long, b: Long): Long = i16x4Eq(a, b).inv()

@InternalWasm2KtApi
fun i16x4LtS(a: Long, b: Long): Long {
    var res = 0L
    var shift = 0
    while (shift < 64) {
        if ((a ushr shift).toShort().toInt() < (b ushr shift).toShort().toInt()) res = res or (0xFFFFL shl shift)
        shift += 16
    }
    return res
}

@InternalWasm2KtApi
fun i16x4LtU(a: Long, b: Long): Long {
    var res = 0L
    var shift = 0
    while (shift < 64) {
        if (((a ushr shift).toInt() and 0xFFFF) < ((b ushr shift).toInt() and 0xFFFF)) res = res or (0xFFFFL shl shift)
        shift += 16
    }
    return res
}

@InternalWasm2KtApi
fun i16x4GtS(a: Long, b: Long): Long = i16x4LtS(b, a)

@InternalWasm2KtApi
fun i16x4GtU(a: Long, b: Long): Long = i16x4LtU(b, a)

@InternalWasm2KtApi
fun i16x4LeS(a: Long, b: Long): Long = i16x4LtS(b, a).inv()

@InternalWasm2KtApi
fun i16x4LeU(a: Long, b: Long): Long = i16x4LtU(b, a).inv()

@InternalWasm2KtApi
fun i16x4GeS(a: Long, b: Long): Long = i16x4LtS(a, b).inv()

@InternalWasm2KtApi
fun i16x4GeU(a: Long, b: Long): Long = i16x4LtU(a, b).inv()

@InternalWasm2KtApi
fun i16x4Abs(a: Long): Long {
    var res = 0L
    var shift = 0
    while (shift < 64) {
        val v = (a ushr shift).toShort().toInt()
        val r = if (v < 0) -v else v
        res = res or ((r.toLong() and 0xFFFFL) shl shift)
        shift += 16
    }
    return res
}

@InternalWasm2KtApi
fun i16x4Neg(a: Long): Long = i16x4Sub(0L, a)

@InternalWasm2KtApi
fun i16x8AllTrue(lo: Long, hi: Long): Int {
    val loZero = (lo - 0x0001_0001_0001_0001L) and lo.inv() and -0x7FFF_7FFF_7FFF_8000L
    val hiZero = (hi - 0x0001_0001_0001_0001L) and hi.inv() and -0x7FFF_7FFF_7FFF_8000L
    return if ((loZero or hiZero) == 0L) 1 else 0
}

@InternalWasm2KtApi
fun i16x8Bitmask(lo: Long, hi: Long): Int {
    var mask = 0
    for (i in 0..3) {
        val bitShift = i * 16 + 15
        if (((lo ushr bitShift) and 1L) != 0L) mask = mask or (1 shl i)
        if (((hi ushr bitShift) and 1L) != 0L) mask = mask or (1 shl (i + 4))
    }
    return mask
}

@InternalWasm2KtApi
fun i16x4Shl(a: Long, shift: Int): Long {
    val s = shift and 15
    val mask = ((0xFFFF shl s) and 0xFFFF).toLong() * 0x0001_0001_0001_0001L
    return (a shl s) and mask
}

@InternalWasm2KtApi
fun i16x4ShrU(a: Long, shift: Int): Long {
    val s = shift and 15
    val mask = (0xFFFF ushr s).toLong() * 0x0001_0001_0001_0001L
    return (a ushr s) and mask
}

@InternalWasm2KtApi
fun i16x4ShrS(a: Long, shift: Int): Long {
    val s = shift and 15
    var res = 0L
    var bit = 0
    while (bit < 64) {
        val r = ((a ushr bit).toShort().toInt() shr s) and 0xFFFF
        res = res or (r.toLong() shl bit)
        bit += 16
    }
    return res
}

@InternalWasm2KtApi
fun i16x4Add(a: Long, b: Long): Long {
    val loSum = (a and 0x7FFF_7FFF_7FFF_7FFFL) + (b and 0x7FFF_7FFF_7FFF_7FFFL)
    return loSum xor ((a xor b) and -0x7FFF_7FFF_7FFF_8000L)
}

@InternalWasm2KtApi
fun i16x4Sub(a: Long, b: Long): Long {
    val diff = (a or -0x7FFF_7FFF_7FFF_8000L) - (b and 0x7FFF_7FFF_7FFF_7FFFL)
    return diff xor ((a xor b.inv()) and -0x7FFF_7FFF_7FFF_8000L)
}

@InternalWasm2KtApi
fun i16x4AddSatS(a: Long, b: Long): Long {
    var res = 0L
    var shift = 0
    while (shift < 64) {
        val sum = (a ushr shift).toShort().toInt() + (b ushr shift).toShort().toInt()
        val sat = if (sum > 32767) 32767 else if (sum < -32768) -32768 else sum
        res = res or ((sat.toLong() and 0xFFFFL) shl shift)
        shift += 16
    }
    return res
}

@InternalWasm2KtApi
fun i16x4AddSatU(a: Long, b: Long): Long {
    var res = 0L
    var shift = 0
    while (shift < 64) {
        val sum = ((a ushr shift).toInt() and 0xFFFF) + ((b ushr shift).toInt() and 0xFFFF)
        val sat = if (sum > 65535) 65535 else sum
        res = res or (sat.toLong() shl shift)
        shift += 16
    }
    return res
}

@InternalWasm2KtApi
fun i16x4SubSatS(a: Long, b: Long): Long {
    var res = 0L
    var shift = 0
    while (shift < 64) {
        val diff = (a ushr shift).toShort().toInt() - (b ushr shift).toShort().toInt()
        val sat = if (diff > 32767) 32767 else if (diff < -32768) -32768 else diff
        res = res or ((sat.toLong() and 0xFFFFL) shl shift)
        shift += 16
    }
    return res
}

@InternalWasm2KtApi
fun i16x4SubSatU(a: Long, b: Long): Long {
    var res = 0L
    var shift = 0
    while (shift < 64) {
        val diff = ((a ushr shift).toInt() and 0xFFFF) - ((b ushr shift).toInt() and 0xFFFF)
        val sat = if (diff < 0) 0 else diff
        res = res or (sat.toLong() shl shift)
        shift += 16
    }
    return res
}

@InternalWasm2KtApi
fun i16x4Mul(a: Long, b: Long): Long {
    var res = 0L
    var shift = 0
    while (shift < 64) {
        val prod = ((a ushr shift).toInt() and 0xFFFF) * ((b ushr shift).toInt() and 0xFFFF)
        res = res or ((prod.toLong() and 0xFFFFL) shl shift)
        shift += 16
    }
    return res
}

@InternalWasm2KtApi
fun i16x4MinS(a: Long, b: Long): Long {
    var res = 0L
    var shift = 0
    while (shift < 64) {
        val va = (a ushr shift).toShort().toInt()
        val vb = (b ushr shift).toShort().toInt()
        res = res or (((if (va < vb) va else vb).toLong() and 0xFFFFL) shl shift)
        shift += 16
    }
    return res
}

@InternalWasm2KtApi
fun i16x4MinU(a: Long, b: Long): Long {
    var res = 0L
    var shift = 0
    while (shift < 64) {
        val va = (a ushr shift).toInt() and 0xFFFF
        val vb = (b ushr shift).toInt() and 0xFFFF
        res = res or ((if (va < vb) va else vb).toLong() shl shift)
        shift += 16
    }
    return res
}

@InternalWasm2KtApi
fun i16x4MaxS(a: Long, b: Long): Long {
    var res = 0L
    var shift = 0
    while (shift < 64) {
        val va = (a ushr shift).toShort().toInt()
        val vb = (b ushr shift).toShort().toInt()
        res = res or (((if (va > vb) va else vb).toLong() and 0xFFFFL) shl shift)
        shift += 16
    }
    return res
}

@InternalWasm2KtApi
fun i16x4MaxU(a: Long, b: Long): Long {
    var res = 0L
    var shift = 0
    while (shift < 64) {
        val va = (a ushr shift).toInt() and 0xFFFF
        val vb = (b ushr shift).toInt() and 0xFFFF
        res = res or ((if (va > vb) va else vb).toLong() shl shift)
        shift += 16
    }
    return res
}

@InternalWasm2KtApi
fun i16x4AvgrU(a: Long, b: Long): Long {
    var res = 0L
    var shift = 0
    while (shift < 64) {
        val va = (a ushr shift).toInt() and 0xFFFF
        val vb = (b ushr shift).toInt() and 0xFFFF
        res = res or (((va + vb + 1) ushr 1).toLong() shl shift)
        shift += 16
    }
    return res
}

@InternalWasm2KtApi
fun i16x4Q15mulrSatS(a: Long, b: Long): Long {
    var res = 0L
    var shift = 0
    while (shift < 64) {
        val va = (a ushr shift).toShort().toInt()
        val vb = (b ushr shift).toShort().toInt()
        val prod = (va * vb + 0x4000) shr 15
        val sat = if (prod > 32767) 32767 else prod
        res = res or ((sat.toLong() and 0xFFFFL) shl shift)
        shift += 16
    }
    return res
}

@InternalWasm2KtApi
fun i16x4NarrowI32x4S(lo: Long, hi: Long): Long {
    val v0 = lo.toInt()
    val l0 = (if (v0 > 32767) 32767 else if (v0 < -32768) -32768 else v0).toLong() and 0xFFFFL
    val v1 = (lo shr 32).toInt()
    val l1 = (if (v1 > 32767) 32767 else if (v1 < -32768) -32768 else v1).toLong() and 0xFFFFL
    val v2 = hi.toInt()
    val l2 = (if (v2 > 32767) 32767 else if (v2 < -32768) -32768 else v2).toLong() and 0xFFFFL
    val v3 = (hi shr 32).toInt()
    val l3 = (if (v3 > 32767) 32767 else if (v3 < -32768) -32768 else v3).toLong() and 0xFFFFL
    return l0 or (l1 shl 16) or (l2 shl 32) or (l3 shl 48)
}

@InternalWasm2KtApi
fun i16x4NarrowI32x4U(lo: Long, hi: Long): Long {
    val v0 = lo.toInt()
    val l0 = (if (v0 > 65535) 65535 else if (v0 < 0) 0 else v0).toLong()
    val v1 = (lo shr 32).toInt()
    val l1 = (if (v1 > 65535) 65535 else if (v1 < 0) 0 else v1).toLong()
    val v2 = hi.toInt()
    val l2 = (if (v2 > 65535) 65535 else if (v2 < 0) 0 else v2).toLong()
    val v3 = (hi shr 32).toInt()
    val l3 = (if (v3 > 65535) 65535 else if (v3 < 0) 0 else v3).toLong()
    return l0 or (l1 shl 16) or (l2 shl 32) or (l3 shl 48)
}

@InternalWasm2KtApi
fun i16x4ExtaddPairwiseI8x8S(x: Long): Long {
    var res = 0L
    for (i in 0..3) {
        val b0 = (x ushr (i * 16)).toByte().toInt()
        val b1 = (x ushr (i * 16 + 8)).toByte().toInt()
        res = res or (((b0 + b1).toLong() and 0xFFFFL) shl (i * 16))
    }
    return res
}

@InternalWasm2KtApi
fun i16x4ExtaddPairwiseI8x8U(x: Long): Long {
    var res = 0L
    for (i in 0..3) {
        val b0 = (x ushr (i * 16)).toInt() and 0xFF
        val b1 = (x ushr (i * 16 + 8)).toInt() and 0xFF
        res = res or ((b0 + b1).toLong() shl (i * 16))
    }
    return res
}

@InternalWasm2KtApi
fun i16x4ExtmulI8x4S(a4: Int, b4: Int): Long {
    val p0 = (a4.toByte().toInt() * b4.toByte().toInt()).toLong() and 0xFFFFL
    val p1 = (((a4 ushr 8).toByte().toInt() * (b4 ushr 8).toByte().toInt()).toLong() and 0xFFFFL) shl 16
    val p2 = (((a4 ushr 16).toByte().toInt() * (b4 ushr 16).toByte().toInt()).toLong() and 0xFFFFL) shl 32
    val p3 = (((a4 ushr 24).toByte().toInt() * (b4 ushr 24).toByte().toInt()).toLong() and 0xFFFFL) shl 48
    return p0 or p1 or p2 or p3
}

@InternalWasm2KtApi
fun i16x4ExtmulI8x4U(a4: Int, b4: Int): Long {
    val p0 = ((a4 and 0xFF) * (b4 and 0xFF)).toLong()
    val p1 = (((a4 ushr 8) and 0xFF) * ((b4 ushr 8) and 0xFF)).toLong() shl 16
    val p2 = (((a4 ushr 16) and 0xFF) * ((b4 ushr 16) and 0xFF)).toLong() shl 32
    val p3 = (((a4 ushr 24) and 0xFF) * ((b4 ushr 24) and 0xFF)).toLong() shl 48
    return p0 or p1 or p2 or p3
}

// ---------------------------------------------------------------- i32x2 (half of i32x4)

private fun packI32x2(l0: Int, l1: Int): Long =
    (l0.toLong() and 0xFFFF_FFFFL) or (l1.toLong() shl 32)

@InternalWasm2KtApi
fun i32x2Eq(a: Long, b: Long): Long = packI32x2(
    if (a.toInt() == b.toInt()) -1 else 0,
    if ((a ushr 32).toInt() == (b ushr 32).toInt()) -1 else 0,
)

@InternalWasm2KtApi
fun i32x2Ne(a: Long, b: Long): Long = i32x2Eq(a, b).inv()

@InternalWasm2KtApi
fun i32x2LtS(a: Long, b: Long): Long = packI32x2(
    if (a.toInt() < b.toInt()) -1 else 0,
    if ((a ushr 32).toInt() < (b ushr 32).toInt()) -1 else 0,
)

@InternalWasm2KtApi
fun i32x2LtU(a: Long, b: Long): Long = packI32x2(
    if (Integer.compareUnsigned(a.toInt(), b.toInt()) < 0) -1 else 0,
    if (Integer.compareUnsigned((a ushr 32).toInt(), (b ushr 32).toInt()) < 0) -1 else 0,
)

@InternalWasm2KtApi
fun i32x2GtS(a: Long, b: Long): Long = i32x2LtS(b, a)

@InternalWasm2KtApi
fun i32x2GtU(a: Long, b: Long): Long = i32x2LtU(b, a)

@InternalWasm2KtApi
fun i32x2LeS(a: Long, b: Long): Long = i32x2LtS(b, a).inv()

@InternalWasm2KtApi
fun i32x2LeU(a: Long, b: Long): Long = i32x2LtU(b, a).inv()

@InternalWasm2KtApi
fun i32x2GeS(a: Long, b: Long): Long = i32x2LtS(a, b).inv()

@InternalWasm2KtApi
fun i32x2GeU(a: Long, b: Long): Long = i32x2LtU(a, b).inv()

@InternalWasm2KtApi
fun i32x2Abs(a: Long): Long {
    val l0 = a.toInt()
    val l1 = (a ushr 32).toInt()
    return packI32x2(if (l0 < 0) -l0 else l0, if (l1 < 0) -l1 else l1)
}

@InternalWasm2KtApi
fun i32x2Neg(a: Long): Long = packI32x2(-a.toInt(), -(a ushr 32).toInt())

@InternalWasm2KtApi
fun i32x4AllTrue(lo: Long, hi: Long): Int =
    if (lo.toInt() != 0 && (lo ushr 32).toInt() != 0 && hi.toInt() != 0 && (hi ushr 32).toInt() != 0) 1 else 0

@InternalWasm2KtApi
fun i32x4Bitmask(lo: Long, hi: Long): Int =
    ((lo.toInt() ushr 31) and 1) or
        (((lo ushr 63).toInt() and 1) shl 1) or
        (((hi.toInt() ushr 31) and 1) shl 2) or
        (((hi ushr 63).toInt() and 1) shl 3)

@InternalWasm2KtApi
fun i32x2Shl(a: Long, shift: Int): Long = packI32x2(a.toInt() shl shift, (a ushr 32).toInt() shl shift)

@InternalWasm2KtApi
fun i32x2ShrS(a: Long, shift: Int): Long = packI32x2(a.toInt() shr shift, (a ushr 32).toInt() shr shift)

@InternalWasm2KtApi
fun i32x2ShrU(a: Long, shift: Int): Long = packI32x2(a.toInt() ushr shift, (a ushr 32).toInt() ushr shift)

@InternalWasm2KtApi
fun i32x2Add(a: Long, b: Long): Long = packI32x2(a.toInt() + b.toInt(), (a ushr 32).toInt() + (b ushr 32).toInt())

@InternalWasm2KtApi
fun i32x2Sub(a: Long, b: Long): Long = packI32x2(a.toInt() - b.toInt(), (a ushr 32).toInt() - (b ushr 32).toInt())

@InternalWasm2KtApi
fun i32x2Mul(a: Long, b: Long): Long = packI32x2(a.toInt() * b.toInt(), (a ushr 32).toInt() * (b ushr 32).toInt())

@InternalWasm2KtApi
fun i32x2MinS(a: Long, b: Long): Long {
    val a0 = a.toInt(); val b0 = b.toInt()
    val a1 = (a ushr 32).toInt(); val b1 = (b ushr 32).toInt()
    return packI32x2(if (a0 < b0) a0 else b0, if (a1 < b1) a1 else b1)
}

@InternalWasm2KtApi
fun i32x2MinU(a: Long, b: Long): Long {
    val a0 = a.toInt(); val b0 = b.toInt()
    val a1 = (a ushr 32).toInt(); val b1 = (b ushr 32).toInt()
    return packI32x2(
        if (Integer.compareUnsigned(a0, b0) < 0) a0 else b0,
        if (Integer.compareUnsigned(a1, b1) < 0) a1 else b1,
    )
}

@InternalWasm2KtApi
fun i32x2MaxS(a: Long, b: Long): Long {
    val a0 = a.toInt(); val b0 = b.toInt()
    val a1 = (a ushr 32).toInt(); val b1 = (b ushr 32).toInt()
    return packI32x2(if (a0 > b0) a0 else b0, if (a1 > b1) a1 else b1)
}

@InternalWasm2KtApi
fun i32x2MaxU(a: Long, b: Long): Long {
    val a0 = a.toInt(); val b0 = b.toInt()
    val a1 = (a ushr 32).toInt(); val b1 = (b ushr 32).toInt()
    return packI32x2(
        if (Integer.compareUnsigned(a0, b0) > 0) a0 else b0,
        if (Integer.compareUnsigned(a1, b1) > 0) a1 else b1,
    )
}

@InternalWasm2KtApi
fun i32x2DotI16x4S(a: Long, b: Long): Long {
    val d0 = a.toShort().toInt() * b.toShort().toInt() +
        (a ushr 16).toShort().toInt() * (b ushr 16).toShort().toInt()
    val d1 = (a ushr 32).toShort().toInt() * (b ushr 32).toShort().toInt() +
        (a ushr 48).toShort().toInt() * (b ushr 48).toShort().toInt()
    return packI32x2(d0, d1)
}

@InternalWasm2KtApi
fun i32x2ExtaddPairwiseI16x4S(x: Long): Long {
    val d0 = x.toShort().toInt() + (x ushr 16).toShort().toInt()
    val d1 = (x ushr 32).toShort().toInt() + (x ushr 48).toShort().toInt()
    return packI32x2(d0, d1)
}

@InternalWasm2KtApi
fun i32x2ExtaddPairwiseI16x4U(x: Long): Long {
    val d0 = (x.toInt() and 0xFFFF) + ((x ushr 16).toInt() and 0xFFFF)
    val d1 = ((x ushr 32).toInt() and 0xFFFF) + ((x ushr 48).toInt() and 0xFFFF)
    return packI32x2(d0, d1)
}

@InternalWasm2KtApi
fun i32x2ExtmulI16x2S(a2: Int, b2: Int): Long = packI32x2(
    a2.toShort().toInt() * b2.toShort().toInt(),
    (a2 shr 16) * (b2 shr 16),
)

@InternalWasm2KtApi
fun i32x2ExtmulI16x2U(a2: Int, b2: Int): Long = packI32x2(
    (a2 and 0xFFFF) * (b2 and 0xFFFF),
    (a2 ushr 16) * (b2 ushr 16),
)

// ---------------------------------------------------------------- i64x1 (half of i64x2)

@InternalWasm2KtApi
fun i64Abs(a: Long): Long = if (a < 0L) -a else a

@InternalWasm2KtApi
fun i64x2AllTrue(lo: Long, hi: Long): Int = if (lo != 0L && hi != 0L) 1 else 0

@InternalWasm2KtApi
fun i64EqMask(a: Long, b: Long): Long = if (a == b) -1L else 0L

@InternalWasm2KtApi
fun i64NeMask(a: Long, b: Long): Long = if (a != b) -1L else 0L

@InternalWasm2KtApi
fun i64LtSMask(a: Long, b: Long): Long = if (a < b) -1L else 0L

@InternalWasm2KtApi
fun i64GtSMask(a: Long, b: Long): Long = if (a > b) -1L else 0L

@InternalWasm2KtApi
fun i64LeSMask(a: Long, b: Long): Long = if (a <= b) -1L else 0L

@InternalWasm2KtApi
fun i64GeSMask(a: Long, b: Long): Long = if (a >= b) -1L else 0L

// ---------------------------------------------------------------- Relaxed SIMD integer dot (API 26)

/**
 * Half-vector `i16x8.relaxed_dot_i8x16_i7x16_s`: interprets both operands as signed `i8` lanes
 * and performs 16-bit wrapping pairwise multiply-add (deterministic profile compliant).
 */
@InternalWasm2KtApi
fun i16x4RelaxedDotI8x8I7x8S(a: Long, b: Long): Long {
    var res = 0L
    var shift = 0
    while (shift < 64) {
        val p0 = (a ushr shift).toByte().toInt() * (b ushr shift).toByte().toInt()
        val p1 = (a ushr (shift + 8)).toByte().toInt() * (b ushr (shift + 8)).toByte().toInt()
        res = res or (((p0 + p1).toLong() and 0xFFFFL) shl shift)
        shift += 16
    }
    return res
}

/**
 * Half-vector `i32x4.relaxed_dot_i8x16_i7x16_add_s`: interprets `a` and `b` as signed `i8` lanes,
 * accumulates 4-way products into each 32-bit lane of `c` with 32-bit wrapping arithmetic.
 */
@InternalWasm2KtApi
fun i32x2RelaxedDotI8x8I7x8AddS(a: Long, b: Long, c: Long): Long {
    val d0 = c.toInt() +
        a.toByte().toInt() * b.toByte().toInt() +
        (a ushr 8).toByte().toInt() * (b ushr 8).toByte().toInt() +
        (a ushr 16).toByte().toInt() * (b ushr 16).toByte().toInt() +
        (a ushr 24).toByte().toInt() * (b ushr 24).toByte().toInt()
    val d1 = (c ushr 32).toInt() +
        (a ushr 32).toByte().toInt() * (b ushr 32).toByte().toInt() +
        (a ushr 40).toByte().toInt() * (b ushr 40).toByte().toInt() +
        (a ushr 48).toByte().toInt() * (b ushr 48).toByte().toInt() +
        (a ushr 56).toByte().toInt() * (b ushr 56).toByte().toInt()
    return packI32x2(d0, d1)
}
