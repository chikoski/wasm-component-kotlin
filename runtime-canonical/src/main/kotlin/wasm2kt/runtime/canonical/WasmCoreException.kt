@file:OptIn(InternalWasm2KtApi::class)

package wasm2kt.runtime.canonical

/**
 * Lightweight stackless base class for WebAssembly 3.0 core exceptions (ADR-0031).
 *
 * Directly extends [RuntimeException] rather than [IllegalStateException] so Wasm exceptions stay
 * disjoint from core traps ([wasm2kt.runtime.ComponentTrapException]), host import failures, and
 * async runtime errors, while [ComponentGuard.mapBuiltinTrap] uniformly maps uncaught Wasm
 * exceptions crossing a component boundary to [wasm2kt.runtime.ComponentTrapException].
 */
@InternalWasm2KtApi
abstract class WasmCoreException : RuntimeException(null, null, false, false) {
    override fun fillInStackTrace(): Throwable = this
}
