package com.example.wasm2kt.bench

import com.example.wasm2kt.bench.overhead_rust.OverheadRustComponent
import com.example.wasm2kt.bench.overhead_rust_bump.OverheadRustBumpComponent
import com.example.wasm2kt.bench.overhead_rust_lolalloc.OverheadRustLolallocComponent
import com.example.wasm2kt.bench.overhead_rust_stack64k.OverheadRustStack64kComponent
import com.example.wasm2kt.bench.overhead_rust_talc.OverheadRustTalcComponent
import com.example.wasm2kt.bench.overhead_wat.OverheadWatComponent
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

class OverheadParityTest {
    private fun linearMemoryPages(session: Any): Int {
        var cls: Class<*>? = session.javaClass
        while (cls != null) {
            for (cf in cls.declaredFields) {
                if (cf.type.name == "wasm2kt.runtime.aot.LinearMemory") {
                    cf.isAccessible = true
                    val mem = cf.get(session)!!
                    return mem.javaClass.getMethod("pages").invoke(mem) as Int
                }
            }
            cls = cls.superclass
        }
        error("Could not locate LinearMemory on ${session.javaClass}")
    }

    private class TargetOps(
        val name: String,
        val session: AutoCloseable,
        val expectedInitPages: Int,
        val expectedExactStressPages: Int?,
        val add: (Int, Int) -> Int,
        val lcgSum: (UInt, UInt) -> ULong,
        val checksumBytes: (ByteArray) -> UInt,
        val transformBytes: (ByteArray) -> ByteArray,
        val uppercaseAscii: (String) -> String,
    )

