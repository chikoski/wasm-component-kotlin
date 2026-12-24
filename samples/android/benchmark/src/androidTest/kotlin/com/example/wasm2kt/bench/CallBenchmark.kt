package com.example.wasm2kt.bench

import androidx.benchmark.junit4.BenchmarkRule
import androidx.benchmark.junit4.measureRepeated
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import com.example.wasm2kt.bench.arithmetic_aot.ArithmeticAotComponent
import com.example.wasm2kt.bench.heavy_aot.HeavyAotComponent
import com.example.wasm2kt.bench.types_aot.TypesAotComponent

/**
 * Steady-state per-call costs on ART for the AOT backend (ADR-0023).
 */
@RunWith(AndroidJUnit4::class)
class CallBenchmark {
    @get:Rule val rule = BenchmarkRule()

    @Test fun add_staticAot_dsl() =
        com.example.wasm2kt.bench.arithmetic_aot.withSession(ArithmeticAotComponent) {
            rule.measureRepeated { com.example.wasm2kt.bench.arithmetic_aot.add(1, 2) }
        }

    private inline fun <T> typesStaticAot(crossinline op: context(com.example.wasm2kt.bench.types_aot.Session) () -> T) =
        com.example.wasm2kt.bench.types_aot.withSession(TypesAotComponent) { rule.measureRepeated { op() } }

    @Test fun echoName5_staticAot_dsl() = typesStaticAot { com.example.wasm2kt.bench.types_aot.echoName("hello") }
    @Test fun echoBytes16_staticAot_dsl() {
        val b = Payloads.bytes.getValue(16)
        typesStaticAot { com.example.wasm2kt.bench.types_aot.echoBytes(b) }
    }
    @Test fun echoBytes1024_staticAot_dsl() {
        val b = Payloads.bytes.getValue(1024)
        typesStaticAot { com.example.wasm2kt.bench.types_aot.echoBytes(b) }
    }
    @Test fun echoBytes65536_staticAot_dsl() {
        val b = Payloads.bytes.getValue(65536)
        typesStaticAot { com.example.wasm2kt.bench.types_aot.echoBytes(b) }
    }
    @Test fun echoBlob1024_staticAot_dsl() {
        val blob = com.example.wasm2kt.bench.types_aot.Blob(name = "sample", data = Payloads.bytes.getValue(1024), tag = 7u)
        typesStaticAot { com.example.wasm2kt.bench.types_aot.echoBlob(blob) }
    }

    private inline fun heavyStaticAot(crossinline op: context(com.example.wasm2kt.bench.heavy_aot.Session) () -> Any?) =
        com.example.wasm2kt.bench.heavy_aot.withSession(HeavyAotComponent) { rule.measureRepeated { op() } }

    @Test fun lcgSum1e6_staticAot_dsl() = heavyStaticAot { com.example.wasm2kt.bench.heavy_aot.lcgSum(1u, 1_000_000u) }
    @Test fun regexCount16B_staticAot_dsl() = heavyStaticAot { com.example.wasm2kt.bench.heavy_aot.regexCount("[a-z]+ing", "running walking ") }
    @Test fun regexCount14KiB_staticAot_dsl() = heavyStaticAot { com.example.wasm2kt.bench.heavy_aot.regexCount("[a-z]+ing", Payloads.text) }
    @Test fun jsonRoundtrip13KiB_staticAot_dsl() = heavyStaticAot { com.example.wasm2kt.bench.heavy_aot.jsonRoundtrip(Payloads.json) }
    @Test fun sortBytes64KiB_staticAot_dsl() = heavyStaticAot { com.example.wasm2kt.bench.heavy_aot.sortBytes(Payloads.sortInput) }
}
