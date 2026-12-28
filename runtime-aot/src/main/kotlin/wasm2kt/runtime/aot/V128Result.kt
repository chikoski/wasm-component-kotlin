@file:OptIn(InternalWasm2KtApi::class)

package wasm2kt.runtime.aot

import wasm2kt.runtime.canonical.InternalWasm2KtApi

/**
 * Mutable 128-bit vector carrier (`lo` = bytes `0..7`, `hi` = bytes `8..15` in little-endian order)
 * used to return single `v128` values across JVM method boundaries without per-call heap
 * allocation (ADR-0029).
 *
 * Inside compiled code, each core module instance owns a reusable `v128Ret` slot that callees
 * populate immediately before `ARETURN` and callers unpack immediately after `INVOKESTATIC` or
 * `INVOKEINTERFACE`. Cross-module `Object[]` boundaries (`CoreModuleInstance.invokeIndirect`)
 * allocate a fresh [V128Result] copy so callers never alias the reusable slot.
 */
@InternalWasm2KtApi
class V128Result(
    @JvmField var lo: Long = 0L,
    @JvmField var hi: Long = 0L,
) {
    override fun equals(other: Any?): Boolean =
        this === other || (other is V128Result && lo == other.lo && hi == other.hi)

    override fun hashCode(): Int = 31 * lo.hashCode() + hi.hashCode()

    override fun toString(): String =
        "V128Result(lo=0x${java.lang.Long.toHexString(lo)}, hi=0x${java.lang.Long.toHexString(hi)})"
}
