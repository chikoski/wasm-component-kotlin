package com.example.wasm2kt.bench

import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.example.wasm2kt.bench.overhead_rust.OverheadRustComponent
import com.example.wasm2kt.bench.overhead_wat.OverheadWatComponent
import org.junit.Assert.assertNotEquals
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Cold-start probe in a fresh process for pure Kotlin, hand-written WAT (AOT), and Rust (AOT)
 * (#212). Run each method in its own `am instrument` invocation. All timestamps are captured
 * before emitting `Log.i` so logging does not inflate `total`.
 */
@RunWith(AndroidJUnit4::class)
class OverheadColdStartProbe {
    private fun logDurationNs(target: String, name: String, elapsedNs: Long) =
        Log.i("wasm2kt-bench", "PHASE $target $name ${"%.3f".format(elapsedNs / 1e6)}")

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
    fun overheadWatAot() {
        val t0 = System.nanoTime()
        val s = com.example.wasm2kt.bench.overhead_wat.openSession(OverheadWatComponent)
        val tOpen = System.nanoTime()
        val r1 = context(s) { com.example.wasm2kt.bench.overhead_wat.lcgSum(1u, 1000u) }
        val tFirst = System.nanoTime()
        val t2 = System.nanoTime()
        val r2 = context(s) { com.example.wasm2kt.bench.overhead_wat.lcgSum(2u, 1000u) }
        val tSecond = System.nanoTime()
        s.close()
        val t3 = System.nanoTime()
        com.example.wasm2kt.bench.overhead_wat.openSession(OverheadWatComponent).close()
        val tSecondOpen = System.nanoTime()

        logDurationNs("overhead-wat-aot", "open", tOpen - t0)
        logDurationNs("overhead-wat-aot", "first-call", tFirst - tOpen)
        logDurationNs("overhead-wat-aot", "total", tFirst - t0)
        logDurationNs("overhead-wat-aot", "second-call", tSecond - t2)
        logDurationNs("overhead-wat-aot", "second-open", tSecondOpen - t3)
        assertNotEquals(r1, r2)
    }

    @Test
    fun overheadRustAot() {
        val t0 = System.nanoTime()
        val s = com.example.wasm2kt.bench.overhead_rust.openSession(OverheadRustComponent)
        val tOpen = System.nanoTime()
        val r1 = context(s) { com.example.wasm2kt.bench.overhead_rust.lcgSum(1u, 1000u) }
        val tFirst = System.nanoTime()
        val t2 = System.nanoTime()
        val r2 = context(s) { com.example.wasm2kt.bench.overhead_rust.lcgSum(2u, 1000u) }
        val tSecond = System.nanoTime()
        s.close()
        val t3 = System.nanoTime()
        com.example.wasm2kt.bench.overhead_rust.openSession(OverheadRustComponent).close()
        val tSecondOpen = System.nanoTime()

        logDurationNs("overhead-rust-aot", "open", tOpen - t0)
        logDurationNs("overhead-rust-aot", "first-call", tFirst - tOpen)
        logDurationNs("overhead-rust-aot", "total", tFirst - t0)
        logDurationNs("overhead-rust-aot", "second-call", tSecond - t2)
        logDurationNs("overhead-rust-aot", "second-open", tSecondOpen - t3)
        assertNotEquals(r1, r2)
    }
}
