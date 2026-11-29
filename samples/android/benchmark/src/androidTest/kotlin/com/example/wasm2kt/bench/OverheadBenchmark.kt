package com.example.wasm2kt.bench

import androidx.benchmark.junit4.BenchmarkRule
import androidx.benchmark.junit4.measureRepeated
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.example.wasm2kt.bench.overhead_rust.OverheadRustComponent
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
}
