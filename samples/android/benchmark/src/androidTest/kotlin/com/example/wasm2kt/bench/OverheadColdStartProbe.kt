package com.example.wasm2kt.bench

import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.example.wasm2kt.bench.overhead_rust.OverheadRustComponent
import com.example.wasm2kt.bench.overhead_rust_bump.OverheadRustBumpComponent
import com.example.wasm2kt.bench.overhead_rust_bump_wasmopt.OverheadRustBumpWasmoptComponent
import com.example.wasm2kt.bench.overhead_rust_lolalloc.OverheadRustLolallocComponent
import com.example.wasm2kt.bench.overhead_rust_lolalloc_wasmopt.OverheadRustLolallocWasmoptComponent
import com.example.wasm2kt.bench.overhead_rust_stack64k.OverheadRustStack64kComponent
import com.example.wasm2kt.bench.overhead_rust_stack64k_wasmopt.OverheadRustStack64kWasmoptComponent
import com.example.wasm2kt.bench.overhead_rust_stack64k_wasmopt_oz.OverheadRustStack64kWasmoptOzComponent
import com.example.wasm2kt.bench.overhead_rust_talc.OverheadRustTalcComponent
import com.example.wasm2kt.bench.overhead_rust_talc_wasmopt.OverheadRustTalcWasmoptComponent
import com.example.wasm2kt.bench.overhead_wat.OverheadWatComponent
import org.junit.Assert.assertNotEquals
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Cold-start probe in a fresh process for pure Kotlin, hand-written WAT (AOT), Rust (AOT),
 * and optimized Rust guest variants (#212, #233). Run each method in its own `am instrument`
 * invocation. All timestamps are captured before emitting `Log.i` so logging does not inflate `total`.
 */
@RunWith(AndroidJUnit4::class)
class OverheadColdStartProbe {
    private fun logDurationNs(target: String, name: String, elapsedNs: Long) =
        Log.i("wasm2kt-bench", "PHASE $target $name ${"%.3f".format(elapsedNs / 1e6)}")

    private inline fun <S : AutoCloseable> probeSession(
        target: String,
        open: () -> S,
        call: (S, UInt, UInt) -> ULong,
    ) {
        val t0 = System.nanoTime()
        val s = open()
        val tOpen = System.nanoTime()
        val r1 = call(s, 1u, 1000u)
        val tFirst = System.nanoTime()
        val t2 = System.nanoTime()
        val r2 = call(s, 2u, 1000u)
        val tSecond = System.nanoTime()
        s.close()
        val t3 = System.nanoTime()
        open().close()
        val tSecondOpen = System.nanoTime()

        logDurationNs(target, "open", tOpen - t0)
        logDurationNs(target, "first-call", tFirst - tOpen)
        logDurationNs(target, "total", tFirst - t0)
        logDurationNs(target, "second-call", tSecond - t2)
        logDurationNs(target, "second-open", tSecondOpen - t3)
        assertNotEquals(r1, r2)
    }

    @Test
    fun kotlin() {
        val t0 = System.nanoTime()
        val r1 = KotlinOverhead.lcgSum(1u, 1000u)
        val tFirst = System.nanoTime()
        val t2 = System.nanoTime()
        val r2 = KotlinOverhead.lcgSum(2u, 1000u)
        val tSecond = System.nanoTime()

        logDurationNs("kotlin", "first-call", tFirst - t0)
        logDurationNs("kotlin", "total", tFirst - t0)
        logDurationNs("kotlin", "second-call", tSecond - t2)
        assertNotEquals(r1, r2)
    }

    @Test
    fun overheadWatAot() = probeSession(
        "overhead-wat-aot",
        open = { com.example.wasm2kt.bench.overhead_wat.openSession(OverheadWatComponent) },
        call = { s, seed, n -> context(s) { com.example.wasm2kt.bench.overhead_wat.lcgSum(seed, n) } },
    )

    @Test
    fun overheadRustAot() = probeSession(
        "overhead-rust-aot",
        open = { com.example.wasm2kt.bench.overhead_rust.openSession(OverheadRustComponent) },
        call = { s, seed, n -> context(s) { com.example.wasm2kt.bench.overhead_rust.lcgSum(seed, n) } },
    )

    @Test
    fun overheadRustStack64kAot() = probeSession(
        "overhead-rust-stack64k-aot",
        open = { com.example.wasm2kt.bench.overhead_rust_stack64k.openSession(OverheadRustStack64kComponent) },
        call = { s, seed, n -> context(s) { com.example.wasm2kt.bench.overhead_rust_stack64k.lcgSum(seed, n) } },
    )

    @Test
    fun overheadRustTalcAot() = probeSession(
        "overhead-rust-talc-aot",
        open = { com.example.wasm2kt.bench.overhead_rust_talc.openSession(OverheadRustTalcComponent) },
        call = { s, seed, n -> context(s) { com.example.wasm2kt.bench.overhead_rust_talc.lcgSum(seed, n) } },
    )

    @Test
    fun overheadRustLolallocAot() = probeSession(
        "overhead-rust-lolalloc-aot",
        open = { com.example.wasm2kt.bench.overhead_rust_lolalloc.openSession(OverheadRustLolallocComponent) },
        call = { s, seed, n -> context(s) { com.example.wasm2kt.bench.overhead_rust_lolalloc.lcgSum(seed, n) } },
    )

    @Test
    fun overheadRustBumpAot() = probeSession(
        "overhead-rust-bump-aot",
        open = { com.example.wasm2kt.bench.overhead_rust_bump.openSession(OverheadRustBumpComponent) },
        call = { s, seed, n -> context(s) { com.example.wasm2kt.bench.overhead_rust_bump.lcgSum(seed, n) } },
    )

    @Test
    fun overheadRustStack64kWasmoptAot() = probeSession(
        "overhead-rust-stack64k-wasmopt-aot",
        open = { com.example.wasm2kt.bench.overhead_rust_stack64k_wasmopt.openSession(OverheadRustStack64kWasmoptComponent) },
        call = { s, seed, n -> context(s) { com.example.wasm2kt.bench.overhead_rust_stack64k_wasmopt.lcgSum(seed, n) } },
    )

    @Test
    fun overheadRustStack64kWasmoptOzAot() = probeSession(
        "overhead-rust-stack64k-wasmopt-oz-aot",
        open = { com.example.wasm2kt.bench.overhead_rust_stack64k_wasmopt_oz.openSession(OverheadRustStack64kWasmoptOzComponent) },
        call = { s, seed, n -> context(s) { com.example.wasm2kt.bench.overhead_rust_stack64k_wasmopt_oz.lcgSum(seed, n) } },
    )

    @Test
    fun overheadRustTalcWasmoptAot() = probeSession(
        "overhead-rust-talc-wasmopt-aot",
        open = { com.example.wasm2kt.bench.overhead_rust_talc_wasmopt.openSession(OverheadRustTalcWasmoptComponent) },
        call = { s, seed, n -> context(s) { com.example.wasm2kt.bench.overhead_rust_talc_wasmopt.lcgSum(seed, n) } },
    )

    @Test
    fun overheadRustLolallocWasmoptAot() = probeSession(
        "overhead-rust-lolalloc-wasmopt-aot",
        open = { com.example.wasm2kt.bench.overhead_rust_lolalloc_wasmopt.openSession(OverheadRustLolallocWasmoptComponent) },
        call = { s, seed, n -> context(s) { com.example.wasm2kt.bench.overhead_rust_lolalloc_wasmopt.lcgSum(seed, n) } },
    )

    @Test
    fun overheadRustBumpWasmoptAot() = probeSession(
        "overhead-rust-bump-wasmopt-aot",
        open = { com.example.wasm2kt.bench.overhead_rust_bump_wasmopt.openSession(OverheadRustBumpWasmoptComponent) },
        call = { s, seed, n -> context(s) { com.example.wasm2kt.bench.overhead_rust_bump_wasmopt.lcgSum(seed, n) } },
    )
}
