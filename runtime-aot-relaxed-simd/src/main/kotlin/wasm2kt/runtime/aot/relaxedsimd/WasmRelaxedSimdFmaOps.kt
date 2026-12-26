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
