@file:JvmName("WasmSimdFloatOps")
@file:OptIn(InternalWasm2KtApi::class)

package wasm2kt.runtime.aot

import wasm2kt.runtime.canonical.InternalWasm2KtApi

/**
 * Stateless static helpers for WebAssembly Fixed-Width SIMD128 floating-point lane operations
 * (`f32x4`, `f64x2`) and float-int conversions operating on 64-bit half-vectors (ADR-0029).
 *
 * Arithmetic/rounding operations canonicalize NaNs via `Float.floatToIntBits` /
 * `Double.doubleToLongBits`, while `pmin`/`pmax` preserve exact raw input bit patterns (including
 * signaling NaN payloads and signed zeros) per WebAssembly 2.0 specification.
 */

private fun packI32x2(l0: Int, l1: Int): Long =
    (l0.toLong() and 0xFFFF_FFFFL) or (l1.toLong() shl 32)

// ---------------------------------------------------------------- f32x2 comparisons

@InternalWasm2KtApi
fun f32x2Eq(a: Long, b: Long): Long {
    val a0 = java.lang.Float.intBitsToFloat(a.toInt())
    val b0 = java.lang.Float.intBitsToFloat(b.toInt())
    val a1 = java.lang.Float.intBitsToFloat((a ushr 32).toInt())
    val b1 = java.lang.Float.intBitsToFloat((b ushr 32).toInt())
    return packI32x2(if (a0 == b0) -1 else 0, if (a1 == b1) -1 else 0)
}

@InternalWasm2KtApi
fun f32x2Ne(a: Long, b: Long): Long {
    val a0 = java.lang.Float.intBitsToFloat(a.toInt())
    val b0 = java.lang.Float.intBitsToFloat(b.toInt())
    val a1 = java.lang.Float.intBitsToFloat((a ushr 32).toInt())
    val b1 = java.lang.Float.intBitsToFloat((b ushr 32).toInt())
    return packI32x2(if (a0 != b0) -1 else 0, if (a1 != b1) -1 else 0)
}

@InternalWasm2KtApi
fun f32x2Lt(a: Long, b: Long): Long {
    val a0 = java.lang.Float.intBitsToFloat(a.toInt())
    val b0 = java.lang.Float.intBitsToFloat(b.toInt())
    val a1 = java.lang.Float.intBitsToFloat((a ushr 32).toInt())
    val b1 = java.lang.Float.intBitsToFloat((b ushr 32).toInt())
    return packI32x2(if (a0 < b0) -1 else 0, if (a1 < b1) -1 else 0)
}

@InternalWasm2KtApi
fun f32x2Gt(a: Long, b: Long): Long {
    val a0 = java.lang.Float.intBitsToFloat(a.toInt())
    val b0 = java.lang.Float.intBitsToFloat(b.toInt())
    val a1 = java.lang.Float.intBitsToFloat((a ushr 32).toInt())
    val b1 = java.lang.Float.intBitsToFloat((b ushr 32).toInt())
    return packI32x2(if (a0 > b0) -1 else 0, if (a1 > b1) -1 else 0)
}

@InternalWasm2KtApi
fun f32x2Le(a: Long, b: Long): Long {
    val a0 = java.lang.Float.intBitsToFloat(a.toInt())
    val b0 = java.lang.Float.intBitsToFloat(b.toInt())
    val a1 = java.lang.Float.intBitsToFloat((a ushr 32).toInt())
    val b1 = java.lang.Float.intBitsToFloat((b ushr 32).toInt())
    return packI32x2(if (a0 <= b0) -1 else 0, if (a1 <= b1) -1 else 0)
}

@InternalWasm2KtApi
fun f32x2Ge(a: Long, b: Long): Long {
    val a0 = java.lang.Float.intBitsToFloat(a.toInt())
    val b0 = java.lang.Float.intBitsToFloat(b.toInt())
    val a1 = java.lang.Float.intBitsToFloat((a ushr 32).toInt())
    val b1 = java.lang.Float.intBitsToFloat((b ushr 32).toInt())
    return packI32x2(if (a0 >= b0) -1 else 0, if (a1 >= b1) -1 else 0)
}

// ---------------------------------------------------------------- f32x2 unary & binary

@InternalWasm2KtApi
fun f32x2Ceil(a: Long): Long = packI32x2(
    java.lang.Float.floatToIntBits(WasmNumerics.f32Ceil(java.lang.Float.intBitsToFloat(a.toInt()))),
    java.lang.Float.floatToIntBits(WasmNumerics.f32Ceil(java.lang.Float.intBitsToFloat((a ushr 32).toInt()))),
)

