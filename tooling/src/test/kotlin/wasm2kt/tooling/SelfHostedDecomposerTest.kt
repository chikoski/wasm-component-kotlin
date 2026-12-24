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
}
