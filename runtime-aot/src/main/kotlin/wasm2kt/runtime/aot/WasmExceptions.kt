@file:OptIn(InternalWasm2KtApi::class)

package wasm2kt.runtime.aot

import wasm2kt.runtime.canonical.InternalWasm2KtApi
import wasm2kt.runtime.canonical.WasmCoreException

/**
 * Runtime identity of a WebAssembly 3.0 exception tag (ADR-0031).
 *
 * Tag equality follows WebAssembly generativity using JVM reference identity (`===`);
 * [equals] and [hashCode] are intentionally not overridden. [signature] holds the canonical
 * structural type signature (`IrFuncType.compactSignature`) for dynamic link-time checks.
 */
@InternalWasm2KtApi
class WasmTag(@JvmField val signature: String)

/**
 * Immutable, stackless WebAssembly 3.0 exception instance, also serving directly as the runtime
 * value for `exnref` and `nullexnref` (`null` represents `ref.null exn` and `ref.null noexn`).
 */
@InternalWasm2KtApi
class WasmException(
    @JvmField val tag: WasmTag,
    @JvmField val nums: LongArray?,
    @JvmField val refs: Array<Any?>?,
) : WasmCoreException()
