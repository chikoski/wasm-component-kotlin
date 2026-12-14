package com.example.wasm2kt.bench

import androidx.benchmark.junit4.BenchmarkRule
import androidx.benchmark.junit4.measureRepeated
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.example.wasm2kt.bench.overhead_rust.OverheadRustComponent
import com.example.wasm2kt.bench.overhead_rust_bump.OverheadRustBumpComponent
import com.example.wasm2kt.bench.overhead_rust_bump_wasmopt.OverheadRustBumpWasmoptComponent
import com.example.wasm2kt.bench.overhead_rust_lolalloc.OverheadRustLolallocComponent
import com.example.wasm2kt.bench.overhead_rust_lolalloc_wasmopt.OverheadRustLolallocWasmoptComponent
import com.example.wasm2kt.bench.overhead_rust_stack64k.OverheadRustStack64kComponent
import com.example.wasm2kt.bench.overhead_rust_stack64k_wasmopt.OverheadRustStack64kWasmoptComponent
import com.example.wasm2kt.bench.overhead_rust_stack64k_wasmopt_o3.OverheadRustStack64kWasmoptO3Component
import com.example.wasm2kt.bench.overhead_rust_stack64k_wasmopt_oz.OverheadRustStack64kWasmoptOzComponent
import com.example.wasm2kt.bench.overhead_rust_talc.OverheadRustTalcComponent
import com.example.wasm2kt.bench.overhead_rust_talc_wasmopt.OverheadRustTalcWasmoptComponent
import com.example.wasm2kt.bench.overhead_wat.OverheadWatComponent
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Steady-state ART overhead comparison across pure Kotlin, hand-written WAT (AOT), and Rust (AOT)
 * for identical algorithms (#212). Uses only the default AOT backend without Chicory or Wasmtime.
 */
@RunWith(AndroidJUnit4::class)
class OverheadBenchmark {
    @get:Rule val rule = BenchmarkRule()

    // Non-final scalar inputs prevent constant folding symmetrically across all 3 targets.
    private var argA: Int = 1
    private var argB: Int = 2
    private var lcgSeed: UInt = 1u
    private var lcgN: UInt = 1_000_000u
    private var acc: Long = 0L

    private fun finishRun() {
        assertTrue(acc != Long.MIN_VALUE)
    }

    private inline fun wat(crossinline op: context(com.example.wasm2kt.bench.overhead_wat.Session) () -> Unit) {
        com.example.wasm2kt.bench.overhead_wat.withSession(OverheadWatComponent) { op() }
    }

    private inline fun rust(crossinline op: context(com.example.wasm2kt.bench.overhead_rust.Session) () -> Unit) {
        com.example.wasm2kt.bench.overhead_rust.withSession(OverheadRustComponent) { op() }
    }

    private inline fun rustStack64k(crossinline op: context(com.example.wasm2kt.bench.overhead_rust_stack64k.Session) () -> Unit) {
        com.example.wasm2kt.bench.overhead_rust_stack64k.withSession(OverheadRustStack64kComponent) { op() }
    }

    private inline fun rustTalc(crossinline op: context(com.example.wasm2kt.bench.overhead_rust_talc.Session) () -> Unit) {
        com.example.wasm2kt.bench.overhead_rust_talc.withSession(OverheadRustTalcComponent) { op() }
    }

    private inline fun rustLolalloc(crossinline op: context(com.example.wasm2kt.bench.overhead_rust_lolalloc.Session) () -> Unit) {
        com.example.wasm2kt.bench.overhead_rust_lolalloc.withSession(OverheadRustLolallocComponent) { op() }
    }

    private inline fun rustBump(crossinline op: context(com.example.wasm2kt.bench.overhead_rust_bump.Session) () -> Unit) {
        com.example.wasm2kt.bench.overhead_rust_bump.withSession(OverheadRustBumpComponent) { op() }
    }

    private inline fun rustStack64kWasmopt(crossinline op: context(com.example.wasm2kt.bench.overhead_rust_stack64k_wasmopt.Session) () -> Unit) {
        com.example.wasm2kt.bench.overhead_rust_stack64k_wasmopt.withSession(OverheadRustStack64kWasmoptComponent) { op() }
    }

    private inline fun rustStack64kWasmoptOz(crossinline op: context(com.example.wasm2kt.bench.overhead_rust_stack64k_wasmopt_oz.Session) () -> Unit) {
        com.example.wasm2kt.bench.overhead_rust_stack64k_wasmopt_oz.withSession(OverheadRustStack64kWasmoptOzComponent) { op() }
    }

    private inline fun rustStack64kWasmoptO3(crossinline op: context(com.example.wasm2kt.bench.overhead_rust_stack64k_wasmopt_o3.Session) () -> Unit) {
        com.example.wasm2kt.bench.overhead_rust_stack64k_wasmopt_o3.withSession(OverheadRustStack64kWasmoptO3Component) { op() }
    }

    private inline fun rustTalcWasmopt(crossinline op: context(com.example.wasm2kt.bench.overhead_rust_talc_wasmopt.Session) () -> Unit) {
        com.example.wasm2kt.bench.overhead_rust_talc_wasmopt.withSession(OverheadRustTalcWasmoptComponent) { op() }
    }

    private inline fun rustLolallocWasmopt(crossinline op: context(com.example.wasm2kt.bench.overhead_rust_lolalloc_wasmopt.Session) () -> Unit) {
        com.example.wasm2kt.bench.overhead_rust_lolalloc_wasmopt.withSession(OverheadRustLolallocWasmoptComponent) { op() }
    }

    private inline fun rustBumpWasmopt(crossinline op: context(com.example.wasm2kt.bench.overhead_rust_bump_wasmopt.Session) () -> Unit) {
        com.example.wasm2kt.bench.overhead_rust_bump_wasmopt.withSession(OverheadRustBumpWasmoptComponent) { op() }
    }

    // ---- add

    @Test fun add_kotlin() {
        rule.measureRepeated { acc += KotlinOverhead.add(argA, argB).toLong() }
        finishRun()
    }

    @Test fun add_wat_aot() = wat {
        rule.measureRepeated { acc += com.example.wasm2kt.bench.overhead_wat.add(argA, argB).toLong() }
        finishRun()
    }

    @Test fun add_rust_aot() = rust {
        rule.measureRepeated { acc += com.example.wasm2kt.bench.overhead_rust.add(argA, argB).toLong() }
        finishRun()
    }

    @Test fun add_rust_stack64k_aot() = rustStack64k {
        rule.measureRepeated { acc += com.example.wasm2kt.bench.overhead_rust_stack64k.add(argA, argB).toLong() }
        finishRun()
    }

    @Test fun add_rust_talc_aot() = rustTalc {
        rule.measureRepeated { acc += com.example.wasm2kt.bench.overhead_rust_talc.add(argA, argB).toLong() }
        finishRun()
    }

    @Test fun add_rust_lolalloc_aot() = rustLolalloc {
        rule.measureRepeated { acc += com.example.wasm2kt.bench.overhead_rust_lolalloc.add(argA, argB).toLong() }
        finishRun()
    }

    @Test fun add_rust_bump_aot() = rustBump {
        rule.measureRepeated { acc += com.example.wasm2kt.bench.overhead_rust_bump.add(argA, argB).toLong() }
        finishRun()
    }

    @Test fun add_rust_stack64k_wasmopt_aot() = rustStack64kWasmopt {
        rule.measureRepeated { acc += com.example.wasm2kt.bench.overhead_rust_stack64k_wasmopt.add(argA, argB).toLong() }
        finishRun()
    }

    @Test fun add_rust_talc_wasmopt_aot() = rustTalcWasmopt {
        rule.measureRepeated { acc += com.example.wasm2kt.bench.overhead_rust_talc_wasmopt.add(argA, argB).toLong() }
        finishRun()
    }

    @Test fun add_rust_lolalloc_wasmopt_aot() = rustLolallocWasmopt {
        rule.measureRepeated { acc += com.example.wasm2kt.bench.overhead_rust_lolalloc_wasmopt.add(argA, argB).toLong() }
        finishRun()
    }

    @Test fun add_rust_bump_wasmopt_aot() = rustBumpWasmopt {
        rule.measureRepeated { acc += com.example.wasm2kt.bench.overhead_rust_bump_wasmopt.add(argA, argB).toLong() }
        finishRun()
    }

    // ---- lcg-sum (n = 1,000,000)

    @Test fun lcgSum1e6_kotlin() {
        rule.measureRepeated { acc += KotlinOverhead.lcgSum(lcgSeed, lcgN).toLong() }
        finishRun()
    }

    @Test fun lcgSum1e6_wat_aot() = wat {
        rule.measureRepeated { acc += com.example.wasm2kt.bench.overhead_wat.lcgSum(lcgSeed, lcgN).toLong() }
        finishRun()
    }

    @Test fun lcgSum1e6_rust_aot() = rust {
        rule.measureRepeated { acc += com.example.wasm2kt.bench.overhead_rust.lcgSum(lcgSeed, lcgN).toLong() }
        finishRun()
    }

    @Test fun lcgSum1e6_rust_stack64k_aot() = rustStack64k {
        rule.measureRepeated { acc += com.example.wasm2kt.bench.overhead_rust_stack64k.lcgSum(lcgSeed, lcgN).toLong() }
        finishRun()
    }

    @Test fun lcgSum1e6_rust_talc_aot() = rustTalc {
        rule.measureRepeated { acc += com.example.wasm2kt.bench.overhead_rust_talc.lcgSum(lcgSeed, lcgN).toLong() }
        finishRun()
    }

    @Test fun lcgSum1e6_rust_lolalloc_aot() = rustLolalloc {
        rule.measureRepeated { acc += com.example.wasm2kt.bench.overhead_rust_lolalloc.lcgSum(lcgSeed, lcgN).toLong() }
        finishRun()
    }

    @Test fun lcgSum1e6_rust_bump_aot() = rustBump {
        rule.measureRepeated { acc += com.example.wasm2kt.bench.overhead_rust_bump.lcgSum(lcgSeed, lcgN).toLong() }
        finishRun()
    }

    @Test fun lcgSum1e6_rust_stack64k_wasmopt_aot() = rustStack64kWasmopt {
        rule.measureRepeated { acc += com.example.wasm2kt.bench.overhead_rust_stack64k_wasmopt.lcgSum(lcgSeed, lcgN).toLong() }
        finishRun()
    }

    @Test fun lcgSum1e6_rust_stack64k_wasmopt_oz_aot() = rustStack64kWasmoptOz {
        rule.measureRepeated { acc += com.example.wasm2kt.bench.overhead_rust_stack64k_wasmopt_oz.lcgSum(lcgSeed, lcgN).toLong() }
        finishRun()
    }

    @Test fun lcgSum1e6_rust_stack64k_wasmopt_o3_aot() = rustStack64kWasmoptO3 {
        rule.measureRepeated { acc += com.example.wasm2kt.bench.overhead_rust_stack64k_wasmopt_o3.lcgSum(lcgSeed, lcgN).toLong() }
        finishRun()
    }

    @Test fun lcgSum1e6_rust_talc_wasmopt_aot() = rustTalcWasmopt {
        rule.measureRepeated { acc += com.example.wasm2kt.bench.overhead_rust_talc_wasmopt.lcgSum(lcgSeed, lcgN).toLong() }
        finishRun()
    }

    @Test fun lcgSum1e6_rust_lolalloc_wasmopt_aot() = rustLolallocWasmopt {
        rule.measureRepeated { acc += com.example.wasm2kt.bench.overhead_rust_lolalloc_wasmopt.lcgSum(lcgSeed, lcgN).toLong() }
        finishRun()
    }

    @Test fun lcgSum1e6_rust_bump_wasmopt_aot() = rustBumpWasmopt {
        rule.measureRepeated { acc += com.example.wasm2kt.bench.overhead_rust_bump_wasmopt.lcgSum(lcgSeed, lcgN).toLong() }
        finishRun()
    }

    // ---- checksum-bytes (16 B, 1 KiB, 64 KiB)

    @Test fun checksumBytes16_kotlin() {
        val data = OverheadPayloads.bytes16
        rule.measureRepeated { acc += KotlinOverhead.checksumBytes(data).toLong() }
        finishRun()
    }

    @Test fun checksumBytes16_wat_aot() = wat {
        val data = OverheadPayloads.bytes16
        rule.measureRepeated { acc += com.example.wasm2kt.bench.overhead_wat.checksumBytes(data).toLong() }
        finishRun()
    }

    @Test fun checksumBytes16_rust_aot() = rust {
        val data = OverheadPayloads.bytes16
        rule.measureRepeated { acc += com.example.wasm2kt.bench.overhead_rust.checksumBytes(data).toLong() }
        finishRun()
    }

    @Test fun checksumBytes16_rust_stack64k_aot() = rustStack64k {
        val data = OverheadPayloads.bytes16
        rule.measureRepeated { acc += com.example.wasm2kt.bench.overhead_rust_stack64k.checksumBytes(data).toLong() }
        finishRun()
    }

    @Test fun checksumBytes16_rust_talc_aot() = rustTalc {
        val data = OverheadPayloads.bytes16
        rule.measureRepeated { acc += com.example.wasm2kt.bench.overhead_rust_talc.checksumBytes(data).toLong() }
        finishRun()
    }

    @Test fun checksumBytes16_rust_lolalloc_aot() = rustLolalloc {
        val data = OverheadPayloads.bytes16
        rule.measureRepeated { acc += com.example.wasm2kt.bench.overhead_rust_lolalloc.checksumBytes(data).toLong() }
        finishRun()
    }

    @Test fun checksumBytes16_rust_bump_aot() = rustBump {
        val data = OverheadPayloads.bytes16
        rule.measureRepeated { acc += com.example.wasm2kt.bench.overhead_rust_bump.checksumBytes(data).toLong() }
        finishRun()
    }

    @Test fun checksumBytes16_rust_stack64k_wasmopt_aot() = rustStack64kWasmopt {
        val data = OverheadPayloads.bytes16
        rule.measureRepeated { acc += com.example.wasm2kt.bench.overhead_rust_stack64k_wasmopt.checksumBytes(data).toLong() }
        finishRun()
    }

    @Test fun checksumBytes16_rust_talc_wasmopt_aot() = rustTalcWasmopt {
        val data = OverheadPayloads.bytes16
        rule.measureRepeated { acc += com.example.wasm2kt.bench.overhead_rust_talc_wasmopt.checksumBytes(data).toLong() }
        finishRun()
    }

    @Test fun checksumBytes16_rust_lolalloc_wasmopt_aot() = rustLolallocWasmopt {
        val data = OverheadPayloads.bytes16
        rule.measureRepeated { acc += com.example.wasm2kt.bench.overhead_rust_lolalloc_wasmopt.checksumBytes(data).toLong() }
        finishRun()
    }

    @Test fun checksumBytes16_rust_bump_wasmopt_aot() = rustBumpWasmopt {
        val data = OverheadPayloads.bytes16
        rule.measureRepeated { acc += com.example.wasm2kt.bench.overhead_rust_bump_wasmopt.checksumBytes(data).toLong() }
        finishRun()
    }

    @Test fun checksumBytes1024_kotlin() {
        val data = OverheadPayloads.bytes1024
        rule.measureRepeated { acc += KotlinOverhead.checksumBytes(data).toLong() }
        finishRun()
    }

    @Test fun checksumBytes1024_wat_aot() = wat {
        val data = OverheadPayloads.bytes1024
        rule.measureRepeated { acc += com.example.wasm2kt.bench.overhead_wat.checksumBytes(data).toLong() }
        finishRun()
    }

    @Test fun checksumBytes1024_rust_aot() = rust {
        val data = OverheadPayloads.bytes1024
        rule.measureRepeated { acc += com.example.wasm2kt.bench.overhead_rust.checksumBytes(data).toLong() }
        finishRun()
    }

    @Test fun checksumBytes65536_kotlin() {
        val data = OverheadPayloads.bytes65536
        rule.measureRepeated { acc += KotlinOverhead.checksumBytes(data).toLong() }
        finishRun()
    }

    @Test fun checksumBytes65536_wat_aot() = wat {
        val data = OverheadPayloads.bytes65536
        rule.measureRepeated { acc += com.example.wasm2kt.bench.overhead_wat.checksumBytes(data).toLong() }
        finishRun()
    }

    @Test fun checksumBytes65536_rust_aot() = rust {
        val data = OverheadPayloads.bytes65536
        rule.measureRepeated { acc += com.example.wasm2kt.bench.overhead_rust.checksumBytes(data).toLong() }
        finishRun()
    }

    @Test fun checksumBytes65536_rust_stack64k_aot() = rustStack64k {
        val data = OverheadPayloads.bytes65536
        rule.measureRepeated { acc += com.example.wasm2kt.bench.overhead_rust_stack64k.checksumBytes(data).toLong() }
        finishRun()
    }

    @Test fun checksumBytes65536_rust_stack64k_wasmopt_aot() = rustStack64kWasmopt {
        val data = OverheadPayloads.bytes65536
        rule.measureRepeated { acc += com.example.wasm2kt.bench.overhead_rust_stack64k_wasmopt.checksumBytes(data).toLong() }
        finishRun()
    }

    @Test fun checksumBytes65536_rust_bump_aot() = rustBump {
        val data = OverheadPayloads.bytes65536
        rule.measureRepeated { acc += com.example.wasm2kt.bench.overhead_rust_bump.checksumBytes(data).toLong() }
        finishRun()
    }

    @Test fun checksumBytes65536_rust_bump_wasmopt_aot() = rustBumpWasmopt {
        val data = OverheadPayloads.bytes65536
        rule.measureRepeated { acc += com.example.wasm2kt.bench.overhead_rust_bump_wasmopt.checksumBytes(data).toLong() }
        finishRun()
    }

    // ---- transform-bytes (16 B, 1 KiB, 64 KiB)

    @Test fun transformBytes16_kotlin() {
        val data = OverheadPayloads.bytes16
        rule.measureRepeated {
            val res = KotlinOverhead.transformBytes(data)
            acc += res.size.toLong() + (res[0].toInt() and 0xFF)
        }
        finishRun()
    }

    @Test fun transformBytes16_wat_aot() = wat {
        val data = OverheadPayloads.bytes16
        rule.measureRepeated {
            val res = com.example.wasm2kt.bench.overhead_wat.transformBytes(data)
            acc += res.size.toLong() + (res[0].toInt() and 0xFF)
        }
        finishRun()
    }

    @Test fun transformBytes16_rust_aot() = rust {
        val data = OverheadPayloads.bytes16
        rule.measureRepeated {
            val res = com.example.wasm2kt.bench.overhead_rust.transformBytes(data)
            acc += res.size.toLong() + (res[0].toInt() and 0xFF)
        }
        finishRun()
    }

    @Test fun transformBytes16_rust_stack64k_aot() = rustStack64k {
        val data = OverheadPayloads.bytes16
        rule.measureRepeated {
            val res = com.example.wasm2kt.bench.overhead_rust_stack64k.transformBytes(data)
            acc += res.size.toLong() + (res[0].toInt() and 0xFF)
        }
        finishRun()
    }

    @Test fun transformBytes16_rust_talc_aot() = rustTalc {
        val data = OverheadPayloads.bytes16
        rule.measureRepeated {
            val res = com.example.wasm2kt.bench.overhead_rust_talc.transformBytes(data)
            acc += res.size.toLong() + (res[0].toInt() and 0xFF)
        }
        finishRun()
    }

    @Test fun transformBytes16_rust_lolalloc_aot() = rustLolalloc {
        val data = OverheadPayloads.bytes16
        rule.measureRepeated {
            val res = com.example.wasm2kt.bench.overhead_rust_lolalloc.transformBytes(data)
            acc += res.size.toLong() + (res[0].toInt() and 0xFF)
        }
        finishRun()
    }

    @Test fun transformBytes16_rust_bump_aot() = rustBump {
        val data = OverheadPayloads.bytes16
        rule.measureRepeated {
            val res = com.example.wasm2kt.bench.overhead_rust_bump.transformBytes(data)
            acc += res.size.toLong() + (res[0].toInt() and 0xFF)
        }
        finishRun()
    }

    @Test fun transformBytes16_rust_stack64k_wasmopt_aot() = rustStack64kWasmopt {
        val data = OverheadPayloads.bytes16
        rule.measureRepeated {
            val res = com.example.wasm2kt.bench.overhead_rust_stack64k_wasmopt.transformBytes(data)
            acc += res.size.toLong() + (res[0].toInt() and 0xFF)
        }
        finishRun()
    }

    @Test fun transformBytes16_rust_talc_wasmopt_aot() = rustTalcWasmopt {
        val data = OverheadPayloads.bytes16
        rule.measureRepeated {
            val res = com.example.wasm2kt.bench.overhead_rust_talc_wasmopt.transformBytes(data)
            acc += res.size.toLong() + (res[0].toInt() and 0xFF)
        }
        finishRun()
    }

    @Test fun transformBytes16_rust_lolalloc_wasmopt_aot() = rustLolallocWasmopt {
        val data = OverheadPayloads.bytes16
        rule.measureRepeated {
            val res = com.example.wasm2kt.bench.overhead_rust_lolalloc_wasmopt.transformBytes(data)
            acc += res.size.toLong() + (res[0].toInt() and 0xFF)
        }
        finishRun()
    }

    @Test fun transformBytes16_rust_bump_wasmopt_aot() = rustBumpWasmopt {
        val data = OverheadPayloads.bytes16
        rule.measureRepeated {
            val res = com.example.wasm2kt.bench.overhead_rust_bump_wasmopt.transformBytes(data)
            acc += res.size.toLong() + (res[0].toInt() and 0xFF)
        }
        finishRun()
    }

    @Test fun transformBytes1024_kotlin() {
        val data = OverheadPayloads.bytes1024
        rule.measureRepeated {
            val res = KotlinOverhead.transformBytes(data)
            acc += res.size.toLong() + (res[0].toInt() and 0xFF)
        }
        finishRun()
    }

    @Test fun transformBytes1024_wat_aot() = wat {
        val data = OverheadPayloads.bytes1024
        rule.measureRepeated {
            val res = com.example.wasm2kt.bench.overhead_wat.transformBytes(data)
            acc += res.size.toLong() + (res[0].toInt() and 0xFF)
        }
        finishRun()
    }

    @Test fun transformBytes1024_rust_aot() = rust {
        val data = OverheadPayloads.bytes1024
        rule.measureRepeated {
            val res = com.example.wasm2kt.bench.overhead_rust.transformBytes(data)
            acc += res.size.toLong() + (res[0].toInt() and 0xFF)
        }
        finishRun()
    }

    @Test fun transformBytes65536_kotlin() {
        val data = OverheadPayloads.bytes65536
        rule.measureRepeated {
            val res = KotlinOverhead.transformBytes(data)
            acc += res.size.toLong() + (res[0].toInt() and 0xFF)
        }
        finishRun()
    }

    @Test fun transformBytes65536_wat_aot() = wat {
        val data = OverheadPayloads.bytes65536
        rule.measureRepeated {
            val res = com.example.wasm2kt.bench.overhead_wat.transformBytes(data)
            acc += res.size.toLong() + (res[0].toInt() and 0xFF)
        }
        finishRun()
    }

    @Test fun transformBytes65536_rust_aot() = rust {
        val data = OverheadPayloads.bytes65536
        rule.measureRepeated {
            val res = com.example.wasm2kt.bench.overhead_rust.transformBytes(data)
            acc += res.size.toLong() + (res[0].toInt() and 0xFF)
        }
        finishRun()
    }

    @Test fun transformBytes65536_rust_stack64k_aot() = rustStack64k {
        val data = OverheadPayloads.bytes65536
        rule.measureRepeated {
            val res = com.example.wasm2kt.bench.overhead_rust_stack64k.transformBytes(data)
            acc += res.size.toLong() + (res[0].toInt() and 0xFF)
        }
        finishRun()
    }

    @Test fun transformBytes65536_rust_stack64k_wasmopt_aot() = rustStack64kWasmopt {
        val data = OverheadPayloads.bytes65536
        rule.measureRepeated {
            val res = com.example.wasm2kt.bench.overhead_rust_stack64k_wasmopt.transformBytes(data)
            acc += res.size.toLong() + (res[0].toInt() and 0xFF)
        }
        finishRun()
    }

    @Test fun transformBytes65536_rust_bump_aot() = rustBump {
        val data = OverheadPayloads.bytes65536
        rule.measureRepeated {
            val res = com.example.wasm2kt.bench.overhead_rust_bump.transformBytes(data)
            acc += res.size.toLong() + (res[0].toInt() and 0xFF)
        }
        finishRun()
    }

    @Test fun transformBytes65536_rust_bump_wasmopt_aot() = rustBumpWasmopt {
        val data = OverheadPayloads.bytes65536
        rule.measureRepeated {
            val res = com.example.wasm2kt.bench.overhead_rust_bump_wasmopt.transformBytes(data)
            acc += res.size.toLong() + (res[0].toInt() and 0xFF)
        }
        finishRun()
    }

    // ---- uppercase-ascii (16 B, 4 KiB)

    @Test fun uppercaseAscii16_kotlin() {
        val text = OverheadPayloads.text16
        rule.measureRepeated {
            val res = KotlinOverhead.uppercaseAscii(text)
            acc += res.length.toLong() + res[0].code
        }
        finishRun()
    }

    @Test fun uppercaseAscii16_wat_aot() = wat {
        val text = OverheadPayloads.text16
        rule.measureRepeated {
            val res = com.example.wasm2kt.bench.overhead_wat.uppercaseAscii(text)
            acc += res.length.toLong() + res[0].code
        }
        finishRun()
    }

    @Test fun uppercaseAscii16_rust_aot() = rust {
        val text = OverheadPayloads.text16
        rule.measureRepeated {
            val res = com.example.wasm2kt.bench.overhead_rust.uppercaseAscii(text)
            acc += res.length.toLong() + res[0].code
        }
        finishRun()
    }

    @Test fun uppercaseAscii16_rust_stack64k_aot() = rustStack64k {
        val text = OverheadPayloads.text16
        rule.measureRepeated {
            val res = com.example.wasm2kt.bench.overhead_rust_stack64k.uppercaseAscii(text)
            acc += res.length.toLong() + res[0].code
        }
        finishRun()
    }

    @Test fun uppercaseAscii16_rust_talc_aot() = rustTalc {
        val text = OverheadPayloads.text16
        rule.measureRepeated {
            val res = com.example.wasm2kt.bench.overhead_rust_talc.uppercaseAscii(text)
            acc += res.length.toLong() + res[0].code
        }
        finishRun()
    }

    @Test fun uppercaseAscii16_rust_lolalloc_aot() = rustLolalloc {
        val text = OverheadPayloads.text16
        rule.measureRepeated {
            val res = com.example.wasm2kt.bench.overhead_rust_lolalloc.uppercaseAscii(text)
            acc += res.length.toLong() + res[0].code
        }
        finishRun()
    }

    @Test fun uppercaseAscii16_rust_bump_aot() = rustBump {
        val text = OverheadPayloads.text16
        rule.measureRepeated {
            val res = com.example.wasm2kt.bench.overhead_rust_bump.uppercaseAscii(text)
            acc += res.length.toLong() + res[0].code
        }
        finishRun()
    }

    @Test fun uppercaseAscii16_rust_stack64k_wasmopt_aot() = rustStack64kWasmopt {
        val text = OverheadPayloads.text16
        rule.measureRepeated {
            val res = com.example.wasm2kt.bench.overhead_rust_stack64k_wasmopt.uppercaseAscii(text)
            acc += res.length.toLong() + res[0].code
        }
        finishRun()
    }

    @Test fun uppercaseAscii16_rust_talc_wasmopt_aot() = rustTalcWasmopt {
        val text = OverheadPayloads.text16
        rule.measureRepeated {
            val res = com.example.wasm2kt.bench.overhead_rust_talc_wasmopt.uppercaseAscii(text)
            acc += res.length.toLong() + res[0].code
        }
        finishRun()
    }

    @Test fun uppercaseAscii16_rust_lolalloc_wasmopt_aot() = rustLolallocWasmopt {
        val text = OverheadPayloads.text16
        rule.measureRepeated {
            val res = com.example.wasm2kt.bench.overhead_rust_lolalloc_wasmopt.uppercaseAscii(text)
            acc += res.length.toLong() + res[0].code
        }
        finishRun()
    }

    @Test fun uppercaseAscii16_rust_bump_wasmopt_aot() = rustBumpWasmopt {
        val text = OverheadPayloads.text16
        rule.measureRepeated {
            val res = com.example.wasm2kt.bench.overhead_rust_bump_wasmopt.uppercaseAscii(text)
            acc += res.length.toLong() + res[0].code
        }
        finishRun()
    }

    @Test fun uppercaseAscii4096_kotlin() {
        val text = OverheadPayloads.text4096
        rule.measureRepeated {
            val res = KotlinOverhead.uppercaseAscii(text)
            acc += res.length.toLong() + res[0].code
        }
        finishRun()
    }

    @Test fun uppercaseAscii4096_wat_aot() = wat {
        val text = OverheadPayloads.text4096
        rule.measureRepeated {
            val res = com.example.wasm2kt.bench.overhead_wat.uppercaseAscii(text)
            acc += res.length.toLong() + res[0].code
        }
        finishRun()
    }

    @Test fun uppercaseAscii4096_rust_aot() = rust {
        val text = OverheadPayloads.text4096
        rule.measureRepeated {
            val res = com.example.wasm2kt.bench.overhead_rust.uppercaseAscii(text)
            acc += res.length.toLong() + res[0].code
        }
        finishRun()
    }

    @Test fun uppercaseAscii4096_rust_stack64k_aot() = rustStack64k {
        val text = OverheadPayloads.text4096
        rule.measureRepeated {
            val res = com.example.wasm2kt.bench.overhead_rust_stack64k.uppercaseAscii(text)
            acc += res.length.toLong() + res[0].code
        }
        finishRun()
    }

    @Test fun uppercaseAscii4096_rust_stack64k_wasmopt_aot() = rustStack64kWasmopt {
        val text = OverheadPayloads.text4096
        rule.measureRepeated {
            val res = com.example.wasm2kt.bench.overhead_rust_stack64k_wasmopt.uppercaseAscii(text)
            acc += res.length.toLong() + res[0].code
        }
        finishRun()
    }

    @Test fun uppercaseAscii4096_rust_bump_aot() = rustBump {
        val text = OverheadPayloads.text4096
        rule.measureRepeated {
            val res = com.example.wasm2kt.bench.overhead_rust_bump.uppercaseAscii(text)
            acc += res.length.toLong() + res[0].code
        }
        finishRun()
    }

    @Test fun uppercaseAscii4096_rust_bump_wasmopt_aot() = rustBumpWasmopt {
        val text = OverheadPayloads.text4096
        rule.measureRepeated {
            val res = com.example.wasm2kt.bench.overhead_rust_bump_wasmopt.uppercaseAscii(text)
            acc += res.length.toLong() + res[0].code
        }
        finishRun()
    }
}