@InternalWasm2KtApi
fun f32x2Floor(a: Long): Long = packI32x2(
    java.lang.Float.floatToIntBits(WasmNumerics.f32Floor(java.lang.Float.intBitsToFloat(a.toInt()))),
    java.lang.Float.floatToIntBits(WasmNumerics.f32Floor(java.lang.Float.intBitsToFloat((a ushr 32).toInt()))),
)

@InternalWasm2KtApi
fun f32x2Trunc(a: Long): Long = packI32x2(
    java.lang.Float.floatToIntBits(WasmNumerics.f32Trunc(java.lang.Float.intBitsToFloat(a.toInt()))),
    java.lang.Float.floatToIntBits(WasmNumerics.f32Trunc(java.lang.Float.intBitsToFloat((a ushr 32).toInt()))),
)

@InternalWasm2KtApi
fun f32x2Nearest(a: Long): Long = packI32x2(
    java.lang.Float.floatToIntBits(WasmNumerics.f32Nearest(java.lang.Float.intBitsToFloat(a.toInt()))),
    java.lang.Float.floatToIntBits(WasmNumerics.f32Nearest(java.lang.Float.intBitsToFloat((a ushr 32).toInt()))),
)

@InternalWasm2KtApi
fun f32x2Sqrt(a: Long): Long = packI32x2(
    java.lang.Float.floatToIntBits(WasmNumerics.f32Sqrt(java.lang.Float.intBitsToFloat(a.toInt()))),
    java.lang.Float.floatToIntBits(WasmNumerics.f32Sqrt(java.lang.Float.intBitsToFloat((a ushr 32).toInt()))),
)

@InternalWasm2KtApi
fun f32x2Add(a: Long, b: Long): Long = packI32x2(
    java.lang.Float.floatToIntBits(java.lang.Float.intBitsToFloat(a.toInt()) + java.lang.Float.intBitsToFloat(b.toInt())),
    java.lang.Float.floatToIntBits(java.lang.Float.intBitsToFloat((a ushr 32).toInt()) + java.lang.Float.intBitsToFloat((b ushr 32).toInt())),
)

@InternalWasm2KtApi
fun f32x2Sub(a: Long, b: Long): Long = packI32x2(
    java.lang.Float.floatToIntBits(java.lang.Float.intBitsToFloat(a.toInt()) - java.lang.Float.intBitsToFloat(b.toInt())),
    java.lang.Float.floatToIntBits(java.lang.Float.intBitsToFloat((a ushr 32).toInt()) - java.lang.Float.intBitsToFloat((b ushr 32).toInt())),
)

@InternalWasm2KtApi
fun f32x2Mul(a: Long, b: Long): Long = packI32x2(
    java.lang.Float.floatToIntBits(java.lang.Float.intBitsToFloat(a.toInt()) * java.lang.Float.intBitsToFloat(b.toInt())),
    java.lang.Float.floatToIntBits(java.lang.Float.intBitsToFloat((a ushr 32).toInt()) * java.lang.Float.intBitsToFloat((b ushr 32).toInt())),
)

@InternalWasm2KtApi
fun f32x2Div(a: Long, b: Long): Long = packI32x2(
    java.lang.Float.floatToIntBits(java.lang.Float.intBitsToFloat(a.toInt()) / java.lang.Float.intBitsToFloat(b.toInt())),
    java.lang.Float.floatToIntBits(java.lang.Float.intBitsToFloat((a ushr 32).toInt()) / java.lang.Float.intBitsToFloat((b ushr 32).toInt())),
)

@InternalWasm2KtApi
fun f32x2Min(a: Long, b: Long): Long = packI32x2(
    java.lang.Float.floatToIntBits(WasmNumerics.f32Min(java.lang.Float.intBitsToFloat(a.toInt()), java.lang.Float.intBitsToFloat(b.toInt()))),
    java.lang.Float.floatToIntBits(WasmNumerics.f32Min(java.lang.Float.intBitsToFloat((a ushr 32).toInt()), java.lang.Float.intBitsToFloat((b ushr 32).toInt()))),
)

@InternalWasm2KtApi
fun f32x2Max(a: Long, b: Long): Long = packI32x2(
    java.lang.Float.floatToIntBits(WasmNumerics.f32Max(java.lang.Float.intBitsToFloat(a.toInt()), java.lang.Float.intBitsToFloat(b.toInt()))),
    java.lang.Float.floatToIntBits(WasmNumerics.f32Max(java.lang.Float.intBitsToFloat((a ushr 32).toInt()), java.lang.Float.intBitsToFloat((b ushr 32).toInt()))),
)

