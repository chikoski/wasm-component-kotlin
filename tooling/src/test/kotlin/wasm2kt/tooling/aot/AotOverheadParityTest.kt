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
        val rustStack64kWasmopt = AotComponentBuild.run(fixtures.resolve("overhead-rust-stack64k-wasmopt.wasm"), "overhead-rust-stack64k-wasmopt", "com.example.aot.orsw", dir.resolve("orsw"))
        val rustStack64kWasmoptOz = AotComponentBuild.run(fixtures.resolve("overhead-rust-stack64k-wasmopt-oz.wasm"), "overhead-rust-stack64k-wasmopt-oz", "com.example.aot.orswz", dir.resolve("orswz"))
        val rustStack64kWasmoptO3 = AotComponentBuild.run(fixtures.resolve("overhead-rust-stack64k-wasmopt-o3.wasm"), "overhead-rust-stack64k-wasmopt-o3", "com.example.aot.orsw3", dir.resolve("orsw3"))
        val rustTalc = AotComponentBuild.run(fixtures.resolve("overhead-rust-talc.wasm"), "overhead-rust-talc", "com.example.aot.ort", dir.resolve("ort"))
        val rustTalcWasmopt = AotComponentBuild.run(fixtures.resolve("overhead-rust-talc-wasmopt.wasm"), "overhead-rust-talc-wasmopt", "com.example.aot.ortw", dir.resolve("ortw"))
        val rustTalcWasmoptO3 = AotComponentBuild.run(fixtures.resolve("overhead-rust-talc-wasmopt-o3.wasm"), "overhead-rust-talc-wasmopt-o3", "com.example.aot.ortw3", dir.resolve("ortw3"))
        val rustLolalloc = AotComponentBuild.run(fixtures.resolve("overhead-rust-lolalloc.wasm"), "overhead-rust-lolalloc", "com.example.aot.orl", dir.resolve("orl"))
        val rustLolallocWasmopt = AotComponentBuild.run(fixtures.resolve("overhead-rust-lolalloc-wasmopt.wasm"), "overhead-rust-lolalloc-wasmopt", "com.example.aot.orlw", dir.resolve("orlw"))
        val rustLolallocWasmoptOz = AotComponentBuild.run(fixtures.resolve("overhead-rust-lolalloc-wasmopt-oz.wasm"), "overhead-rust-lolalloc-wasmopt-oz", "com.example.aot.orlwz", dir.resolve("orlwz"))
        val rustBump = AotComponentBuild.run(fixtures.resolve("overhead-rust-bump.wasm"), "overhead-rust-bump", "com.example.aot.orb", dir.resolve("orb"))
        val rustBumpWasmopt = AotComponentBuild.run(fixtures.resolve("overhead-rust-bump-wasmopt.wasm"), "overhead-rust-bump-wasmopt", "com.example.aot.orbw", dir.resolve("orbw"))

        val harness = dir.resolve("OverheadParityHarness.kt")
        Files.writeString(
            harness,
            """
            package harness

            import com.example.aot.ow.OverheadWatComponent
            import com.example.aot.or.OverheadRustComponent
            import com.example.aot.ors.OverheadRustStack64kComponent
            import com.example.aot.orsw.OverheadRustStack64kWasmoptComponent
            import com.example.aot.orswz.OverheadRustStack64kWasmoptOzComponent
            import com.example.aot.orsw3.OverheadRustStack64kWasmoptO3Component
            import com.example.aot.ort.OverheadRustTalcComponent
            import com.example.aot.ortw.OverheadRustTalcWasmoptComponent
            import com.example.aot.ortw3.OverheadRustTalcWasmoptO3Component
            import com.example.aot.orl.OverheadRustLolallocComponent
            import com.example.aot.orlw.OverheadRustLolallocWasmoptComponent
            import com.example.aot.orlwz.OverheadRustLolallocWasmoptOzComponent
            import com.example.aot.orb.OverheadRustBumpComponent
            import com.example.aot.orbw.OverheadRustBumpWasmoptComponent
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
                val orswSession = com.example.aot.orsw.openSession(OverheadRustStack64kWasmoptComponent)
                val orswzSession = com.example.aot.orswz.openSession(OverheadRustStack64kWasmoptOzComponent)
                val orsw3Session = com.example.aot.orsw3.openSession(OverheadRustStack64kWasmoptO3Component)
                val ortSession = com.example.aot.ort.openSession(OverheadRustTalcComponent)
                val ortwSession = com.example.aot.ortw.openSession(OverheadRustTalcWasmoptComponent)
                val ortw3Session = com.example.aot.ortw3.openSession(OverheadRustTalcWasmoptO3Component)
                val orlSession = com.example.aot.orl.openSession(OverheadRustLolallocComponent)
                val orlwSession = com.example.aot.orlw.openSession(OverheadRustLolallocWasmoptComponent)
                val orlwzSession = com.example.aot.orlwz.openSession(OverheadRustLolallocWasmoptOzComponent)
                val orbSession = com.example.aot.orb.openSession(OverheadRustBumpComponent)
                val orbwSession = com.example.aot.orbw.openSession(OverheadRustBumpWasmoptComponent)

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
                    Triple(
                        TargetOps(
                            "overhead-rust-stack64k-wasmopt",
                            orswSession,
                            { a, b -> context(orswSession) { com.example.aot.orsw.add(a, b) } },
                            { s, n -> context(orswSession) { com.example.aot.orsw.lcgSum(s, n) } },
                            { d -> context(orswSession) { com.example.aot.orsw.checksumBytes(d) } },
                            { d -> context(orswSession) { com.example.aot.orsw.transformBytes(d) } },
                            { s -> context(orswSession) { com.example.aot.orsw.uppercaseAscii(s) } },
                        ),
                        2,
                        null,
                    ),
                    Triple(
                        TargetOps(
                            "overhead-rust-stack64k-wasmopt-oz",
                            orswzSession,
                            { a, b -> context(orswzSession) { com.example.aot.orswz.add(a, b) } },
                            { s, n -> context(orswzSession) { com.example.aot.orswz.lcgSum(s, n) } },
                            { d -> context(orswzSession) { com.example.aot.orswz.checksumBytes(d) } },
                            { d -> context(orswzSession) { com.example.aot.orswz.transformBytes(d) } },
                            { s -> context(orswzSession) { com.example.aot.orswz.uppercaseAscii(s) } },
                        ),
                        2,
                        null,
                    ),
                    Triple(
                        TargetOps(
                            "overhead-rust-stack64k-wasmopt-o3",
                            orsw3Session,
                            { a, b -> context(orsw3Session) { com.example.aot.orsw3.add(a, b) } },
                            { s, n -> context(orsw3Session) { com.example.aot.orsw3.lcgSum(s, n) } },
                            { d -> context(orsw3Session) { com.example.aot.orsw3.checksumBytes(d) } },
                            { d -> context(orsw3Session) { com.example.aot.orsw3.transformBytes(d) } },
                            { s -> context(orsw3Session) { com.example.aot.orsw3.uppercaseAscii(s) } },
                        ),
                        2,
                        null,
                    ),
                    Triple(
                        TargetOps(
                            "overhead-rust-talc-wasmopt",
                            ortwSession,
                            { a, b -> context(ortwSession) { com.example.aot.ortw.add(a, b) } },
                            { s, n -> context(ortwSession) { com.example.aot.ortw.lcgSum(s, n) } },
                            { d -> context(ortwSession) { com.example.aot.ortw.checksumBytes(d) } },
                            { d -> context(ortwSession) { com.example.aot.ortw.transformBytes(d) } },
                            { s -> context(ortwSession) { com.example.aot.ortw.uppercaseAscii(s) } },
                        ),
                        2,
                        null,
                    ),
                    Triple(
                        TargetOps(
                            "overhead-rust-talc-wasmopt-o3",
                            ortw3Session,
                            { a, b -> context(ortw3Session) { com.example.aot.ortw3.add(a, b) } },
                            { s, n -> context(ortw3Session) { com.example.aot.ortw3.lcgSum(s, n) } },
                            { d -> context(ortw3Session) { com.example.aot.ortw3.checksumBytes(d) } },
                            { d -> context(ortw3Session) { com.example.aot.ortw3.transformBytes(d) } },
                            { s -> context(ortw3Session) { com.example.aot.ortw3.uppercaseAscii(s) } },
                        ),
                        2,
                        null,
                    ),
                    Triple(
                        TargetOps(
                            "overhead-rust-lolalloc-wasmopt",
                            orlwSession,
                            { a, b -> context(orlwSession) { com.example.aot.orlw.add(a, b) } },
                            { s, n -> context(orlwSession) { com.example.aot.orlw.lcgSum(s, n) } },
                            { d -> context(orlwSession) { com.example.aot.orlw.checksumBytes(d) } },
                            { d -> context(orlwSession) { com.example.aot.orlw.transformBytes(d) } },
                            { s -> context(orlwSession) { com.example.aot.orlw.uppercaseAscii(s) } },
                        ),
                        2,
                        null,
                    ),
                    Triple(
                        TargetOps(
                            "overhead-rust-lolalloc-wasmopt-oz",
                            orlwzSession,
                            { a, b -> context(orlwzSession) { com.example.aot.orlwz.add(a, b) } },
                            { s, n -> context(orlwzSession) { com.example.aot.orlwz.lcgSum(s, n) } },
                            { d -> context(orlwzSession) { com.example.aot.orlwz.checksumBytes(d) } },
                            { d -> context(orlwzSession) { com.example.aot.orlwz.transformBytes(d) } },
                            { s -> context(orlwzSession) { com.example.aot.orlwz.uppercaseAscii(s) } },
                        ),
                        2,
                        null,
                    ),
                    Triple(
                        TargetOps(
                            "overhead-rust-bump-wasmopt",
                            orbwSession,
                            { a, b -> context(orbwSession) { com.example.aot.orbw.add(a, b) } },
                            { s, n -> context(orbwSession) { com.example.aot.orbw.lcgSum(s, n) } },
                            { d -> context(orbwSession) { com.example.aot.orbw.checksumBytes(d) } },
                            { d -> context(orbwSession) { com.example.aot.orbw.transformBytes(d) } },
                            { s -> context(orbwSession) { com.example.aot.orbw.uppercaseAscii(s) } },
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
        val outputs = listOf(
            wat,
            rust,
            rustStack64k,
            rustStack64kWasmopt,
            rustStack64kWasmoptOz,
            rustStack64kWasmoptO3,
            rustTalc,
            rustTalcWasmopt,
            rustTalcWasmoptO3,
            rustLolalloc,
            rustLolallocWasmopt,
            rustLolallocWasmoptOz,
            rustBump,
            rustBumpWasmopt,
        )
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
