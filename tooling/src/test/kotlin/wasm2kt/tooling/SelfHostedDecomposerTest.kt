package wasm2kt.tooling

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Verifies the self-hosted AOT `Decomposer` (zero WASI imports, no `@Synchronized`, no temp dirs):
 * concurrent execution safety, in-memory `.wit` / `deps/` parsing, `SourceMap` span error
 * diagnostics, and `witJsonFromPath` dispatch.
 */
class SelfHostedDecomposerTest {
    private val fixtures: Path = Paths.get(System.getProperty("wasm2kt.fixtures"))

    @Test
    fun `concurrent decompose calls succeed without synchronization and remain deterministic`(@TempDir dir: Path) {
        val inputs = listOf("heavy.wasm", "wasi-03.wasm")
        val expected = inputs.associateWith { name ->
            val out = dir.resolve("expected-$name")
            Decomposer.decompose(fixtures.resolve(name), out)
            Triple(
                Files.readString(out.resolve("plan.json")),
                Files.readString(out.resolve("wit.json")),
                Files.readAllBytes(out.resolve("core0.wasm")),
            )
        }

        val pool = Executors.newFixedThreadPool(4)
        try {
            val futures = (0 until 8).map { i ->
                val name = inputs[i % inputs.size]
                pool.submit<Pair<String, Triple<String, String, ByteArray>>> {
                    val out = dir.resolve("run-$i-$name")
                    Decomposer.decompose(fixtures.resolve(name), out)
                    name to Triple(
                        Files.readString(out.resolve("plan.json")),
                        Files.readString(out.resolve("wit.json")),
                        Files.readAllBytes(out.resolve("core0.wasm")),
                    )
                }
            }
            for (future in futures) {
                val (name, actual) = future.get(60, TimeUnit.SECONDS)
                val (expPlan, expWit, expCore0) = expected.getValue(name)
                assertEquals(expPlan, actual.first, "$name plan.json mismatch under concurrency")
                assertEquals(expWit, actual.second, "$name wit.json mismatch under concurrency")
                assertTrue(expCore0.contentEquals(actual.third), "$name core0.wasm mismatch under concurrency")
            }
        } finally {
            pool.shutdown()
            pool.awaitTermination(10, TimeUnit.SECONDS)
        }
    }

    @Test
    fun `parseWitFile and parseWitDir parse single files and non-recursive deps without wasm-tools`(@TempDir dir: Path) {
        val singleWit = dir.resolve("single.wit")
        Files.writeString(
            singleWit,
            """
            package test:selfhost@0.1.0;
            interface echo {
                say: func(msg: string) -> string;
            }
            world app {
                export echo;
            }
            """.trimIndent(),
        )
        val singleJson = Decomposer.parseWitFile(singleWit)
        assertTrue(singleJson.contains("\"test:selfhost@0.1.0\""), singleJson)
        assertEquals(singleJson, Decomposer.witJsonFromPath(singleWit))

        val pkgDir = dir.resolve("pkg")
        Files.createDirectories(pkgDir.resolve("deps/dirdep/deps"))
        Files.createDirectories(pkgDir.resolve("ignored-sub"))
        Files.writeString(
            pkgDir.resolve("root.wit"),
            """
            package test:root@0.1.0;
            world root {
                import test:dirdep/types@0.1.0;
                import test:filedep/ops@0.1.0;
            }
            """.trimIndent(),
        )
        Files.writeString(pkgDir.resolve("README.md"), "ignored")
        Files.writeString(pkgDir.resolve("ignored-sub/sub.wit"), "package test:sub; interface x {}")
        Files.writeString(
            pkgDir.resolve("deps/dirdep/types.wit"),
            "package test:dirdep@0.1.0;\ninterface types { type id = u32; }\n",
        )
        Files.writeString(
            pkgDir.resolve("deps/dirdep/deps/nested.wit"),
            "package test:nested; interface bad {}",
        )
        Files.writeString(
            pkgDir.resolve("deps/filedep.wit"),
            "package test:filedep@0.1.0;\ninterface ops { inc: func(x: u32) -> u32; }\n",
        )
        Files.writeString(pkgDir.resolve("deps/.DS_Store"), "ignored")

        val dirJson = Decomposer.witJsonFromPath(pkgDir)
        assertTrue(dirJson.contains("\"test:root@0.1.0\""), dirJson)
        assertTrue(dirJson.contains("\"test:dirdep@0.1.0\""), dirJson)
        assertTrue(dirJson.contains("\"test:filedep@0.1.0\""), dirJson)
        assertFalse(dirJson.contains("\"test:nested\""), "nested deps/ must be ignored: $dirJson")
        assertFalse(dirJson.contains("\"test:sub\""), "top-level non-deps/ subdir must be ignored: $dirJson")
    }

    @Test
    fun `parseWitFile reports source span diagnostics on syntax error`(@TempDir dir: Path) {
        val broken = dir.resolve("broken.wit")
        Files.writeString(broken, "package test:bad;\ninterface i {\n  bad: func(x: );\n}\n")
        val ex = assertFailsWith<IllegalStateException> {
            Decomposer.parseWitFile(broken)
        }
        val msg = ex.message.orEmpty()
        assertTrue(msg.contains("broken.wit:3:"), "Expected file:line location in: $msg")
        assertTrue(msg.contains("^"), "Expected caret highlight in: $msg")
    }