@InternalWasm2KtApi
fun f32x2Pmin(a: Long, b: Long): Long {
    val a0Bits = a.toInt(); val b0Bits = b.toInt()
    val a1Bits = (a ushr 32).toInt(); val b1Bits = (b ushr 32).toInt()
    val r0 = if (java.lang.Float.intBitsToFloat(b0Bits) < java.lang.Float.intBitsToFloat(a0Bits)) b0Bits else a0Bits
    val r1 = if (java.lang.Float.intBitsToFloat(b1Bits) < java.lang.Float.intBitsToFloat(a1Bits)) b1Bits else a1Bits
    return packI32x2(r0, r1)
}

@InternalWasm2KtApi
fun f32x2Pmax(a: Long, b: Long): Long {
    val a0Bits = a.toInt(); val b0Bits = b.toInt()
    val a1Bits = (a ushr 32).toInt(); val b1Bits = (b ushr 32).toInt()
    val r0 = if (java.lang.Float.intBitsToFloat(a0Bits) < java.lang.Float.intBitsToFloat(b0Bits)) b0Bits else a0Bits
    val r1 = if (java.lang.Float.intBitsToFloat(a1Bits) < java.lang.Float.intBitsToFloat(b1Bits)) b1Bits else a1Bits
    return packI32x2(r0, r1)
}

// ---------------------------------------------------------------- f64 (raw bits, half of f64x2)

@InternalWasm2KtApi
fun f64BitsEq(a: Long, b: Long): Long =
    if (java.lang.Double.longBitsToDouble(a) == java.lang.Double.longBitsToDouble(b)) -1L else 0L

@InternalWasm2KtApi
fun f64BitsNe(a: Long, b: Long): Long =
    if (java.lang.Double.longBitsToDouble(a) != java.lang.Double.longBitsToDouble(b)) -1L else 0L

@InternalWasm2KtApi
fun f64BitsLt(a: Long, b: Long): Long =
    if (java.lang.Double.longBitsToDouble(a) < java.lang.Double.longBitsToDouble(b)) -1L else 0L

@InternalWasm2KtApi
fun f64BitsGt(a: Long, b: Long): Long =
    if (java.lang.Double.longBitsToDouble(a) > java.lang.Double.longBitsToDouble(b)) -1L else 0L

@InternalWasm2KtApi
fun f64BitsLe(a: Long, b: Long): Long =
    if (java.lang.Double.longBitsToDouble(a) <= java.lang.Double.longBitsToDouble(b)) -1L else 0L

@InternalWasm2KtApi
fun f64BitsGe(a: Long, b: Long): Long =
    if (java.lang.Double.longBitsToDouble(a) >= java.lang.Double.longBitsToDouble(b)) -1L else 0L

@InternalWasm2KtApi
fun f64BitsCeil(a: Long): Long =
    java.lang.Double.doubleToLongBits(WasmNumerics.f64Ceil(java.lang.Double.longBitsToDouble(a)))

@InternalWasm2KtApi
fun f64BitsFloor(a: Long): Long =
    java.lang.Double.doubleToLongBits(WasmNumerics.f64Floor(java.lang.Double.longBitsToDouble(a)))

@InternalWasm2KtApi
fun f64BitsTrunc(a: Long): Long =
    java.lang.Double.doubleToLongBits(WasmNumerics.f64Trunc(java.lang.Double.longBitsToDouble(a)))

@InternalWasm2KtApi
fun f64BitsNearest(a: Long): Long =
    java.lang.Double.doubleToLongBits(WasmNumerics.f64Nearest(java.lang.Double.longBitsToDouble(a)))

@InternalWasm2KtApi
fun f64BitsSqrt(a: Long): Long =
    java.lang.Double.doubleToLongBits(WasmNumerics.f64Sqrt(java.lang.Double.longBitsToDouble(a)))

@InternalWasm2KtApi
fun f64BitsAdd(a: Long, b: Long): Long =
    java.lang.Double.doubleToLongBits(java.lang.Double.longBitsToDouble(a) + java.lang.Double.longBitsToDouble(b))

@InternalWasm2KtApi
fun f64BitsSub(a: Long, b: Long): Long =
    java.lang.Double.doubleToLongBits(java.lang.Double.longBitsToDouble(a) - java.lang.Double.longBitsToDouble(b))

