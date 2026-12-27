@file:OptIn(InternalWasm2KtApi::class)

package wasm2kt

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import org.jetbrains.kotlin.cli.common.ExitCode
import org.jetbrains.kotlin.cli.jvm.K2JVMCompiler
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import wasm2kt.runtime.AsyncHostFunction
import wasm2kt.runtime.ComponentBackendFactory
import wasm2kt.runtime.ComponentTrapException
import wasm2kt.runtime.HostFunction
import wasm2kt.runtime.WitHostImportDispatcher
import wasm2kt.runtime.WitWriter
import wasm2kt.runtime.canonical.InternalWasm2KtApi
import wasm2kt.tooling.Decomposer
import wasm2kt.tooling.aot.AotComponentBuild
import wasm2kt.tooling.aot.AotComponentCodegen
import wasm2kt.tooling.aot.AotComponentCompiler
import java.io.File
import java.net.URLClassLoader
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * End-to-end Component Model tests for Core Wasm 3.0 tail calls (ADR-0032, #340):
 * - Self-hosted `Decomposer` accepts `return_call` and `return_call_indirect` components.
 * - Sync Phase 2 (`DirectCanonicalAbi`) and Sync Phase 1 (`AotComponentBackend`) execute
 *   deep self, mutual, indirect, and cross-module re-exported tail calls in O(1) stack.
 * - Uncaught Core Wasm exceptions thrown by a tail callee bypass the caller's `try_table`,
 *   trap with `ComponentTrapException("wasm trap: uncaught exception")`, and poison the instance.
 * - Concurrent async (`AsyncAbi` / `StackSwitching`) tasks interleave trampoline steps across
 *   suspending host imports without cross-task `TailCallFrame` interference.
 */
class AotTailCallE2ETest {
    private fun wasmToolsBin(): String =
        System.getenv("WASM_TOOLS_BIN")?.takeIf { it.isNotBlank() }
            ?: Paths.get(System.getProperty("user.home"), ".cargo", "bin", "wasm-tools")
                .takeIf { Files.isExecutable(it) }?.toString()
            ?: "wasm-tools"

    private fun parseWatComponent(tempDir: Path, name: String, wat: String): Path {
        val watPath = tempDir.resolve("$name.wat")
        val wasmPath = tempDir.resolve("$name.wasm")
        Files.writeString(watPath, wat)
        val proc = ProcessBuilder(wasmToolsBin(), "parse", watPath.toString(), "-o", wasmPath.toString())
            .redirectErrorStream(true)
            .start()
        val log = proc.inputStream.bufferedReader().readText()
        assertEquals(0, proc.waitFor(), "wasm-tools parse failed for $name:\n$log")
        return wasmPath
    }

    private fun compilePhase1Component(
        tempDir: Path,
        componentName: String,
        pkg: String,
        wasmPath: Path,
    ): Pair<URLClassLoader, ComponentBackendFactory> {
        val decomposed = tempDir.resolve("decomposed-$componentName")
        Decomposer.decompose(wasmPath, decomposed)
        val classesDir = tempDir.resolve("classes-$componentName")
        val resourcesDir = tempDir.resolve("resources-$componentName")
        val kotlinDir = tempDir.resolve("kotlin-$componentName")
        val compiledKtDir = tempDir.resolve("compiled-$componentName")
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
        assertEquals(ExitCode.OK, exit, "Phase 1 generated component '$componentName' must compile")

        val urls = arrayOf(compiledKtDir.toUri().toURL(), classesDir.toUri().toURL(), resourcesDir.toUri().toURL())
        val loader = URLClassLoader(urls, javaClass.classLoader)
        val factory = loader.loadClass("$pkg.${AotComponentCodegen.componentObjectName(componentName)}")
            .getField("INSTANCE").get(null) as ComponentBackendFactory
        return loader to factory
    }

    private fun <T> runOnSmallStack(stackBytes: Long = 256L * 1024L, block: () -> T): T {
        val result = AtomicReference<T>()
        val error = AtomicReference<Throwable>()
        val thread = Thread(null, {
            try {
                result.set(block())
            } catch (t: Throwable) {
                error.set(t)
            }
        }, "tail-call-e2e-small-stack", stackBytes)
        thread.start()
        thread.join(30_000L)
        assertFalse(thread.isAlive, "Small-stack tail call E2E thread timed out")
        error.get()?.let { throw it }
        return result.get()
    }

    @Test
    fun `phase 2 and phase 1 sync components run deep tail calls and trap uncaught tail-callee exceptions`(@TempDir tempDir: Path) {
        val wat = """
            (component
              ;; Core module A: defines shared table, pure self recursion, local mutual recursion,
              ;; cross-module ping (via table slot 0), and an exception-throwing tail callee.
              (core module ${'$'}modA
                (type ${'$'}step (func (param i32 i32) (result i32)))
                (table ${'$'}tbl (export "tbl") 2 funcref)
                (tag ${'$'}boom-tag (param i32))

                (func ${'$'}self-sum (export "self_sum") (param ${'$'}n i32) (param ${'$'}acc i32) (result i32)
                  (if (result i32) (i32.eqz (local.get ${'$'}n))
                    (then (local.get ${'$'}acc))
                    (else (return_call ${'$'}self-sum
                            (i32.sub (local.get ${'$'}n) (i32.const 1))
                            (i32.add (local.get ${'$'}acc) (i32.const 1))))))

                (func ${'$'}even (export "even") (param ${'$'}n i32) (result i32)
                  (if (result i32) (i32.eqz (local.get ${'$'}n))
                    (then (i32.const 1))
                    (else (return_call ${'$'}odd (i32.sub (local.get ${'$'}n) (i32.const 1))))))

                (func ${'$'}odd (param ${'$'}n i32) (result i32)
                  (if (result i32) (i32.eqz (local.get ${'$'}n))
                    (then (i32.const 0))
                    (else (return_call ${'$'}even (i32.sub (local.get ${'$'}n) (i32.const 1))))))

                ;; Cross-module mutual recursion: ping_a -> table[0] (pong_b in modB) -> re-exported ping_a
                (func ${'$'}ping-a (export "ping_a") (param ${'$'}n i32) (param ${'$'}acc i32) (result i32)
                  (if (result i32) (i32.eqz (local.get ${'$'}n))
                    (then (local.get ${'$'}acc))
                    (else (return_call_indirect ${'$'}tbl (type ${'$'}step)
                            (i32.sub (local.get ${'$'}n) (i32.const 1))
                            (i32.add (local.get ${'$'}acc) (i32.const 2))
                            (i32.const 0)))))

                (func ${'$'}thrower (param ${'$'}x i32) (result i32)
                  (throw ${'$'}boom-tag (local.get ${'$'}x)))

                ;; try_table in caller must NOT catch exception thrown by tail callee
                (func (export "tail_throw_in_try") (param ${'$'}x i32) (result i32)
                  (block ${'$'}h
                    (try_table (result i32) (catch_all ${'$'}h)
                      (return_call ${'$'}thrower (local.get ${'$'}x)))
                    (return))
                  (i32.const 999))

                (func (export "ping") (param ${'$'}x i32) (result i32)
                  (i32.add (local.get ${'$'}x) (i32.const 1)))
              )

              ;; Core module Relay: imports ping_a from modA and re-exports it unchanged,
              ;; exercising TailCallFrame.tryForwardImported across re-exported core imports.
              (core module ${'$'}modRelay
                (import "a" "ping_a" (func ${'$'}ping-a (param i32 i32) (result i32)))
                (export "re_ping_a" (func ${'$'}ping-a))
              )

              ;; Core module B: imports table from modA and re_ping_a from modRelay,
              ;; populates table[0] = pong_b, and tail-calls re_ping_a.
              (core module ${'$'}modB
                (import "a" "tbl" (table ${'$'}tbl 2 funcref))
                (import "r" "re_ping_a" (func ${'$'}re-ping-a (param i32 i32) (result i32)))

                (func ${'$'}pong-b (export "pong_b") (param ${'$'}n i32) (param ${'$'}acc i32) (result i32)
                  (if (result i32) (i32.eqz (local.get ${'$'}n))
                    (then (local.get ${'$'}acc))
                    (else (return_call ${'$'}re-ping-a
                            (i32.sub (local.get ${'$'}n) (i32.const 1))
                            (i32.add (local.get ${'$'}acc) (i32.const 3))))))

                (elem (table ${'$'}tbl) (i32.const 0) func ${'$'}pong-b)
              )

              (core instance ${'$'}a (instantiate ${'$'}modA))
              (core instance ${'$'}relay (instantiate ${'$'}modRelay (with "a" (instance ${'$'}a))))
              (core instance ${'$'}b (instantiate ${'$'}modB
                (with "a" (instance ${'$'}a))
                (with "r" (instance ${'$'}relay))))

              (func (export "self-sum") (param "n" s32) (param "acc" s32) (result s32)
                (canon lift (core func ${'$'}a "self_sum")))
              (func (export "even") (param "n" s32) (result s32)
                (canon lift (core func ${'$'}a "even")))
              (func (export "cross-ping") (param "n" s32) (param "acc" s32) (result s32)
                (canon lift (core func ${'$'}a "ping_a")))
              (func (export "tail-throw-in-try") (param "x" s32) (result s32)
                (canon lift (core func ${'$'}a "tail_throw_in_try")))
              (func (export "ping") (param "x" s32) (result s32)
                (canon lift (core func ${'$'}a "ping")))
            )
        """.trimIndent()

        val wasmPath = parseWatComponent(tempDir, "tail_sync", wat)

        // 1. Phase 2 direct bindings (DirectCanonicalAbi)
        val pkg = "wasm2kt.aot.test.tailsync"
        val output = AotComponentBuild.run(
            component = wasmPath,
            componentName = "tail-sync",
            packageName = pkg,
            workDir = tempDir.resolve("build-p2"),
        )

        val harnessPath = tempDir.resolve("Harness.kt")
        Files.writeString(
            harnessPath,
            """
            package $pkg

            import wasm2kt.runtime.ComponentTrapException
            import java.util.concurrent.atomic.AtomicReference

            object Harness {
                private fun <T> onSmallStack(block: () -> T): T {
                    val res = AtomicReference<T>()
                    val err = AtomicReference<Throwable>()
                    val t = Thread(null, {
                        try { res.set(block()) } catch (e: Throwable) { err.set(e) }
                    }, "p2-tail-small-stack", 256L * 1024L)
                    t.start()
                    t.join(30_000L)
                    check(!t.isAlive) { "small-stack thread timed out" }
                    err.get()?.let { throw it }
                    return res.get()
                }

                @JvmStatic
                fun verify(): String {
                    withSession(TailSyncComponent) {
                        val s = onSmallStack { selfSum(200_000, 7) }
                        check(s == 200_007) { "selfSum expected 200007, got ${'$'}s" }

                        val e0 = onSmallStack { even(200_000) }
                        val e1 = onSmallStack { even(199_999) }
                        check(e0 == 1 && e1 == 0) { "even mismatch: ${'$'}e0, ${'$'}e1" }

                        // 200_000 alternating +2 and +3 => 100_000 * 5 = 500_000
                        val c = onSmallStack { crossPing(200_000, 11) }
                        check(c == 500_011) { "crossPing expected 500011, got ${'$'}c" }

                        // Uncaught exception from tail callee bypasses caller's try_table, traps, and poisons
                        val trap = runCatching { tailThrowInTry(42) }.exceptionOrNull()
                        check(trap is ComponentTrapException && trap.message!!.contains("uncaught exception")) {
                            "Expected uncaught exception trap, got ${'$'}trap"
                        }
                        val poisoned = runCatching { ping(1) }.exceptionOrNull()
                        check(poisoned is ComponentTrapException && poisoned.message!!.contains("unusable after an earlier trap")) {
                            "Expected poisoned trap, got ${'$'}poisoned"
                        }
                    }
                    return "ok"
                }
            }
            """.trimIndent(),
        )

        val compiledDir = tempDir.resolve("compiled-p2")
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
        assertEquals(ExitCode.OK, exit, "Phase 2 generated bindings + harness must compile")

        val urls = arrayOf(compiledDir.toUri().toURL(), output.classesDir.toUri().toURL(), output.resourcesDir.toUri().toURL())
        URLClassLoader(urls, javaClass.classLoader).use { loader ->
            assertEquals("ok", loader.loadClass("$pkg.Harness").getMethod("verify").invoke(null))
        }

        // 2. Phase 1 ComponentBackend
        val (p1Loader, p1Factory) = compilePhase1Component(tempDir, "tail-sync-p1", "wasm2kt.aot.test.tailsyncp1", wasmPath)
        p1Loader.use {
            p1Factory.instantiate(null).use { component ->
                val crossResult = runOnSmallStack {
                    component.invoke(
                        component.resolve("cross-ping"),
                        WitWriter().apply { int(100_000); int(5) }.toReader(),
                    ).int()
                }
                assertEquals(250_005, crossResult)

                val trap = assertThrows<ComponentTrapException> {
                    component.invoke(component.resolve("tail-throw-in-try"), WitWriter().apply { int(9) }.toReader())
                }
                assertTrue(trap.message!!.contains("uncaught exception"), "Unexpected trap: ${trap.message}")
                val poisoned = assertThrows<ComponentTrapException> {
                    component.invoke(component.resolve("ping"), WitWriter().apply { int(1) }.toReader())
                }
                assertTrue(poisoned.message!!.contains("unusable after an earlier trap"), "Expected poisoned: ${poisoned.message}")
            }
        }
    }

    @Test
    fun `async component runs concurrent interleaved trampoline tail calls across StackSwitching and traps uncaught tail exceptions`(@TempDir tempDir: Path) {
        val wat = """
            (component
              (import "yield-val" (func ${'$'}yield-val async (param "x" u32) (result u32)))

              (core module ${'$'}M
                (type ${'$'}step (func (param i32 i32 i32)))
                (import "" "yield-sync" (func ${'$'}yield-sync (param i32) (result i32)))
                (import "" "task.return" (func ${'$'}task-return (param i32)))
                (table ${'$'}tbl 1 funcref)
                (tag ${'$'}err (param i32))

                (func ${'$'}even (export "async_mutual") (param ${'$'}id i32) (param ${'$'}n i32) (param ${'$'}acc i32)
                  (local ${'$'}delta i32)
                  (if (i32.eqz (local.get ${'$'}n))
                    (then
                      (call ${'$'}task-return (local.get ${'$'}acc))
                      (return)))
                  ;; Suspend through the host import every 4 steps so concurrent tasks overlap inside the trampoline
                  (if (i32.eqz (i32.and (local.get ${'$'}n) (i32.const 3)))
                    (then (local.set ${'$'}delta (call ${'$'}yield-sync (local.get ${'$'}id))))
                    (else (local.set ${'$'}delta (local.get ${'$'}id))))
                  (return_call ${'$'}odd
                    (local.get ${'$'}id)
                    (i32.sub (local.get ${'$'}n) (i32.const 1))
                    (i32.add (local.get ${'$'}acc) (local.get ${'$'}delta))))

                (func ${'$'}odd (param ${'$'}id i32) (param ${'$'}n i32) (param ${'$'}acc i32)
                  (if (i32.eqz (local.get ${'$'}n))
                    (then
                      (call ${'$'}task-return (local.get ${'$'}acc))
                      (return)))
                  (return_call_indirect ${'$'}tbl (type ${'$'}step)
                    (local.get ${'$'}id)
                    (i32.sub (local.get ${'$'}n) (i32.const 1))
                    (i32.add (local.get ${'$'}acc) (local.get ${'$'}id))
                    (i32.const 0)))

                (elem (table ${'$'}tbl) (i32.const 0) func ${'$'}even)

                (func ${'$'}thrower (param ${'$'}x i32)
                  (throw ${'$'}err (local.get ${'$'}x)))

                (func (export "async_tail_throw") (param ${'$'}x i32)
                  (block ${'$'}h
                    (try_table (catch_all ${'$'}h)
                      (return_call ${'$'}thrower (local.get ${'$'}x)))
                    (return))
                  (call ${'$'}task-return (i32.const 999)))

                (func (export "async_ping") (param ${'$'}x i32)
                  (call ${'$'}task-return (i32.add (local.get ${'$'}x) (i32.const 1))))
              )

              (core func ${'$'}yield-sync (canon lower (func ${'$'}yield-val)))
              (core func ${'$'}task-return (canon task.return (result u32)))
              (core instance ${'$'}env
                (export "yield-sync" (func ${'$'}yield-sync))
                (export "task.return" (func ${'$'}task-return)))
              (core instance ${'$'}m (instantiate ${'$'}M (with "" (instance ${'$'}env))))

              (func (export "async-mutual") async (param "id" u32) (param "n" u32) (param "acc" u32) (result u32)
                (canon lift (core func ${'$'}m "async_mutual") async))
              (func (export "async-tail-throw") async (param "x" u32) (result u32)
                (canon lift (core func ${'$'}m "async_tail_throw") async))
              (func (export "async-ping") async (param "x" u32) (result u32)
                (canon lift (core func ${'$'}m "async_ping") async))
            )
        """.trimIndent()

        val wasmPath = parseWatComponent(tempDir, "tail_async", wat)
        val (loader, factory) = compilePhase1Component(tempDir, "tail-async", "wasm2kt.aot.test.tailasync", wasmPath)

        loader.use {
            val taskCount = 6
            val firstWaveStarted = AtomicInteger(0)
            val firstWaveGate = CompletableDeferred<Unit>()
            val imports = object : WitHostImportDispatcher {
                override fun hostFunction(key: String): HostFunction? =
                    if (key == "yield-val") HostFunction { a, r -> r.int(a.int() * 10) } else null

                override fun asyncHostFunction(key: String): AsyncHostFunction? =
                    if (key == "yield-val") {
                        AsyncHostFunction { a, r ->
                            val id = a.int()
                            if (firstWaveStarted.incrementAndGet() <= taskCount) {
                                firstWaveGate.await()
                            } else {
                                yield()
                            }
                            r.int(id * 10)
                        }
                    } else {
                        null
                    }
            }

            factory.instantiate(imports).use { component ->
                runBlocking {
                    // Launch 6 concurrent async tasks; each enters mutual return_call/return_call_indirect
                    // trampoline and suspends mid-trampoline at the first yield-val call until all 6 overlap.
                    val steps = 40 // even steps at n=40,36,32,...,4 (10 yields -> id*10 each), other 30 steps add id
                    val calls = (1..taskCount).map { id ->
                        async {
                            component.invokeSuspending(
                                component.resolve("async-mutual"),
                                WitWriter().apply { int(id); int(steps); int(100 * id) }.toReader(),
                            ).int()
                        }
                    }
                    withTimeout(10_000) {
                        while (firstWaveStarted.get() < taskCount) yield()
                    }
                    firstWaveGate.complete(Unit)
                    val results = calls.awaitAll()
                    val expected = (1..taskCount).map { id ->
                        // initial 100*id + 10*(10*id) + 30*id = 230*id
                        230 * id
                    }
                    assertEquals(expected, results)

                    // Uncaught exception from tail callee inside try_table must trap and poison the async instance
                    val trap = assertThrows<ComponentTrapException> {
                        component.invokeSuspending(
                            component.resolve("async-tail-throw"),
                            WitWriter().apply { int(7) }.toReader(),
                        )
                    }
                    assertTrue(trap.message!!.contains("uncaught exception"), "Unexpected async trap: ${trap.message}")

                    val poisoned = assertThrows<ComponentTrapException> {
                        component.invokeSuspending(
                            component.resolve("async-ping"),
                            WitWriter().apply { int(1) }.toReader(),
                        )
                    }
                    assertTrue(poisoned.message!!.contains("unusable after an earlier trap"), "Expected poisoned: ${poisoned.message}")
                }
            }
        }
    }
}