    @Test
    fun `pure Kotlin, WAT AOT, Rust AOT, and optimized Rust variants produce identical outputs across all workloads and edge cases`() {
        val addCases = listOf(
            0 to 0,
            1 to 2,
            -1 to 1,
            Int.MAX_VALUE to 1,
            Int.MIN_VALUE to -1,
        )
        val lcgCases = listOf(
            1u to 0u,
            1u to 1u,
            1u to 1000u,
            0xFFFF_FFFFu to 10_000u,
        )
        val byteCases = listOf(
            ByteArray(0),
            byteArrayOf(0x00, 0x7F, 0x80.toByte(), 0xFF.toByte()),
            Random(16).nextBytes(16),
            Random(1024).nextBytes(1024),
            Random(65536).nextBytes(65536),
        )
        val textCases = listOf(
            "",
            "a",
            "z",
            "azAZ09!@",
            "Hello, Wasm 123!",
            "こんにちは wasm 世界 🚀 abcXYZ",
            "The quick brown fox jumps over 123 lazy dogs! AbCdEfGhIjKlMnOp.\n".repeat(64),
        )

        val watSession = com.example.wasm2kt.bench.overhead_wat.openSession(OverheadWatComponent)
        val rustSession = com.example.wasm2kt.bench.overhead_rust.openSession(OverheadRustComponent)
        val stack64kSession = com.example.wasm2kt.bench.overhead_rust_stack64k.openSession(OverheadRustStack64kComponent)
        val talcSession = com.example.wasm2kt.bench.overhead_rust_talc.openSession(OverheadRustTalcComponent)
        val lolSession = com.example.wasm2kt.bench.overhead_rust_lolalloc.openSession(OverheadRustLolallocComponent)
        val bumpSession = com.example.wasm2kt.bench.overhead_rust_bump.openSession(OverheadRustBumpComponent)

        val targets = listOf(
            TargetOps(
                "wat",
                watSession,
                expectedInitPages = 2,
                expectedExactStressPages = 2,
                add = { a, b -> context(watSession) { com.example.wasm2kt.bench.overhead_wat.add(a, b) } },
                lcgSum = { s, n -> context(watSession) { com.example.wasm2kt.bench.overhead_wat.lcgSum(s, n) } },
                checksumBytes = { d -> context(watSession) { com.example.wasm2kt.bench.overhead_wat.checksumBytes(d) } },
                transformBytes = { d -> context(watSession) { com.example.wasm2kt.bench.overhead_wat.transformBytes(d) } },
                uppercaseAscii = { s -> context(watSession) { com.example.wasm2kt.bench.overhead_wat.uppercaseAscii(s) } },
            ),
            TargetOps(
                "rust",
                rustSession,
                expectedInitPages = 17,
                expectedExactStressPages = null,
                add = { a, b -> context(rustSession) { com.example.wasm2kt.bench.overhead_rust.add(a, b) } },
                lcgSum = { s, n -> context(rustSession) { com.example.wasm2kt.bench.overhead_rust.lcgSum(s, n) } },
                checksumBytes = { d -> context(rustSession) { com.example.wasm2kt.bench.overhead_rust.checksumBytes(d) } },
                transformBytes = { d -> context(rustSession) { com.example.wasm2kt.bench.overhead_rust.transformBytes(d) } },
                uppercaseAscii = { s -> context(rustSession) { com.example.wasm2kt.bench.overhead_rust.uppercaseAscii(s) } },
            ),
            TargetOps(
                "rust-stack64k",
                stack64kSession,
                expectedInitPages = 2,
                expectedExactStressPages = null,
                add = { a, b -> context(stack64kSession) { com.example.wasm2kt.bench.overhead_rust_stack64k.add(a, b) } },
                lcgSum = { s, n -> context(stack64kSession) { com.example.wasm2kt.bench.overhead_rust_stack64k.lcgSum(s, n) } },
                checksumBytes = { d -> context(stack64kSession) { com.example.wasm2kt.bench.overhead_rust_stack64k.checksumBytes(d) } },
                transformBytes = { d -> context(stack64kSession) { com.example.wasm2kt.bench.overhead_rust_stack64k.transformBytes(d) } },
                uppercaseAscii = { s -> context(stack64kSession) { com.example.wasm2kt.bench.overhead_rust_stack64k.uppercaseAscii(s) } },
            ),
            TargetOps(
                "rust-talc",
                talcSession,
                expectedInitPages = 2,
                expectedExactStressPages = null,
                add = { a, b -> context(talcSession) { com.example.wasm2kt.bench.overhead_rust_talc.add(a, b) } },
                lcgSum = { s, n -> context(talcSession) { com.example.wasm2kt.bench.overhead_rust_talc.lcgSum(s, n) } },
                checksumBytes = { d -> context(talcSession) { com.example.wasm2kt.bench.overhead_rust_talc.checksumBytes(d) } },
                transformBytes = { d -> context(talcSession) { com.example.wasm2kt.bench.overhead_rust_talc.transformBytes(d) } },
                uppercaseAscii = { s -> context(talcSession) { com.example.wasm2kt.bench.overhead_rust_talc.uppercaseAscii(s) } },
            ),
            TargetOps(
                "rust-lolalloc",
                lolSession,
                expectedInitPages = 2,
                expectedExactStressPages = null,
                add = { a, b -> context(lolSession) { com.example.wasm2kt.bench.overhead_rust_lolalloc.add(a, b) } },
                lcgSum = { s, n -> context(lolSession) { com.example.wasm2kt.bench.overhead_rust_lolalloc.lcgSum(s, n) } },
                checksumBytes = { d -> context(lolSession) { com.example.wasm2kt.bench.overhead_rust_lolalloc.checksumBytes(d) } },
                transformBytes = { d -> context(lolSession) { com.example.wasm2kt.bench.overhead_rust_lolalloc.transformBytes(d) } },
                uppercaseAscii = { s -> context(lolSession) { com.example.wasm2kt.bench.overhead_rust_lolalloc.uppercaseAscii(s) } },
            ),
            TargetOps(
                "rust-bump",
                bumpSession,
                expectedInitPages = 2,
                expectedExactStressPages = 3,
                add = { a, b -> context(bumpSession) { com.example.wasm2kt.bench.overhead_rust_bump.add(a, b) } },
                lcgSum = { s, n -> context(bumpSession) { com.example.wasm2kt.bench.overhead_rust_bump.lcgSum(s, n) } },
                checksumBytes = { d -> context(bumpSession) { com.example.wasm2kt.bench.overhead_rust_bump.checksumBytes(d) } },
                transformBytes = { d -> context(bumpSession) { com.example.wasm2kt.bench.overhead_rust_bump.transformBytes(d) } },
                uppercaseAscii = { s -> context(bumpSession) { com.example.wasm2kt.bench.overhead_rust_bump.uppercaseAscii(s) } },
            ),
        )

        val stressBytes = Random(99).nextBytes(65536)
        val expectedStressChecksum = KotlinOverhead.checksumBytes(stressBytes)
        val expectedStressTransform = KotlinOverhead.transformBytes(stressBytes)
        val stressText = textCases.last()
        val expectedStressText = KotlinOverhead.uppercaseAscii(stressText)
        val large = Random(131072).nextBytes(131072)
        val expectedLargeChecksum = KotlinOverhead.checksumBytes(large)
        val expectedLargeTransform = KotlinOverhead.transformBytes(large)

        for (t in targets) {
            t.session.use { session ->
                assertEquals("${t.name} initial pages", t.expectedInitPages, linearMemoryPages(session))

                for ((a, b) in addCases) {
                    assertEquals("${t.name} add($a, $b)", KotlinOverhead.add(a, b), t.add(a, b))
                }
                for ((seed, n) in lcgCases) {
                    assertEquals("${t.name} lcgSum($seed, $n)", KotlinOverhead.lcgSum(seed, n), t.lcgSum(seed, n))
                }
                for (data in byteCases) {
                    assertEquals("${t.name} checksumBytes(${data.size})", KotlinOverhead.checksumBytes(data), t.checksumBytes(data))
                    assertArrayEquals("${t.name} transformBytes(${data.size})", KotlinOverhead.transformBytes(data), t.transformBytes(data))
                }
                for (text in textCases) {
                    assertEquals("${t.name} uppercaseAscii(${text.length})", KotlinOverhead.uppercaseAscii(text), t.uppercaseAscii(text))
                }

                assertEquals(expectedStressChecksum, t.checksumBytes(stressBytes))
                assertArrayEquals(expectedStressTransform, t.transformBytes(stressBytes))
                assertEquals(expectedStressText, t.uppercaseAscii(stressText))
                val pagesAfterWarm = linearMemoryPages(session)
                if (t.expectedExactStressPages != null) {
                    assertEquals("${t.name} stress pages", t.expectedExactStressPages, pagesAfterWarm)
                }

                repeat(500) { iter ->
                    assertEquals("${t.name} stress checksum iter=$iter", expectedStressChecksum, t.checksumBytes(stressBytes))
                    assertArrayEquals("${t.name} stress transform iter=$iter", expectedStressTransform, t.transformBytes(stressBytes))
                    assertEquals("${t.name} stress uppercase iter=$iter", expectedStressText, t.uppercaseAscii(stressText))
                }
                assertEquals("${t.name} linear memory must remain bounded across repeated 64 KiB calls", pagesAfterWarm, linearMemoryPages(session))

                assertEquals(expectedLargeChecksum, t.checksumBytes(large))
                assertArrayEquals(expectedLargeTransform, t.transformBytes(large))
                assertTrue("${t.name} memory.grow for 128 KiB payload", linearMemoryPages(session) > t.expectedInitPages)
            }
        }
    }
}