@InternalWasm2KtApi
fun f64BitsMul(a: Long, b: Long): Long =
    java.lang.Double.doubleToLongBits(java.lang.Double.longBitsToDouble(a) * java.lang.Double.longBitsToDouble(b))

@InternalWasm2KtApi
fun f64BitsDiv(a: Long, b: Long): Long =
    java.lang.Double.doubleToLongBits(java.lang.Double.longBitsToDouble(a) / java.lang.Double.longBitsToDouble(b))

@InternalWasm2KtApi
fun f64BitsMin(a: Long, b: Long): Long =
    java.lang.Double.doubleToLongBits(WasmNumerics.f64Min(java.lang.Double.longBitsToDouble(a), java.lang.Double.longBitsToDouble(b)))

@InternalWasm2KtApi
fun f64BitsMax(a: Long, b: Long): Long =
    java.lang.Double.doubleToLongBits(WasmNumerics.f64Max(java.lang.Double.longBitsToDouble(a), java.lang.Double.longBitsToDouble(b)))

@InternalWasm2KtApi
fun f64BitsPmin(a: Long, b: Long): Long =
    if (java.lang.Double.longBitsToDouble(b) < java.lang.Double.longBitsToDouble(a)) b else a

@InternalWasm2KtApi
fun f64BitsPmax(a: Long, b: Long): Long =
    if (java.lang.Double.longBitsToDouble(a) < java.lang.Double.longBitsToDouble(b)) b else a

// ---------------------------------------------------------------- conversions & saturating truncations

@InternalWasm2KtApi
fun i32x2TruncSatF32x2S(a: Long): Long = packI32x2(
    WasmNumerics.i32TruncSatF32S(java.lang.Float.intBitsToFloat(a.toInt())),
    WasmNumerics.i32TruncSatF32S(java.lang.Float.intBitsToFloat((a ushr 32).toInt())),
)

@InternalWasm2KtApi
fun i32x2TruncSatF32x2U(a: Long): Long = packI32x2(
    WasmNumerics.i32TruncSatF32U(java.lang.Float.intBitsToFloat(a.toInt())),
    WasmNumerics.i32TruncSatF32U(java.lang.Float.intBitsToFloat((a ushr 32).toInt())),
)

@InternalWasm2KtApi
fun f32x2ConvertI32x2S(a: Long): Long = packI32x2(
    java.lang.Float.floatToRawIntBits(a.toInt().toFloat()),
    java.lang.Float.floatToRawIntBits((a ushr 32).toInt().toFloat()),
)

@InternalWasm2KtApi
fun f32x2ConvertI32x2U(a: Long): Long = packI32x2(
    java.lang.Float.floatToRawIntBits(WasmNumerics.f32ConvertI32U(a.toInt())),
    java.lang.Float.floatToRawIntBits(WasmNumerics.f32ConvertI32U((a ushr 32).toInt())),
)

@InternalWasm2KtApi
fun i32x2TruncSatF64x2S(lo: Long, hi: Long): Long = packI32x2(
    WasmNumerics.i32TruncSatF64S(java.lang.Double.longBitsToDouble(lo)),
    WasmNumerics.i32TruncSatF64S(java.lang.Double.longBitsToDouble(hi)),
)

@InternalWasm2KtApi
fun i32x2TruncSatF64x2U(lo: Long, hi: Long): Long = packI32x2(
    WasmNumerics.i32TruncSatF64U(java.lang.Double.longBitsToDouble(lo)),
    WasmNumerics.i32TruncSatF64U(java.lang.Double.longBitsToDouble(hi)),
)

@InternalWasm2KtApi
fun f32x2DemoteF64x2(lo: Long, hi: Long): Long = packI32x2(
    java.lang.Float.floatToIntBits(java.lang.Double.longBitsToDouble(lo).toFloat()),
    java.lang.Float.floatToIntBits(java.lang.Double.longBitsToDouble(hi).toFloat()),
)

@InternalWasm2KtApi
fun f64BitsPromoteF32Bits(bits: Int): Long =
    java.lang.Double.doubleToLongBits(java.lang.Float.intBitsToFloat(bits).toDouble())

@InternalWasm2KtApi
fun f64BitsConvertI32S(v: Int): Long =
    java.lang.Double.doubleToRawLongBits(v.toDouble())

@InternalWasm2KtApi
fun f64BitsConvertI32U(v: Int): Long =
    java.lang.Double.doubleToRawLongBits(WasmNumerics.f64ConvertI32U(v))
