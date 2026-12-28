@file:JvmName("WasmRelaxedSimdFmaOps")
@file:OptIn(InternalWasm2KtApi::class)

package wasm2kt.runtime.aot.relaxedsimd

import wasm2kt.runtime.canonical.InternalWasm2KtApi

/**
 * Single-rounding fused multiply-add helpers for Core Wasm Relaxed SIMD (`f32x4.relaxed_madd`,
 * `f32x4.relaxed_nmadd`, `f64x2.relaxed_madd`, and `f64x2.relaxed_nmadd`) backed by
 * [java.lang.Math.fma] (ADR-0028).
 *
 * Kept as top-level static methods in a dedicated side-effect-free class (no fields, no `<clinit>`)
 * inside `:runtime-aot-relaxed-simd` so that non-Relaxed-SIMD Android API 26–32 builds never load
 * this class in debug/unshrunk builds and R8 prunes it in minified release builds.
 */
@InternalWasm2KtApi
fun f32RelaxedMadd(a: Float, b: Float, c: Float): Float = Math.fma(a, b, c)

/**
 * Computes `-(a * b) + c` with single rounding using `Math.fma(-a, b, c)` so that signed zero
 * results match IEEE 754 and Wasm Relaxed SIMD semantics across all eight sign combinations
 * (unlike `-Math.fma(a, b, -c)`, which returns `-0.0f` for `(+0.0f, +0.0f, +0.0f)`).
 */
@InternalWasm2KtApi
fun f32RelaxedNmadd(a: Float, b: Float, c: Float): Float = Math.fma(-a, b, c)

/** Computes `(a * b) + c` with single rounding via [java.lang.Math.fma]. */
@InternalWasm2KtApi
fun f64RelaxedMadd(a: Double, b: Double, c: Double): Double = Math.fma(a, b, c)

/**
 * Computes `-(a * b) + c` with single rounding using `Math.fma(-a, b, c)` so that signed zero
 * results match IEEE 754 and Wasm Relaxed SIMD semantics across all eight sign combinations.
 */
@InternalWasm2KtApi
fun f64RelaxedNmadd(a: Double, b: Double, c: Double): Double = Math.fma(-a, b, c)

/** Half-vector (`f32x2` packed in `Long`) `f32x4.relaxed_madd` with canonical qNaN output. */
@InternalWasm2KtApi
fun f32x2RelaxedMadd(a: Long, b: Long, c: Long): Long {
    val r0 = java.lang.Float.floatToIntBits(
        Math.fma(
            java.lang.Float.intBitsToFloat(a.toInt()),
            java.lang.Float.intBitsToFloat(b.toInt()),
            java.lang.Float.intBitsToFloat(c.toInt()),
        ),
    )
    val r1 = java.lang.Float.floatToIntBits(
        Math.fma(
            java.lang.Float.intBitsToFloat((a ushr 32).toInt()),
            java.lang.Float.intBitsToFloat((b ushr 32).toInt()),
            java.lang.Float.intBitsToFloat((c ushr 32).toInt()),
        ),
    )
    return (r0.toLong() and 0xFFFF_FFFFL) or (r1.toLong() shl 32)
}

/** Half-vector (`f32x2` packed in `Long`) `f32x4.relaxed_nmadd` with canonical qNaN output. */
@InternalWasm2KtApi
fun f32x2RelaxedNmadd(a: Long, b: Long, c: Long): Long {
    val r0 = java.lang.Float.floatToIntBits(
        Math.fma(
            -java.lang.Float.intBitsToFloat(a.toInt()),
            java.lang.Float.intBitsToFloat(b.toInt()),
            java.lang.Float.intBitsToFloat(c.toInt()),
        ),
    )
    val r1 = java.lang.Float.floatToIntBits(
        Math.fma(
            -java.lang.Float.intBitsToFloat((a ushr 32).toInt()),
            java.lang.Float.intBitsToFloat((b ushr 32).toInt()),
            java.lang.Float.intBitsToFloat((c ushr 32).toInt()),
        ),
    )
    return (r0.toLong() and 0xFFFF_FFFFL) or (r1.toLong() shl 32)
}

/** Half-vector (raw `f64` bits) `f64x2.relaxed_madd` with canonical qNaN output. */
@InternalWasm2KtApi
fun f64BitsRelaxedMadd(a: Long, b: Long, c: Long): Long =
    java.lang.Double.doubleToLongBits(
        Math.fma(
            java.lang.Double.longBitsToDouble(a),
            java.lang.Double.longBitsToDouble(b),
            java.lang.Double.longBitsToDouble(c),
        ),
    )

/** Half-vector (raw `f64` bits) `f64x2.relaxed_nmadd` with canonical qNaN output. */
@InternalWasm2KtApi
fun f64BitsRelaxedNmadd(a: Long, b: Long, c: Long): Long =
    java.lang.Double.doubleToLongBits(
        Math.fma(
            -java.lang.Double.longBitsToDouble(a),
            java.lang.Double.longBitsToDouble(b),
            java.lang.Double.longBitsToDouble(c),
        ),
    )
