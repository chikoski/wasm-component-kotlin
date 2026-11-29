package com.example.wasm2kt.bench

import com.example.wasm2kt.bench.overhead_rust.OverheadRustComponent
import com.example.wasm2kt.bench.overhead_wat.OverheadWatComponent
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

class OverheadParityTest {
    private fun watMemoryPages(session: Any): Int {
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

    @Test
    fun `pure Kotlin, WAT AOT, and Rust AOT produce identical outputs across all workloads and edge cases`() {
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

        com.example.wasm2kt.bench.overhead_wat.openSession(OverheadWatComponent).use { watSession ->
            context(watSession) {
            com.example.wasm2kt.bench.overhead_rust.withSession(OverheadRustComponent) {
                for ((a, b) in addCases) {
                    val expected = KotlinOverhead.add(a, b)
                    assertEquals("wat add($a, $b)", expected, com.example.wasm2kt.bench.overhead_wat.add(a, b))
                    assertEquals("rust add($a, $b)", expected, com.example.wasm2kt.bench.overhead_rust.add(a, b))
                }

                for ((seed, n) in lcgCases) {
                    val expected = KotlinOverhead.lcgSum(seed, n)
                    assertEquals("wat lcgSum($seed, $n)", expected, com.example.wasm2kt.bench.overhead_wat.lcgSum(seed, n))
                    assertEquals("rust lcgSum($seed, $n)", expected, com.example.wasm2kt.bench.overhead_rust.lcgSum(seed, n))
                }

                for (data in byteCases) {
                    val expectedChecksum = KotlinOverhead.checksumBytes(data)
                    assertEquals(
                        "wat checksumBytes(${data.size})",
                        expectedChecksum,
                        com.example.wasm2kt.bench.overhead_wat.checksumBytes(data),
                    )
                    assertEquals(
                        "rust checksumBytes(${data.size})",
                        expectedChecksum,
                        com.example.wasm2kt.bench.overhead_rust.checksumBytes(data),
                    )

                    val expectedTransformed = KotlinOverhead.transformBytes(data)
                    assertArrayEquals(
                        "wat transformBytes(${data.size})",
                        expectedTransformed,
                        com.example.wasm2kt.bench.overhead_wat.transformBytes(data),
                    )
                    assertArrayEquals(
                        "rust transformBytes(${data.size})",
                        expectedTransformed,
                        com.example.wasm2kt.bench.overhead_rust.transformBytes(data),
                    )
                }

                for (text in textCases) {
                    val expectedText = KotlinOverhead.uppercaseAscii(text)
                    assertEquals(
                        "wat uppercaseAscii(${text.length})",
                        expectedText,
                        com.example.wasm2kt.bench.overhead_wat.uppercaseAscii(text),
                    )
                    assertEquals(
                        "rust uppercaseAscii(${text.length})",
                        expectedText,
                        com.example.wasm2kt.bench.overhead_rust.uppercaseAscii(text),
                    )
                }

                // Repeated calls on a single session must reset bump scratch so linear memory stays at 2 pages.
                val stressBytes = Random(99).nextBytes(65536)
                val expectedStressChecksum = KotlinOverhead.checksumBytes(stressBytes)
                val expectedStressTransform = KotlinOverhead.transformBytes(stressBytes)
                val stressText = textCases.last()
                val expectedStressText = KotlinOverhead.uppercaseAscii(stressText)
                repeat(500) { iter ->
                    assertEquals(
                        "wat stress checksum iter=$iter",
                        expectedStressChecksum,
                        com.example.wasm2kt.bench.overhead_wat.checksumBytes(stressBytes),
                    )
                    assertEquals(
                        "rust stress checksum iter=$iter",
                        expectedStressChecksum,
                        com.example.wasm2kt.bench.overhead_rust.checksumBytes(stressBytes),
                    )
                    assertArrayEquals(
                        "wat stress transform iter=$iter",
                        expectedStressTransform,
                        com.example.wasm2kt.bench.overhead_wat.transformBytes(stressBytes),
                    )
                    assertArrayEquals(
                        "rust stress transform iter=$iter",
                        expectedStressTransform,
                        com.example.wasm2kt.bench.overhead_rust.transformBytes(stressBytes),
                    )
                    assertEquals(
                        "wat stress uppercase iter=$iter",
                        expectedStressText,
                        com.example.wasm2kt.bench.overhead_wat.uppercaseAscii(stressText),
                    )
                    assertEquals(
                        "rust stress uppercase iter=$iter",
                        expectedStressText,
                        com.example.wasm2kt.bench.overhead_rust.uppercaseAscii(stressText),
                    )
                }
                assertEquals(
                    "WAT linear memory should remain at 2 pages when bump scratch resets",
                    2,
                    watMemoryPages(watSession),
                )

                // Exceeds initial 2 pages (128 KiB) to exercise cabi_realloc memory.grow in WAT.
                val large = Random(131072).nextBytes(131072)
                val expectedLargeChecksum = KotlinOverhead.checksumBytes(large)
                val expectedLargeTransform = KotlinOverhead.transformBytes(large)
                assertEquals(expectedLargeChecksum, com.example.wasm2kt.bench.overhead_wat.checksumBytes(large))
                assertEquals(expectedLargeChecksum, com.example.wasm2kt.bench.overhead_rust.checksumBytes(large))
                assertArrayEquals(expectedLargeTransform, com.example.wasm2kt.bench.overhead_wat.transformBytes(large))
                assertArrayEquals(expectedLargeTransform, com.example.wasm2kt.bench.overhead_rust.transformBytes(large))
                assertTrue(watMemoryPages(watSession) > 2)
            }
            }
        }
    }
}
