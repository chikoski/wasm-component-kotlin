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
    fun `overhead-wat, overhead-rust, and optimized Rust variants compile, match Kotlin reference, and bound memory`(@TempDir dir: Path) {
        val wat = AotComponentBuild.run(fixtures.resolve("overhead-wat.wasm"), "overhead-wat", "com.example.aot.ow", dir.resolve("ow"))
        val rust = AotComponentBuild.run(fixtures.resolve("overhead-rust.wasm"), "overhead-rust", "com.example.aot.or", dir.resolve("or"))
        val rustStack64k = AotComponentBuild.run(fixtures.resolve("overhead-rust-stack64k.wasm"), "overhead-rust-stack64k", "com.example.aot.ors", dir.resolve("ors"))
        val rustTalc = AotComponentBuild.run(fixtures.resolve("overhead-rust-talc.wasm"), "overhead-rust-talc", "com.example.aot.ort", dir.resolve("ort"))
        val rustLolalloc = AotComponentBuild.run(fixtures.resolve("overhead-rust-lolalloc.wasm"), "overhead-rust-lolalloc", "com.example.aot.orl", dir.resolve("orl"))
        val rustBump = AotComponentBuild.run(fixtures.resolve("overhead-rust-bump.wasm"), "overhead-rust-bump", "com.example.aot.orb", dir.resolve("orb"))

        val harness = dir.resolve("OverheadParityHarness.kt")
        Files.writeString(
            harness,
            """
            package harness

            import com.example.aot.ow.OverheadWatComponent
            import com.example.aot.or.OverheadRustComponent
            import com.example.aot.ors.OverheadRustStack64kComponent
            import com.example.aot.ort.OverheadRustTalcComponent
            import com.example.aot.orl.OverheadRustLolallocComponent
            import com.example.aot.orb.OverheadRustBumpComponent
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
                error("Could not locate LinearMemory on ${'$'}{session.javaClass}")
            }

            private class TargetOps(
                val name: String,
                val session: AutoCloseable,
                val add: (Int, Int) -> Int,
                val lcgSum: (UInt, UInt) -> ULong,
                val checksumBytes: (ByteArray) -> UInt,
                val transformBytes: (ByteArray) -> ByteArray,
                val uppercaseAscii: (String) -> String,
            )

            private fun verifyTarget(
                t: TargetOps,
                addCases: List<Pair<Int, Int>>,
                lcgCases: List<Pair<UInt, UInt>>,
                byteCases: List<ByteArray>,
                textCases: List<String>,
                expectedInitPages: Int,
                requireExactStressPages: Int? = null,
            ) {
                t.session.use { session ->
                    require(linearMemoryPages(session) == expectedInitPages) {
                        "${'$'}{t.name}: expected initial ${'$'}expectedInitPages pages, got ${'$'}{linearMemoryPages(session)}"
                    }
                    for ((a, b) in addCases) {
                        require(t.add(a, b) == Ref.add(a, b)) { "${'$'}{t.name} add(${'$'}a, ${'$'}b)" }
                    }
                    for ((seed, n) in lcgCases) {
                        require(t.lcgSum(seed, n) == Ref.lcgSum(seed, n)) { "${'$'}{t.name} lcgSum(${'$'}seed, ${'$'}n)" }
                    }
                    for (data in byteCases) {
                        require(t.checksumBytes(data) == Ref.checksumBytes(data)) { "${'$'}{t.name} checksumBytes(${'$'}{data.size})" }
                        require(t.transformBytes(data).contentEquals(Ref.transformBytes(data))) { "${'$'}{t.name} transformBytes(${'$'}{data.size})" }
                    }
                    for (text in textCases) {
                        require(t.uppercaseAscii(text) == Ref.uppercaseAscii(text)) { "${'$'}{t.name} uppercaseAscii(${'$'}{text.length})" }
                    }

                    val stressBytes = Random(99).nextBytes(65536)
                    val stressSum = Ref.checksumBytes(stressBytes)
                    val stressXform = Ref.transformBytes(stressBytes)
                    val stressText = textCases.last()
                    val stressUpper = Ref.uppercaseAscii(stressText)
                    require(t.checksumBytes(stressBytes) == stressSum)
                    require(t.transformBytes(stressBytes).contentEquals(stressXform))
                    require(t.uppercaseAscii(stressText) == stressUpper)
                    val pagesAfterWarmStress = linearMemoryPages(session)
                    if (requireExactStressPages != null) {
                        require(pagesAfterWarmStress == requireExactStressPages) {
                            "${'$'}{t.name} linear memory grew to ${'$'}pagesAfterWarmStress pages (expected ${'$'}requireExactStressPages)"
                        }
                    }
                    repeat(100) {
                        require(t.checksumBytes(stressBytes) == stressSum)
                        require(t.transformBytes(stressBytes).contentEquals(stressXform))
                        require(t.uppercaseAscii(stressText) == stressUpper)
                    }
                    val pagesAfterStress = linearMemoryPages(session)
                    require(pagesAfterStress == pagesAfterWarmStress) {
                        "${'$'}{t.name} linear memory grew from ${'$'}pagesAfterWarmStress to ${'$'}pagesAfterStress pages across repeated 64 KiB calls"
                    }

                    val large = Random(131072).nextBytes(131072)
                    require(t.checksumBytes(large) == Ref.checksumBytes(large))
                    require(t.transformBytes(large).contentEquals(Ref.transformBytes(large)))
                    require(linearMemoryPages(session) > expectedInitPages)
                }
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

                val owSession = com.example.aot.ow.openSession(OverheadWatComponent)
                val orSession = com.example.aot.or.openSession(OverheadRustComponent)
                val orsSession = com.example.aot.ors.openSession(OverheadRustStack64kComponent)
                val ortSession = com.example.aot.ort.openSession(OverheadRustTalcComponent)
                val orlSession = com.example.aot.orl.openSession(OverheadRustLolallocComponent)
                val orbSession = com.example.aot.orb.openSession(OverheadRustBumpComponent)

                val targets = listOf(
                    Triple(
                        TargetOps(
                            "overhead-wat",
                            owSession,
                            { a, b -> context(owSession) { com.example.aot.ow.add(a, b) } },
                            { s, n -> context(owSession) { com.example.aot.ow.lcgSum(s, n) } },
                            { d -> context(owSession) { com.example.aot.ow.checksumBytes(d) } },
                            { d -> context(owSession) { com.example.aot.ow.transformBytes(d) } },
                            { s -> context(owSession) { com.example.aot.ow.uppercaseAscii(s) } },
                        ),
                        2,
                        2,
                    ),
                    Triple(
                        TargetOps(
                            "overhead-rust",
                            orSession,
                            { a, b -> context(orSession) { com.example.aot.or.add(a, b) } },
                            { s, n -> context(orSession) { com.example.aot.or.lcgSum(s, n) } },
                            { d -> context(orSession) { com.example.aot.or.checksumBytes(d) } },
                            { d -> context(orSession) { com.example.aot.or.transformBytes(d) } },
                            { s -> context(orSession) { com.example.aot.or.uppercaseAscii(s) } },
                        ),
                        17,
                        null,
                    ),
                    Triple(
                        TargetOps(
                            "overhead-rust-stack64k",
                            orsSession,
                            { a, b -> context(orsSession) { com.example.aot.ors.add(a, b) } },
                            { s, n -> context(orsSession) { com.example.aot.ors.lcgSum(s, n) } },
                            { d -> context(orsSession) { com.example.aot.ors.checksumBytes(d) } },
                            { d -> context(orsSession) { com.example.aot.ors.transformBytes(d) } },
                            { s -> context(orsSession) { com.example.aot.ors.uppercaseAscii(s) } },
                        ),
                        2,
                        null,
                    ),
                    Triple(
                        TargetOps(
                            "overhead-rust-talc",
                            ortSession,
                            { a, b -> context(ortSession) { com.example.aot.ort.add(a, b) } },
                            { s, n -> context(ortSession) { com.example.aot.ort.lcgSum(s, n) } },
                            { d -> context(ortSession) { com.example.aot.ort.checksumBytes(d) } },
                            { d -> context(ortSession) { com.example.aot.ort.transformBytes(d) } },
                            { s -> context(ortSession) { com.example.aot.ort.uppercaseAscii(s) } },
                        ),
                        2,
                        null,
                    ),
                    Triple(
                        TargetOps(
                            "overhead-rust-lolalloc",
                            orlSession,
                            { a, b -> context(orlSession) { com.example.aot.orl.add(a, b) } },
                            { s, n -> context(orlSession) { com.example.aot.orl.lcgSum(s, n) } },
                            { d -> context(orlSession) { com.example.aot.orl.checksumBytes(d) } },
                            { d -> context(orlSession) { com.example.aot.orl.transformBytes(d) } },
                            { s -> context(orlSession) { com.example.aot.orl.uppercaseAscii(s) } },
                        ),
                        2,
                        null,
                    ),
                    Triple(
                        TargetOps(
                            "overhead-rust-bump",
                            orbSession,
                            { a, b -> context(orbSession) { com.example.aot.orb.add(a, b) } },
                            { s, n -> context(orbSession) { com.example.aot.orb.lcgSum(s, n) } },
                            { d -> context(orbSession) { com.example.aot.orb.checksumBytes(d) } },
                            { d -> context(orbSession) { com.example.aot.orb.transformBytes(d) } },
                            { s -> context(orbSession) { com.example.aot.orb.uppercaseAscii(s) } },
                        ),
                        2,
                        3,
                    ),
                )

                for ((target, initPages, exactStressPages) in targets) {
                    verifyTarget(target, addCases, lcgCases, byteCases, textCases, initPages, exactStressPages)
                }
                return "ok"
            }
            """.trimIndent(),
        )

        val compiledOut = dir.resolve("compiled-harness")
        Files.createDirectories(compiledOut)
        val outputs = listOf(wat, rust, rustStack64k, rustTalc, rustLolalloc, rustBump)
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
