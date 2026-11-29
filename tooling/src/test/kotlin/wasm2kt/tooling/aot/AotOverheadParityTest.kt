package wasm2kt.tooling.aot

import org.jetbrains.kotlin.cli.common.ExitCode
import org.jetbrains.kotlin.cli.jvm.K2JVMCompiler
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.net.URLClassLoader
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import kotlin.io.path.name
import kotlin.test.assertEquals

class AotOverheadParityTest {
    private val fixtures: Path = Paths.get(System.getProperty("wasm2kt.fixtures"))

    @Test
    fun `overhead-wat and overhead-rust AOT components compile, match Kotlin reference across edge cases, and reset WAT scratch`(@TempDir dir: Path) {
        val wat = AotComponentBuild.run(fixtures.resolve("overhead-wat.wasm"), "overhead-wat", "com.example.aot.ow", dir.resolve("ow"))
        val rust = AotComponentBuild.run(fixtures.resolve("overhead-rust.wasm"), "overhead-rust", "com.example.aot.or", dir.resolve("or"))

        val harness = dir.resolve("OverheadParityHarness.kt")
        Files.writeString(
            harness,
            """
            package harness

            import com.example.aot.ow.OverheadWatComponent
            import com.example.aot.or.OverheadRustComponent
            import kotlin.random.Random

            // Mirrors `KotlinOverhead` in `samples/android/benchmark` (separate composite build).
            private object Ref {
                fun add(a: Int, b: Int): Int = a + b
                fun lcgSum(seed: UInt, n: UInt): ULong {
                    var x = seed.toInt()
                    var sum = 0L
                    var rem = n.toInt()
                    while (rem != 0) {
                        x = x * 1_664_525 + 1_013_904_223
                        sum += (x ushr 8).toLong()
                        rem--
                    }
                    return sum.toULong()
                }
                fun checksumBytes(data: ByteArray): UInt {
                    var h = 0x811c9dc5.toInt()
                    for (i in data.indices) h = (h xor (data[i].toInt() and 0xFF)) * 0x01000193
                    return h.toUInt()
                }
                fun transformBytes(data: ByteArray): ByteArray {
                    val out = ByteArray(data.size)
                    for (i in data.indices) {
                        val b = data[i].toInt() and 0xFF
                        out[i] = ((b * 33 + 17) xor 0x5A).toByte()
                    }
                    return out
                }
                fun uppercaseAscii(text: String): String {
                    val out = CharArray(text.length)
                    for (i in 0 until text.length) {
                        val c = text[i]
                        out[i] = if (c in 'a'..'z') (c.code - 32).toChar() else c
                    }
                    return String(out)
                }
            }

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
                error("Could not locate LinearMemory on ${'$'}{session.javaClass}")
            }

            fun run(): String {
                val addCases = listOf(0 to 0, 1 to 2, -1 to 1, Int.MAX_VALUE to 1, Int.MIN_VALUE to -1)
                val lcgCases = listOf(1u to 0u, 1u to 1u, 1u to 1000u, 0xFFFF_FFFFu to 10_000u)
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
                    "こんにちは wasm 世界 🚀 abcXYZ".repeat(40),
                )

                com.example.aot.ow.openSession(OverheadWatComponent).use { watSession ->
                    context(watSession) {
                    com.example.aot.or.withSession(OverheadRustComponent) {
                        for ((a, b) in addCases) {
                            val expected = Ref.add(a, b)
                            require(com.example.aot.ow.add(a, b) == expected)
                            require(com.example.aot.or.add(a, b) == expected)
                        }
                        for ((seed, n) in lcgCases) {
                            val expected = Ref.lcgSum(seed, n)
                            require(com.example.aot.ow.lcgSum(seed, n) == expected)
                            require(com.example.aot.or.lcgSum(seed, n) == expected)
                        }
                        for (data in byteCases) {
                            val expectedSum = Ref.checksumBytes(data)
                            require(com.example.aot.ow.checksumBytes(data) == expectedSum)
                            require(com.example.aot.or.checksumBytes(data) == expectedSum)
                            val expectedBytes = Ref.transformBytes(data)
                            require(com.example.aot.ow.transformBytes(data).contentEquals(expectedBytes))
                            require(com.example.aot.or.transformBytes(data).contentEquals(expectedBytes))
                        }
                        for (text in textCases) {
                            val expectedText = Ref.uppercaseAscii(text)
                            require(com.example.aot.ow.uppercaseAscii(text) == expectedText)
                            require(com.example.aot.or.uppercaseAscii(text) == expectedText)
                        }

                        // Verify bump scratch resets across repeated 64 KiB calls so 2 pages never grow.
                        val stressBytes = Random(99).nextBytes(65536)
                        val stressSum = Ref.checksumBytes(stressBytes)
                        val stressXform = Ref.transformBytes(stressBytes)
                        val stressText = textCases.last()
                        val stressUpper = Ref.uppercaseAscii(stressText)
                        repeat(100) {
                            require(com.example.aot.ow.checksumBytes(stressBytes) == stressSum)
                            require(com.example.aot.ow.transformBytes(stressBytes).contentEquals(stressXform))
                            require(com.example.aot.ow.uppercaseAscii(stressText) == stressUpper)
                        }
                        require(watMemoryPages(watSession) == 2) {
                            "WAT linear memory grew to ${'$'}{watMemoryPages(watSession)} pages; scratch reset failed"
                        }

                        // Also verify cabi_realloc memory.grow works when payload exceeds initial 2 pages.
                        val large = Random(131072).nextBytes(131072)
                        require(com.example.aot.ow.checksumBytes(large) == Ref.checksumBytes(large))
                        require(com.example.aot.ow.transformBytes(large).contentEquals(Ref.transformBytes(large)))
                        require(com.example.aot.or.checksumBytes(large) == Ref.checksumBytes(large))
                        require(com.example.aot.or.transformBytes(large).contentEquals(Ref.transformBytes(large)))
                        require(watMemoryPages(watSession) > 2)
                    }
                    }
                }
                return "ok"
            }
            """.trimIndent(),
        )

        val compiledOut = dir.resolve("compiled-harness")
        Files.createDirectories(compiledOut)
        val outputs = listOf(wat, rust)
        val ktFiles = outputs.flatMap { out ->
            Files.walk(out.kotlinDir).use { stream -> stream.filter { it.name.endsWith(".kt") }.toList() }
        } + listOf(harness)
        val classpath = (listOf(System.getProperty("java.class.path")) + outputs.map { it.classesDir.toString() })
            .joinToString(File.pathSeparator)
        val exit = K2JVMCompiler().exec(
            System.err,
            "-jvm-target", "17",
            "-no-stdlib",
            "-classpath", classpath,
            "-d", compiledOut.toString(),
            *ktFiles.map { it.toString() }.toTypedArray(),
        )
        assertEquals(ExitCode.OK, exit, "Kotlin compilation failed")

        val urls = (listOf(compiledOut) + outputs.flatMap { listOf(it.classesDir, it.resourcesDir) })
            .map { it.toUri().toURL() }
            .toTypedArray()
        val result = URLClassLoader(urls, javaClass.classLoader).use { loader ->
            loader.loadClass("harness.OverheadParityHarnessKt").getDeclaredMethod("run").invoke(null) as String
        }
        assertEquals("ok", result)
    }
}