    @Test
    fun `witJsonFromPath extracts WIT JSON from a wasm component`() {
        val json = Decomposer.witJsonFromPath(fixtures.resolve("arithmetic.wasm"))
        assertTrue(json.contains("\"worlds\""), json)
    }

    @Test
    @OptIn(wasm2kt.runtime.canonical.InternalWasm2KtApi::class)
    fun `self-hosted decomposer accepts components using extended constant expressions`(@TempDir dir: Path) {
        fun uleb(value: Int): ByteArray {
            val out = ArrayList<Byte>()
            var n = value
            do {
                var b = n and 0x7F
                n = n ushr 7
                if (n != 0) b = b or 0x80
                out += b.toByte()
            } while (n != 0)
            return out.toByteArray()
        }

        fun section(id: Int, payload: ByteArray): ByteArray =
            byteArrayOf(id.toByte()) + uleb(payload.size) + payload

        // Core module using extended-const in global, active elem offset, and active data offset.
        val coreMod = byteArrayOf(0x00, 0x61, 0x73, 0x6D, 0x01, 0x00, 0x00, 0x00) +
            section(1, byteArrayOf(0x01, 0x60, 0x00, 0x01, 0x7F)) + // type 0: () -> i32
            section(3, byteArrayOf(0x01, 0x00)) + // func 0: type 0
            section(4, byteArrayOf(0x01, 0x70, 0x00, 0x08)) + // table 0: funcref min=8
            section(5, byteArrayOf(0x01, 0x00, 0x01)) + // memory 0: min=1
            section(
                6,
                byteArrayOf(
                    0x02,
                    // g0: const i32 = (10 + 5) * 2 - 4 = 26
                    0x7F, 0x00, 0x41, 0x0A, 0x41, 0x05, 0x6A, 0x41, 0x02, 0x6C, 0x41, 0x04, 0x6B, 0x0B,
                    // g1: const i64 = (20 - 6) * 3 + 1 = 43
                    0x7E, 0x00, 0x42, 0x14, 0x42, 0x06, 0x7D, 0x42, 0x03, 0x7E, 0x42, 0x01, 0x7C, 0x0B,
                ),
            ) +
            section(
                7,
                byteArrayOf(
                    0x02,
                    0x03, 'g'.code.toByte(), 'e'.code.toByte(), 't'.code.toByte(), 0x00, 0x00,
                    0x03, 'm'.code.toByte(), 'e'.code.toByte(), 'm'.code.toByte(), 0x02, 0x00,
                ),
            ) +
            section(9, byteArrayOf(0x01, 0x00, 0x41, 0x01, 0x41, 0x02, 0x6A, 0x0B, 0x01, 0x00)) +
            section(10, byteArrayOf(0x01, 0x04, 0x00, 0x23, 0x00, 0x0B)) +
            section(11, byteArrayOf(0x01, 0x00, 0x41, 0x04, 0x41, 0x04, 0x6C, 0x0B, 0x02, 'o'.code.toByte(), 'k'.code.toByte()))

        val component = byteArrayOf(0x00, 0x61, 0x73, 0x6D, 0x0D, 0x00, 0x01, 0x00) +
            section(1, coreMod)

        val compFile = dir.resolve("ext-const.wasm")
        val outDir = dir.resolve("decomposed")
        Files.write(compFile, component)
        Decomposer.decompose(compFile, outDir)

        val core0 = outDir.resolve("core0.wasm")
        assertTrue(Files.isRegularFile(core0), "Expected core0.wasm from self-hosted decomposer")
        val ir = wasm2kt.tooling.ir.CoreWasmParser.parse(Files.readAllBytes(core0), moduleIndex = 0)
        val compiled = wasm2kt.tooling.aot.AotCoreCompiler.compile(ir, "wasm2kt.test.selfhost.extconst", "Core0")
        wasm2kt.tooling.aot.AotCoreCompiler.verifyAll(compiled)

        val loader = object : ClassLoader(wasm2kt.tooling.aot.AotCoreCompiler::class.java.classLoader) {
            override fun findClass(name: String): Class<*> {
                val bytes = compiled.classes[name.replace('.', '/')] ?: throw ClassNotFoundException(name)
                return defineClass(name, bytes, 0, bytes.size)
            }

            override fun getResourceAsStream(name: String): java.io.InputStream? {
                val resPath = compiled.dataResourcePath
                val resBytes = compiled.dataResourceBytes
                if (resPath != null && resBytes != null && name.removePrefix("/") == resPath) {
                    return resBytes.inputStream()
                }
                return super.getResourceAsStream(name)
            }
        }
        val instClass = loader.loadClass(compiled.instanceBinaryName)
        val inst = instClass.getDeclaredConstructor().newInstance()
        val getExp = compiled.exports.filterIsInstance<wasm2kt.tooling.aot.CompiledExport.Function>().single { it.name == "get" }
        val ownerClass = loader.loadClass(getExp.target.ownerInternalName.replace('/', '.'))
        val getMethod = ownerClass.getMethod(getExp.target.methodName, instClass)
        assertEquals(26, getMethod.invoke(null, inst))
        val memExp = compiled.exports.filterIsInstance<wasm2kt.tooling.aot.CompiledExport.Memory>().single { it.name == "mem" }
        val mem = instClass.getField(memExp.fieldName).get(inst) as wasm2kt.runtime.aot.LinearMemory
        assertEquals("ok", mem.readBytes(16, 2).decodeToString())
    }
}
