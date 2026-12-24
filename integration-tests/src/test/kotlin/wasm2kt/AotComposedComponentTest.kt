@file:OptIn(InternalWasm2KtApi::class)

package wasm2kt

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive
import org.jetbrains.kotlin.cli.common.ExitCode
import org.jetbrains.kotlin.cli.jvm.K2JVMCompiler
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import wasm2kt.runtime.ComponentBackendFactory
import wasm2kt.runtime.ComponentTrapException
import wasm2kt.runtime.WitWriter
import wasm2kt.runtime.canonical.InternalWasm2KtApi
import wasm2kt.testing.JsonBackend
import wasm2kt.tooling.ComponentCodegen
import wasm2kt.tooling.aot.AotComponentCodegen
import wasm2kt.tooling.aot.AotComponentCompiler
import java.io.File
import java.net.URLClassLoader
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Composed-component tests on the AOT backend (#47), ported from `runtime-chicory`'s
 * `ComposedComponentTest`: multi-memory string/list transcoding, invalid string traps, and
 * cross-module shared-table `call_indirect` with differing type indices.
 */
class AotComposedComponentTest {
    private fun open(): JsonBackend = AotTestComponents.openJson("composed-str")

    private fun JsonBackend.call(name: String, vararg args: JsonElement): JsonElement = invoke(name, JsonArray(args.toList()))

    private val encodings = listOf("utf8", "utf16", "compact")

    private val samples = listOf(
        "", "a", "hello", "é ü ÿ", "日本語", "🎌", "a🎌é日",
        "x".repeat(5000), ("éa" + "日🎌").repeat(700), "é".repeat(3000) + "日",
    )

    private fun wasmName(s: String): List<Int> = listOf(s.length) + s.encodeToByteArray().map { it.toInt() and 0xFF }

    private fun wasmModule(vararg sections: Pair<Int, List<Int>>): ByteArray {
        val out = ArrayList<Byte>()
        out += listOf(0x00, 0x61, 0x73, 0x6D, 0x01, 0x00, 0x00, 0x00).map { it.toByte() }
        fun pushU32(v: Int) {
            var x = v
            do {
                var b = x and 0x7F
                x = x ushr 7
                if (x != 0) b = b or 0x80
                out.add(b.toByte())
            } while (x != 0)
        }
        for ((id, body) in sections) {
            out.add(id.toByte())
            pushU32(body.size)
            for (b in body) out.add(b.toByte())
        }
        return out.toByteArray()
    }

    @Test
    fun `strings cross between children with every pair of encodings`() {
        open().use { c ->
            for (caller in encodings) for (callee in encodings) for (s in samples) {
                val echoed = c.call("echo-$caller-$callee", JsonPrimitive(s)).jsonPrimitive.content
                assertEquals(s, echoed, "echo-$caller-$callee changed a string of ${s.length} chars")
            }
        }
    }

    @Test
    fun `lists are copied between the children's memories`() {
        open().use { c ->
            val items = (0 until 1000).map { JsonPrimitive(it * 7) }
            assertEquals((0 until 1000).sumOf { it * 7 }, c.call("sum", JsonArray(items)).jsonPrimitive.int)
            assertEquals(items.map { it.int }, c.call("echo-list", JsonArray(items)).jsonArray.map { it.jsonPrimitive.int })
            assertEquals(0, c.call("sum", JsonArray(emptyList())).jsonPrimitive.int)
        }
    }

    @Test
    fun `an invalid string from the callee traps and poisons the instance`() {
        for (bad in listOf("utf8", "utf16")) for (caller in encodings) {
            open().use { c ->
                val e = assertThrows<ComponentTrapException>("bad-$bad-via-$caller") { c.call("bad-$bad-via-$caller") }
                assertTrue("invalid $bad encoding" in e.message!!, "bad-$bad-via-$caller: ${e.message}")
                assertThrows<ComponentTrapException> { c.call("echo-utf8-utf8", JsonPrimitive("x")) }
            }
        }
    }

    @Test
    fun `shared table resolves cross-module call_indirect with differing type indices`(@TempDir tempDir: Path) {
        val m0Bytes = wasmModule(
            1 to listOf(
                3,
                0x60, 0x00, 0x00, // 0: () -> ()
                0x60, 0x01, 0x7F, 0x01, 0x7F, // 1: (i32) -> i32
                0x60, 0x01, 0x7E, 0x01, 0x7F, // 2: (i64) -> i32
            ),
            3 to listOf(2, 1, 2),
            4 to listOf(1, 0x70, 0x00, 2),
            7 to listOf(1) + wasmName("tbl") + listOf(0x01, 0),
            9 to listOf(1, 0x00, 0x41, 0x00, 0x0B, 2, 0, 1),
            10 to listOf(
                2,
                7, 0, 0x20, 0x00, 0x41, 0x0A, 0x6A, 0x0B,
                4, 0, 0x41, 0x32, 0x0B,
            ),
        )
        val m1Bytes = wasmModule(
            2 to listOf(1) + wasmName("m0") + wasmName("tbl") + listOf(0x01, 0x70, 0x00, 2),
            7 to listOf(1) + wasmName("tbl2") + listOf(0x01, 0),
        )
        val m2Bytes = wasmModule(
            1 to listOf(
                2,
                0x60, 0x01, 0x7F, 0x01, 0x7F, // 0: (i32) -> i32
                0x60, 0x02, 0x7F, 0x7F, 0x01, 0x7F, // 1: (i32, i32) -> i32
            ),
            2 to listOf(1) + wasmName("m1") + wasmName("tbl2") + listOf(0x01, 0x70, 0x00, 2),
            3 to listOf(3, 0, 1, 0),
            7 to listOf(3) +
                wasmName("call") + listOf(0x00, 0) +
                wasmName("call_mismatch") + listOf(0x00, 1) +
                wasmName("call_unmatched") + listOf(0x00, 2),
            10 to listOf(
                3,
                9, 0, 0x20, 0x00, 0x41, 0x00, 0x11, 0x00, 0x00, 0x0B,
                11, 0, 0x20, 0x00, 0x20, 0x01, 0x41, 0x00, 0x11, 0x01, 0x00, 0x0B,
                9, 0, 0x20, 0x00, 0x41, 0x01, 0x11, 0x00, 0x00, 0x0B,
            ),
        )

        val decomposed = Files.createDirectories(tempDir.resolve("decomposed"))
        Files.write(decomposed.resolve("m0.wasm"), m0Bytes)
        Files.write(decomposed.resolve("m1.wasm"), m1Bytes)
        Files.write(decomposed.resolve("m2.wasm"), m2Bytes)
        Files.writeString(
            decomposed.resolve("plan.json"),
            """
            {
              "version": ${wasm2kt.runtime.canonical.PlanSchema.SUPPORTED_VERSION},
              "modules": [
                {"index": 0, "file": "m0.wasm", "imports": []},
                {"index": 1, "file": "m1.wasm", "imports": [{"module": "m0", "name": "tbl", "kind": "table"}]},
                {"index": 2, "file": "m2.wasm", "imports": [{"module": "m1", "name": "tbl2", "kind": "table"}]}
              ],
              "initializers": [
                {"op": "instantiate", "instance": 0, "module": 0, "args": []},
                {"op": "instantiate", "instance": 1, "module": 1, "args": [{"module": "m0", "name": "tbl", "def": {"kind": "export", "instance": 0, "name": "tbl"}}]},
                {"op": "instantiate", "instance": 2, "module": 2, "args": [{"module": "m1", "name": "tbl2", "def": {"kind": "export", "instance": 1, "name": "tbl2"}}]}
              ],
              "trampolines": [],
              "options": [
                {"index": 0, "stringEncoding": "utf8", "memory": null, "realloc": null, "postReturn": null, "async": false, "instance": 2}
              ],
              "imports": [],
              "resourceTables": [],
              "streamTables": [],
              "futureTables": [],
              "errorContextTables": [],
              "exports": [
                {"instance": null, "name": "call", "func": {"kind": "export", "instance": 2, "name": "call"}, "options": 0, "type": {"params": [{"name": "x", "type": {"k": "s32"}}], "results": [{"k": "s32"}]}},
                {"instance": null, "name": "call-mismatch", "func": {"kind": "export", "instance": 2, "name": "call_mismatch"}, "options": 0, "type": {"params": [{"name": "x", "type": {"k": "s32"}}, {"name": "y", "type": {"k": "s32"}}], "results": [{"k": "s32"}]}},
                {"instance": null, "name": "call-unmatched", "func": {"kind": "export", "instance": 2, "name": "call_unmatched"}, "options": 0, "type": {"params": [{"name": "x", "type": {"k": "s32"}}], "results": [{"k": "s32"}]}}
              ]
            }
            """.trimIndent(),
        )

        val classesDir = tempDir.resolve("classes")
        val resourcesDir = tempDir.resolve("resources")
        val kotlinDir = tempDir.resolve("kotlin")
        val compiledKtDir = tempDir.resolve("compiled-kotlin")
        val pkg = "wasm2kt.aot.test.sharedtable"
        val internalPkg = "$pkg.wasm2kt"
        val compiled = AotComponentCompiler.compile(decomposed, classesDir, resourcesDir, internalPkg)
        AotComponentCodegen.generateComponentOnly(kotlinDir, "shared-table", pkg, compiled, internalPkg)

        val sources = Files.walk(kotlinDir).use { s ->
            s.filter { Files.isRegularFile(it) && it.toString().endsWith(".kt") }.map { it.toString() }.toList()
        }
        Files.createDirectories(compiledKtDir)
        val cp = listOf(System.getProperty("java.class.path"), classesDir.toString()).joinToString(File.pathSeparator)
        val exit = K2JVMCompiler().exec(
            System.err,
            "-Xcontext-parameters", "-jvm-target", "17", "-no-stdlib",
            "-classpath", cp, "-d", compiledKtDir.toString(),
            *sources.toTypedArray(),
        )
        assertEquals(ExitCode.OK, exit, "Generated shared-table AOT component must compile")

        val urls = arrayOf(compiledKtDir.toUri().toURL(), classesDir.toUri().toURL(), resourcesDir.toUri().toURL())
        URLClassLoader(urls, javaClass.classLoader).use { loader ->
            val factory = loader.loadClass("$pkg.${ComponentCodegen.componentObjectName("shared-table")}")
                .getField("INSTANCE").get(null) as ComponentBackendFactory

            factory.instantiate(null).use { component ->
                assertEquals(42, component.invoke(component.resolve("call"), WitWriter().apply { int(32) }.toReader()).int())
            }
            factory.instantiate(null).use { component ->
                val mismatch = assertThrows<ComponentTrapException> {
                    component.invoke(component.resolve("call-mismatch"), WitWriter().apply { int(1); int(2) }.toReader())
                }
                assertTrue("indirect call type mismatch" in mismatch.message!!, mismatch.message)
            }
            factory.instantiate(null).use { component ->
                val unmatched = assertThrows<ComponentTrapException> {
                    component.invoke(component.resolve("call-unmatched"), WitWriter().apply { int(1) }.toReader())
                }
                assertTrue("indirect call type mismatch" in unmatched.message!!, unmatched.message)
            }
        }
    }
}
