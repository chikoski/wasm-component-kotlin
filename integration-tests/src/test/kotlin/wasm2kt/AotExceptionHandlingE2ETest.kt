@file:OptIn(InternalWasm2KtApi::class)

package wasm2kt

import kotlinx.coroutines.runBlocking
import org.jetbrains.kotlin.cli.common.ExitCode
import org.jetbrains.kotlin.cli.jvm.K2JVMCompiler
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import wasm2kt.runtime.ComponentBackendFactory
import wasm2kt.runtime.ComponentTrapException
import wasm2kt.runtime.WitWriter
import wasm2kt.runtime.canonical.InternalWasm2KtApi
import wasm2kt.runtime.canonical.PlanSchema
import wasm2kt.tooling.aot.AotComponentBuild
import wasm2kt.tooling.aot.AotComponentCodegen
import wasm2kt.tooling.aot.AotComponentCompiler
import java.io.File
import java.net.URLClassLoader
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Component-level E2E tests for Core Wasm 3.0 exception handling (ADR-0031, #341):
 * - Cross-module tag linking (`kind: "tag"` in `plan.json`)
 * - Uncaught Core Wasm exceptions crossing sync Phase 1 (`AotComponentBackend`),
 *   sync Phase 2 (`DirectCanonicalAbi` direct wrapper), and async (`AsyncAbi`) boundaries
 *   trap with `ComponentTrapException("wasm trap: uncaught exception")` and poison the instance.
 */
class AotExceptionHandlingE2ETest {
    private fun uleb(v: Int): List<Int> {
        val out = ArrayList<Int>()
        var x = v
        do {
            var b = x and 0x7F
            x = x ushr 7
            if (x != 0) b = b or 0x80
            out.add(b)
        } while (x != 0)
        return out
    }

    private fun sleb(v: Int): List<Int> {
        val out = ArrayList<Int>()
        var x = v
        var more = true
        while (more) {
            var b = x and 0x7F
            x = x shr 7
            val signBit = (b and 0x40) != 0
            if ((x == 0 && !signBit) || (x == -1 && signBit)) {
                more = false
            } else {
                b = b or 0x80
            }
            out.add(b)
        }
        return out
    }

    private fun wasmName(s: String): List<Int> {
        val utf8 = s.encodeToByteArray()
        return uleb(utf8.size) + utf8.map { it.toInt() and 0xFF }
    }

    private fun wasmModule(vararg sections: Pair<Int, List<Int>>): ByteArray {
        val out = ArrayList<Byte>()
        out += listOf(0x00, 0x61, 0x73, 0x6D, 0x01, 0x00, 0x00, 0x00).map { it.toByte() }
        for ((id, body) in sections) {
            out.add(id.toByte())
            for (b in uleb(body.size)) out.add(b.toByte())
            for (b in body) out.add(b.toByte())
        }
        return out.toByteArray()
    }

    private fun compileComponent(
        tempDir: Path,
        componentName: String,
        pkg: String,
        decomposed: Path,
    ): Pair<URLClassLoader, ComponentBackendFactory> {
        val classesDir = tempDir.resolve("classes")
        val resourcesDir = tempDir.resolve("resources")
        val kotlinDir = tempDir.resolve("kotlin")
        val compiledKtDir = tempDir.resolve("compiled-kotlin")
        val internalPkg = "$pkg.wasm2kt"
        val compiled = AotComponentCompiler.compile(decomposed, classesDir, resourcesDir, internalPkg)
        AotComponentCodegen.generateComponentOnly(kotlinDir, componentName, pkg, compiled, internalPkg)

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
        assertEquals(ExitCode.OK, exit, "Generated AOT component '$componentName' must compile")

        val urls = arrayOf(compiledKtDir.toUri().toURL(), classesDir.toUri().toURL(), resourcesDir.toUri().toURL())
        val loader = URLClassLoader(urls, javaClass.classLoader)
        val factory = loader.loadClass("$pkg.${AotComponentCodegen.componentObjectName(componentName)}")
            .getField("INSTANCE").get(null) as ComponentBackendFactory
        return loader to factory
    }

    @Test
    fun `cross-module tag linking catches across modules and uncaught exception traps and poisons sync component`(@TempDir tempDir: Path) {
        // Module 0: defines tag e0 (param i32), exports "e0" and "throw_e0" (param i32)
        val m0 = wasmModule(
            1 to listOf(1, 0x60, 0x01, 0x7F, 0x00), // type 0: (i32) -> ()
            3 to listOf(1, 0), // func 0: type 0
            13 to listOf(1, 0x00, 0x00), // tag 0: attr=0, type 0
            7 to listOf(2) +
                wasmName("e0") + listOf(0x04, 0) +
                wasmName("throw_e0") + listOf(0x00, 0),
            10 to listOf(
                1,
                6, 0, 0x20, 0x00, 0x08, 0x00, 0x0B, // local.get 0; throw 0
            ),
        )

        // Module 1: imports tag ("m0", "e0") and func ("m0", "throw_e0")
        // Exports:
        // - "catch_cross": (i32) -> i32  (calls m0.throw_e0(x), catches e0, returns x + 100)
        // - "uncaught": (i32) -> i32     (calls m0.throw_e0(x) without catch -> escapes component)
        // - "ping": (i32) -> i32         (returns x + 1)
        val catchCrossBody = buildList {
            add(0) // 0 local groups
            // block $h (result i32)
            addAll(listOf(0x02, 0x7F))
            //   try_table (void) (catch tag=0 label=0)
            addAll(listOf(0x1F, 0x40, 0x01, 0x00, 0x00, 0x00))
            //     local.get 0; call 0 (imported throw_e0)
            addAll(listOf(0x20, 0x00, 0x10, 0x00))
            add(0x0B) // end try_table
            addAll(listOf(0x41, 0x00)) // fallback 0
            add(0x0B) // end block
            // i32.const 100; i32.add
            addAll(listOf(0x41) + sleb(100) + listOf(0x6A, 0x0B))
        }
        val uncaughtBody = listOf(0, 0x20, 0x00, 0x10, 0x00, 0x41, 0x00, 0x0B)
        val pingBody = listOf(0, 0x20, 0x00, 0x41, 0x01, 0x6A, 0x0B)

        val m1 = wasmModule(
            1 to listOf(
                2,
                0x60, 0x01, 0x7F, 0x00, // type 0: (i32) -> ()
                0x60, 0x01, 0x7F, 0x01, 0x7F, // type 1: (i32) -> i32
            ),
            2 to listOf(2) +
                wasmName("m0") + wasmName("e0") + listOf(0x04, 0x00, 0x00) +
                wasmName("m0") + wasmName("throw_e0") + listOf(0x00, 0x00),
            3 to listOf(3, 1, 1, 1), // defined funcs 1, 2, 3
            7 to listOf(3) +
                wasmName("catch_cross") + listOf(0x00, 1) +
                wasmName("uncaught") + listOf(0x00, 2) +
                wasmName("ping") + listOf(0x00, 3),
            10 to listOf(3) +
                uleb(catchCrossBody.size) + catchCrossBody +
                uleb(uncaughtBody.size) + uncaughtBody +
                uleb(pingBody.size) + pingBody,
        )

        val decomposed = Files.createDirectories(tempDir.resolve("decomposed"))
        Files.write(decomposed.resolve("m0.wasm"), m0)
        Files.write(decomposed.resolve("m1.wasm"), m1)
        Files.writeString(
            decomposed.resolve("plan.json"),
            """
            {
              "version": ${PlanSchema.SUPPORTED_VERSION},
              "modules": [
                {"index": 0, "file": "m0.wasm", "imports": []},
                {"index": 1, "file": "m1.wasm", "imports": [
                  {"module": "m0", "name": "e0", "kind": "tag"},
                  {"module": "m0", "name": "throw_e0", "kind": "func"}
                ]}
              ],
              "initializers": [
                {"op": "instantiate", "instance": 0, "module": 0, "args": []},
                {"op": "instantiate", "instance": 1, "module": 1, "args": [
                  {"module": "m0", "name": "e0", "def": {"kind": "export", "instance": 0, "name": "e0"}},
                  {"module": "m0", "name": "throw_e0", "def": {"kind": "export", "instance": 0, "name": "throw_e0"}}
                ]}
              ],
              "trampolines": [],
              "options": [
                {"index": 0, "stringEncoding": "utf8", "memory": null, "realloc": null, "postReturn": null, "async": false, "instance": 1}
              ],
              "imports": [],
              "resourceTables": [],
              "streamTables": [],
              "futureTables": [],
              "errorContextTables": [],
              "exports": [
                {"instance": null, "name": "catch-cross", "func": {"kind": "export", "instance": 1, "name": "catch_cross"}, "options": 0, "type": {"params": [{"name": "x", "type": {"k": "s32"}}], "results": [{"k": "s32"}]}},
                {"instance": null, "name": "uncaught", "func": {"kind": "export", "instance": 1, "name": "uncaught"}, "options": 0, "type": {"params": [{"name": "x", "type": {"k": "s32"}}], "results": [{"k": "s32"}]}},
                {"instance": null, "name": "ping", "func": {"kind": "export", "instance": 1, "name": "ping"}, "options": 0, "type": {"params": [{"name": "x", "type": {"k": "s32"}}], "results": [{"k": "s32"}]}}
              ]
            }
            """.trimIndent(),
        )

        val (loader, factory) = compileComponent(tempDir, "exn-sync", "wasm2kt.aot.test.exnsync", decomposed)
        loader.use {
            factory.instantiate(null).use { component ->
                // Caught cross-module exception succeeds and does not poison
                val caught = component.invoke(component.resolve("catch-cross"), WitWriter().apply { int(23) }.toReader()).int()
                assertEquals(123, caught)
                val ping1 = component.invoke(component.resolve("ping"), WitWriter().apply { int(41) }.toReader()).int()
                assertEquals(42, ping1)

                // Uncaught exception traps with "uncaught exception" and poisons the instance
                val trap = assertThrows<ComponentTrapException> {
                    component.invoke(component.resolve("uncaught"), WitWriter().apply { int(9) }.toReader())
                }
                assertTrue(trap.message!!.contains("uncaught exception"), "Unexpected trap message: ${trap.message}")

                // Subsequent calls on the poisoned instance must also trap
                val poisoned = assertThrows<ComponentTrapException> {
                    component.invoke(component.resolve("ping"), WitWriter().apply { int(1) }.toReader())
                }
                assertTrue(poisoned.message!!.contains("unusable after an earlier trap"), "Expected poisoned message, got: ${poisoned.message}")
            }
        }
    }

    @Test
    fun `uncaught exception in async component export traps and poisons instance`(@TempDir tempDir: Path) {
        // Module 0: imports task.return (i32) -> (), defines tag e0 (param i32)
        // Exports:
        // - "async_catch": (i32) -> ()   (throws e0(x), catches e0, calls task.return(x + 10))
        // - "async_throw": (i32) -> ()   (throws e0(x) uncaught across AsyncAbi boundary)
        // - "async_ping": (i32) -> ()    (calls task.return(x + 1))
        val asyncCatchBody = buildList {
            add(0)
            addAll(listOf(0x02, 0x7F)) // block $h (result i32)
            addAll(listOf(0x1F, 0x40, 0x01, 0x00, 0x00, 0x00)) // try_table (catch tag=0 label=0)
            addAll(listOf(0x20, 0x00, 0x08, 0x00)) // local.get 0; throw 0
            add(0x0B) // end try_table
            addAll(listOf(0x41, 0x00))
            add(0x0B) // end block
            addAll(listOf(0x41, 0x0A, 0x6A, 0x10, 0x00, 0x0B)) // i32.const 10; i32.add; call 0 (task.return); end
        }
        val asyncThrowBody = listOf(0, 0x20, 0x00, 0x08, 0x00, 0x0B) // local.get 0; throw 0
        val asyncPingBody = listOf(0, 0x20, 0x00, 0x41, 0x01, 0x6A, 0x10, 0x00, 0x0B) // local.get 0 + 1 -> task.return

        val m0 = wasmModule(
            1 to listOf(1, 0x60, 0x01, 0x7F, 0x00), // type 0: (i32) -> ()
            2 to listOf(1) + wasmName("") + wasmName("task.return") + listOf(0x00, 0x00),
            3 to listOf(3, 0, 0, 0), // defined funcs 1, 2, 3
            13 to listOf(1, 0x00, 0x00), // tag 0: (i32)
            7 to listOf(3) +
                wasmName("async_catch") + listOf(0x00, 1) +
                wasmName("async_throw") + listOf(0x00, 2) +
                wasmName("async_ping") + listOf(0x00, 3),
            10 to listOf(3) +
                uleb(asyncCatchBody.size) + asyncCatchBody +
                uleb(asyncThrowBody.size) + asyncThrowBody +
                uleb(asyncPingBody.size) + asyncPingBody,
        )

        val decomposed = Files.createDirectories(tempDir.resolve("decomposed"))
        Files.write(decomposed.resolve("m0.wasm"), m0)
        Files.writeString(
            decomposed.resolve("plan.json"),
            """
            {
              "version": ${PlanSchema.SUPPORTED_VERSION},
              "modules": [
                {"index": 0, "file": "m0.wasm", "imports": [{"module": "", "name": "task.return", "kind": "func"}]}
              ],
              "initializers": [
                {"op": "instantiate", "instance": 0, "module": 0, "args": [
                  {"module": "", "name": "task.return", "def": {"kind": "trampoline", "index": 0}}
                ]}
              ],
              "trampolines": [
                {"kind": "task-return", "instance": 0, "results": [{"k": "s32"}], "resultsIndex": 0, "options": 0, "index": 0}
              ],
              "options": [
                {"index": 0, "instance": 0, "stringEncoding": "utf8", "memory": null, "realloc": null, "postReturn": null, "async": false, "callback": null, "cancellable": false},
                {"index": 1, "instance": 0, "stringEncoding": "utf8", "memory": null, "realloc": null, "postReturn": null, "async": true, "callback": null, "cancellable": false}
              ],
              "imports": [],
              "resourceTables": [],
              "streamTables": [],
              "futureTables": [],
              "errorContextTables": [],
              "exports": [
                {"instance": null, "name": "async-catch", "func": {"kind": "export", "instance": 0, "name": "async_catch"}, "options": 1, "type": {"params": [{"name": "x", "type": {"k": "s32"}}], "results": [{"k": "s32"}], "async": true}},
                {"instance": null, "name": "async-throw", "func": {"kind": "export", "instance": 0, "name": "async_throw"}, "options": 1, "type": {"params": [{"name": "x", "type": {"k": "s32"}}], "results": [{"k": "s32"}], "async": true}},
                {"instance": null, "name": "async-ping", "func": {"kind": "export", "instance": 0, "name": "async_ping"}, "options": 1, "type": {"params": [{"name": "x", "type": {"k": "s32"}}], "results": [{"k": "s32"}], "async": true}}
              ]
            }
            """.trimIndent(),
        )

        val (loader, factory) = compileComponent(tempDir, "exn-async", "wasm2kt.aot.test.exnasync", decomposed)
        loader.use {
            factory.instantiate(null).use { component ->
                runBlocking {
                    val caught = component.invokeSuspending(component.resolve("async-catch"), WitWriter().apply { int(32) }.toReader()).int()
                    assertEquals(42, caught)

                    val trap = assertThrows<ComponentTrapException> {
                        component.invokeSuspending(component.resolve("async-throw"), WitWriter().apply { int(7) }.toReader())
                    }
                    assertTrue(trap.message!!.contains("uncaught exception"), "Unexpected async trap message: ${trap.message}")

                    val poisoned = assertThrows<ComponentTrapException> {
                        component.invokeSuspending(component.resolve("async-ping"), WitWriter().apply { int(1) }.toReader())
                    }
                    assertTrue(poisoned.message!!.contains("unusable after an earlier trap"), "Expected poisoned message, got: ${poisoned.message}")
                }
            }
        }
    }

    @Test
    fun `phase 2 direct bindings and composed fused adapter barrier trap uncaught exceptions`(@TempDir tempDir: Path) {
        val wasmToolsBin = System.getenv("WASM_TOOLS_BIN")?.takeIf { it.isNotBlank() }
            ?: Paths.get(System.getProperty("user.home"), ".cargo", "bin", "wasm-tools")
                .takeIf { Files.isExecutable(it) }?.toString()
            ?: "wasm-tools"

        val wat = """
            (component
              ;; Child component B: exports callee-throw(x) which throws an uncaught core exception
              (component ${'$'}callee
                (core module ${'$'}m
                  (tag ${'$'}e (param i32))
                  (func (export "boom") (param i32) (result i32)
                    (throw ${'$'}e (local.get 0))
                  )
                )
                (core instance ${'$'}i (instantiate ${'$'}m))
                (func (export "boom") (param "x" s32) (result s32)
                  (canon lift (core func ${'$'}i "boom"))
                )
              )

              ;; Child component A: imports boom(x) from B, wraps it in try_table (catch_all),
              ;; and also has its own local caught/uncaught exception exports.
              (component ${'$'}caller
                (import "boom" (func ${'$'}boom (param "x" s32) (result s32)))
                (core func ${'$'}boom-core (canon lower (func ${'$'}boom)))
                (core module ${'$'}m
                  (import "env" "boom" (func ${'$'}boom (param i32) (result i32)))
                  (tag ${'$'}local-e (param i32))
                  (func (export "catch_local") (param i32) (result i32)
                    (block ${'$'}h (result i32)
                      (try_table (result i32) (catch ${'$'}local-e ${'$'}h)
                        (throw ${'$'}local-e (local.get 0))
                      )
                      (return)
                    )
                    (i32.add (i32.const 10))
                  )
                  (func (export "uncaught_local") (param i32) (result i32)
                    (throw ${'$'}local-e (local.get 0))
                  )
                  ;; Must NOT catch B's uncaught exception because the fused adapter barrier traps it!
                  (func (export "call_callee_in_catch_all") (param i32) (result i32)
                    (block ${'$'}h
                      (try_table (result i32) (catch_all ${'$'}h)
                        (call ${'$'}boom (local.get 0))
                      )
                      (return)
                    )
                    (i32.const 999)
                  )
                  (func (export "ping") (param i32) (result i32)
                    (i32.add (local.get 0) (i32.const 1))
                  )
                )
                (core instance ${'$'}env (export "boom" (func ${'$'}boom-core)))
                (core instance ${'$'}i (instantiate ${'$'}m (with "env" (instance ${'$'}env))))
                (func (export "catch-local") (param "x" s32) (result s32)
                  (canon lift (core func ${'$'}i "catch_local"))
                )
                (func (export "uncaught-local") (param "x" s32) (result s32)
                  (canon lift (core func ${'$'}i "uncaught_local"))
                )
                (func (export "call-callee-in-catch-all") (param "x" s32) (result s32)
                  (canon lift (core func ${'$'}i "call_callee_in_catch_all"))
                )
                (func (export "ping") (param "x" s32) (result s32)
                  (canon lift (core func ${'$'}i "ping"))
                )
              )

              (instance ${'$'}b (instantiate ${'$'}callee))
              (alias export ${'$'}b "boom" (func ${'$'}b-boom))
              (instance ${'$'}a (instantiate ${'$'}caller (with "boom" (func ${'$'}b-boom))))
              (export "catch-local" (func ${'$'}a "catch-local"))
              (export "uncaught-local" (func ${'$'}a "uncaught-local"))
              (export "call-callee-in-catch-all" (func ${'$'}a "call-callee-in-catch-all"))
              (export "ping" (func ${'$'}a "ping"))
            )
        """.trimIndent()

        val watPath = tempDir.resolve("composed_exn.wat")
        val wasmPath = tempDir.resolve("composed_exn.wasm")
        Files.writeString(watPath, wat)
        val proc = ProcessBuilder(wasmToolsBin, "parse", watPath.toString(), "-o", wasmPath.toString())
            .redirectErrorStream(true)
            .start()
        val log = proc.inputStream.bufferedReader().readText()
        assertEquals(0, proc.waitFor(), "wasm-tools parse failed:\n$log")

        val pkg = "wasm2kt.aot.test.composedexn"
        val output = AotComponentBuild.run(
            component = wasmPath,
            componentName = "composed-exn",
            packageName = pkg,
            workDir = tempDir.resolve("build"),
        )

        val harnessPath = tempDir.resolve("Harness.kt")
        Files.writeString(
            harnessPath,
            """
            package $pkg

            import wasm2kt.runtime.ComponentTrapException

            object Harness {
                @JvmStatic
                fun verify(): String {
                    // 1. Direct Phase 2 wrapper: local catch succeeds, local uncaught traps and poisons
                    withSession(ComposedExnComponent) {
                        check(catchLocal(5) == 15) { "catchLocal failed" }
                        check(ping(10) == 11) { "ping failed" }
                        val trap = runCatching { uncaughtLocal(7) }.exceptionOrNull()
                        check(trap is ComponentTrapException && trap.message!!.contains("uncaught exception")) {
                            "Expected uncaught exception trap, got ${'$'}trap"
                        }
                        val poisoned = runCatching { ping(1) }.exceptionOrNull()
                        check(poisoned is ComponentTrapException && poisoned.message!!.contains("unusable after an earlier trap")) {
                            "Expected poisoned trap, got ${'$'}poisoned"
                        }
                    }

                    // 2. Composed sync-to-sync fused adapter try_table barrier prevents caller's catch_all from catching callee's uncaught exception
                    withSession(ComposedExnComponent) {
                        val trap = runCatching { callCalleeInCatchAll(9) }.exceptionOrNull()
                        check(trap is ComponentTrapException) {
                            "Expected fused-adapter barrier trap, got ${'$'}trap"
                        }
                        val poisoned = runCatching { ping(1) }.exceptionOrNull()
                        check(poisoned is ComponentTrapException && poisoned.message!!.contains("unusable after an earlier trap")) {
                            "Expected poisoned trap after barrier trap, got ${'$'}poisoned"
                        }
                    }
                    return "ok"
                }
            }
            """.trimIndent(),
        )

        val compiledDir = tempDir.resolve("compiled-kotlin")
        Files.createDirectories(compiledDir)
        val sources = generatedSources(output.kotlinDir) + listOf(harnessPath.toString())
        val cp = listOf(System.getProperty("java.class.path"), output.classesDir.toString())
            .joinToString(File.pathSeparator)
        val exit = K2JVMCompiler().exec(
            System.err,
            "-Xcontext-parameters", "-jvm-target", "17", "-no-stdlib",
            "-classpath", cp, "-d", compiledDir.toString(),
            *sources.toTypedArray(),
        )
        assertEquals(ExitCode.OK, exit, "Phase 2 direct bindings + harness must compile")

        val urls = arrayOf(compiledDir.toUri().toURL(), output.classesDir.toUri().toURL(), output.resourcesDir.toUri().toURL())
        URLClassLoader(urls, javaClass.classLoader).use { loader ->
            val result = loader.loadClass("$pkg.Harness").getMethod("verify").invoke(null) as String
            assertEquals("ok", result)
        }
    }
}
