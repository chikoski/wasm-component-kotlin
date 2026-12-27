package wasm2kt.conformance

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.DynamicContainer
import org.junit.jupiter.api.DynamicNode
import org.junit.jupiter.api.DynamicTest
import org.junit.jupiter.api.TestFactory
import org.opentest4j.TestAbortedException
import wasm2kt.runtime.ComponentTrapException
import wasm2kt.runtime.aot.AotSpillFrame
import wasm2kt.runtime.aot.CoreModuleInstance
import wasm2kt.runtime.aot.ExternRefGlobal
import wasm2kt.runtime.aot.F32Global
import wasm2kt.runtime.aot.F64Global
import wasm2kt.runtime.aot.FuncRef
import wasm2kt.runtime.aot.FuncRefGlobal
import wasm2kt.runtime.aot.HostTrampoline
import wasm2kt.runtime.aot.I32Global
import wasm2kt.runtime.aot.I64Global
import wasm2kt.runtime.aot.LinearMemory
import wasm2kt.runtime.aot.V128Global
import wasm2kt.runtime.aot.V128Result
import wasm2kt.runtime.aot.WasmException
import wasm2kt.runtime.aot.WasmTable
import wasm2kt.runtime.aot.WasmTag
import wasm2kt.runtime.canonical.InternalWasm2KtApi
import wasm2kt.tooling.aot.AotCoreCompiler
import wasm2kt.tooling.aot.CompiledAotModule
import wasm2kt.tooling.aot.CompiledExport
import wasm2kt.tooling.ir.CoreWasmParser
import wasm2kt.tooling.ir.IrExportKind
import wasm2kt.tooling.ir.IrFuncType
import wasm2kt.tooling.ir.IrImport
import wasm2kt.tooling.ir.IrModule
import wasm2kt.tooling.ir.IrMutability
import wasm2kt.tooling.ir.IrValType
import wasm2kt.tooling.ir.UnsupportedWasmFeatureException
import java.io.InputStream
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Proxy
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.util.Collections
import java.util.concurrent.atomic.AtomicReference
import kotlin.io.path.invariantSeparatorsPathString
import kotlin.io.path.name

/**
 * Core WebAssembly 3.0 specification reference test runner
 * (`conformance/core-wasm/spec`, including `bulk-memory/`, `exceptions/`, `gc/`, `memory64/`,
 * `multi-memory/`, `relaxed-simd/`, and `simd/`).
 *
 * Each `.wast` file is lowered via `wasm-tools json-from-wast`; every binary module is lowered
 * through [CoreWasmParser], compiled to JVM bytecode with [AotCoreCompiler], verified with
 * ASM (`verifyAll`), linked across modules (including `spectest`), and executed directly on the
 * compiled JVM classes. Unimplemented WebAssembly 3.0 features and known limitations must be
 * explicitly listed with reasons in `conformance/core-wasm/skip.txt`.
 */
@OptIn(InternalWasm2KtApi::class)
class CoreWasmConformanceTest {
    private companion object {
        const val TIMEOUT_MILLIS = 30_000L
        val EMPTY_ARGS = emptyArray<Any?>()
    }

    private val root: Path = Paths.get("conformance/core-wasm").toAbsolutePath()
    private val suite: Path = root.resolve("spec")
    private val work: Path = Paths.get("integration-tests/build/conformance-core-wasm").toAbsolutePath()
    private val wasmToolsBin: String = System.getenv("WASM_TOOLS_BIN")?.takeIf { it.isNotBlank() }
        ?: Paths.get(System.getProperty("user.home"), ".cargo", "bin", "wasm-tools").takeIf { Files.isExecutable(it) }?.toString()
        ?: "wasm-tools"

    private val skips: Map<String, String> = buildMap {
        val skipFile = root.resolve("skip.txt")
        if (Files.exists(skipFile)) {
            Files.readAllLines(skipFile)
                .map { it.trim() }
                .filter { it.isNotEmpty() && !it.startsWith("#") }
                .forEach { line ->
                    val key = line.substringBefore('#').trim()
                    val reason = line.substringAfter('#', "no reason given").trim()
                    check(put(key, reason) == null) { "Duplicate entry in conformance/core-wasm/skip.txt: $key" }
                }
        }
    }

    private val activeRuns = Collections.synchronizedList(mutableListOf<WastRun>())

    @AfterEach
    fun cleanupRuns() {
        val snapshot = synchronized(activeRuns) { activeRuns.toList().also { activeRuns.clear() } }
        snapshot.forEach { it.close() }
    }

    private fun findFileOrDirSkip(rel: String): Pair<String, String>? {
        skips[rel]?.let { return rel to it }
        for ((key, reason) in skips) {
            if (key.endsWith("/") && rel.startsWith(key)) {
                return key to reason
            }
        }
        return null
    }

    @TestFactory
    fun `core wasm 3_0 spec conformance tests on AOT bytecode compiler`(): List<DynamicNode> {
        val wastFiles = Files.walk(suite).use { s ->
            s.filter { Files.isRegularFile(it) && it.name.endsWith(".wast") }
                .sorted(Comparator.comparing { suite.relativize(it).invariantSeparatorsPathString })
                .toList()
        }
        val matchedFileOrDirKeys = HashSet<String>()
        val seenCommandKeys = HashSet<String>()
        val nodes = ArrayList<DynamicNode>(wastFiles.size + 1)

        for (wast in wastFiles) {
            val rel = suite.relativize(wast).invariantSeparatorsPathString
            val skipMatch = findFileOrDirSkip(rel)
            if (skipMatch != null) {
                matchedFileOrDirKeys.add(skipMatch.first)
                nodes.add(DynamicTest.dynamicTest(rel) { throw TestAbortedException("skipped: ${skipMatch.second}") })
            } else {
                val run = WastRun(wast, rel).also { activeRuns.add(it) }
                nodes.add(DynamicContainer.dynamicContainer(rel, run.tests(seenCommandKeys)))
            }
        }

        val staleSkipEntries = skips.keys.filter { key ->
            when {
                key.endsWith("/") -> key !in matchedFileOrDirKeys
                ':' in key -> key !in seenCommandKeys
                else -> key !in matchedFileOrDirKeys
            }
        }
        nodes.add(
            DynamicTest.dynamicTest("skip.txt has no unmatched entries") {
                if (staleSkipEntries.isNotEmpty()) {
                    throw AssertionError(
                        "conformance/core-wasm/skip.txt contains unmatched entries: $staleSkipEntries",
                    )
                }
            },
        )
        return nodes
    }

    @TestFactory
    fun `core wasm 3_0 extended-const and module-defined immutable global conformance tests`(): List<DynamicNode> {
        val customDir = work.resolve("_custom")
        Files.createDirectories(customDir)
        val wastFile = customDir.resolve("extended_const_defined_globals.wast")
        Files.writeString(
            wastFile,
            """
            ;; WebAssembly 3.0 extended-const and module-defined immutable globals in constant expressions (#339).
            (module
              (import "spectest" "global_i32" (global ${'$'}imp32 i32))
              (import "spectest" "global_i64" (global ${'$'}imp64 i64))

              (global ${'$'}g0 i32 (i32.const 10))
              (global ${'$'}g1 i32 (i32.add (global.get ${'$'}g0) (i32.const 5)))
              (global ${'$'}g2 i32 (i32.sub (i32.mul (global.get ${'$'}g1) (i32.const 4)) (global.get ${'$'}g0)))
              (global ${'$'}g3 i32 (i32.add (global.get ${'$'}imp32) (global.get ${'$'}g2)))
              (global ${'$'}gmut (mut i32) (i32.add (global.get ${'$'}g2) (i32.const 1)))

              (global ${'$'}l0 i64 (i64.const 20))
              (global ${'$'}l1 i64 (i64.sub (i64.mul (global.get ${'$'}l0) (i64.const 3)) (i64.const 7)))
              (global ${'$'}l2 i64 (i64.add (global.get ${'$'}imp64) (global.get ${'$'}l1)))

              (global ${'$'}f0 funcref (ref.func ${'$'}answer))
              (global ${'$'}f1 funcref (global.get ${'$'}f0))

              (table ${'$'}t 16 funcref)
              (memory ${'$'}m0 1)
              (memory ${'$'}m1 1)

              ;; Active elem using defined immutable global arithmetic offset and defined funcref global item.
              (elem (table ${'$'}t) (offset (i32.sub (global.get ${'$'}g1) (global.get ${'$'}g0))) funcref (item (global.get ${'$'}f1)))
              ;; Passive elem using defined funcref global item.
              (elem ${'$'}passive funcref (item (global.get ${'$'}f1)))

              ;; Active data segments using defined immutable global arithmetic offsets across multiple memories.
              (data (memory ${'$'}m0) (offset (i32.add (global.get ${'$'}g0) (global.get ${'$'}g1))) "\2a\2b")
              (data (memory ${'$'}m1) (offset (i32.mul (global.get ${'$'}g0) (i32.const 3))) "\55\aa")

              (func ${'$'}answer (result i32) (i32.const 42))

              (func (export "get-g2") (result i32) (global.get ${'$'}g2))
              (func (export "get-g3") (result i32) (global.get ${'$'}g3))
              (func (export "get-gmut") (result i32) (global.get ${'$'}gmut))
              (func (export "get-l2") (result i64) (global.get ${'$'}l2))
              (func (export "call-active-elem") (result i32)
                (call_indirect ${'$'}t (result i32) (i32.const 5))
              )
              (func (export "call-passive-elem") (result i32)
                (table.init ${'$'}t ${'$'}passive (i32.const 9) (i32.const 0) (i32.const 1))
                (call_indirect ${'$'}t (result i32) (i32.const 9))
              )
              (func (export "read-m0") (result i32) (i32.load8_u ${'$'}m0 (i32.const 25)))
              (func (export "read-m1") (result i32) (i32.load8_u ${'$'}m1 (i32.const 31)))
            )

            (assert_return (invoke "get-g2") (i32.const 50))
            (assert_return (invoke "get-g3") (i32.const 716))
            (assert_return (invoke "get-gmut") (i32.const 51))
            (assert_return (invoke "get-l2") (i64.const 719))
            (assert_return (invoke "call-active-elem") (i32.const 42))
            (assert_return (invoke "call-passive-elem") (i32.const 42))
            (assert_return (invoke "read-m0") (i32.const 0x2a))
            (assert_return (invoke "read-m1") (i32.const 0xaa))

            ;; Self-reference, forward reference, and mutable defined globals remain invalid.
            (assert_invalid
              (module (global i32 (global.get 0)))
              "unknown global"
            )
            (assert_invalid
              (module (global i32 (global.get 1)) (global i32 (i32.const 0)))
              "unknown global"
            )
            (assert_invalid
              (module (global (mut i32) (i32.const 0)) (global i32 (global.get 0)))
              "constant expression required"
            )
            (assert_invalid
              (module (table 1 funcref) (global (mut i32) (i32.const 0)) (elem (global.get 0) ${'$'}f) (func ${'$'}f))
              "constant expression required"
            )
            (assert_invalid
              (module (memory 1) (global (mut i32) (i32.const 0)) (data (global.get 0) "a"))
              "constant expression required"
            )
            """.trimIndent(),
        )
        val rel = "_custom/extended_const_defined_globals.wast"
        val run = WastRun(wastFile, rel).also { activeRuns.add(it) }
        return listOf(DynamicContainer.dynamicContainer(rel, run.tests()))
    }

    @TestFactory
    fun `core wasm 3_0 exception handling try_table core conformance tests`(): List<DynamicNode> {
        val customDir = work.resolve("_custom")
        Files.createDirectories(customDir)
        val wastFile = customDir.resolve("exceptions_try_table_core.wast")
        Files.writeString(
            wastFile,
            """
            ;; Pure exception-handling subset of spec/exceptions/try_table.wast module 2
            ;; (excluding return_call / return_call_indirect tracked under #340),
            ;; plus additional boundary cases (throw_ref null trap, v128/sNaN payloads,
            ;; non-empty stack prefix preservation, nullexnref subtyping, and loop catch targets).
            (module
              (tag ${'$'}e0 (export "e0"))
              (func (export "throw") (throw ${'$'}e0))
            )

            (register "test")

            (module
              (tag ${'$'}imported-e0 (import "test" "e0"))
              (tag ${'$'}imported-e0-alias (import "test" "e0"))
              (func ${'$'}imported-throw (import "test" "throw"))
              (tag ${'$'}e0)
              (tag ${'$'}e1)
              (tag ${'$'}e2)
              (tag ${'$'}e-i32 (param i32))
              (tag ${'$'}e-f32 (param f32))
              (tag ${'$'}e-i64 (param i64))
              (tag ${'$'}e-f64 (param f64))
              (tag ${'$'}e-v128 (param v128))
              (tag ${'$'}e-mixed (param i32 i64 f32 f64 v128 funcref externref exnref))

              (func ${'$'}throw-if (param i32) (result i32)
                (local.get 0)
                (i32.const 0) (if (i32.ne) (then (throw ${'$'}e0)))
                (i32.const 0)
              )

              (func (export "simple-throw-catch") (param i32) (result i32)
                (block ${'$'}h
                  (try_table (result i32) (catch ${'$'}e0 ${'$'}h)
                    (if (i32.eqz (local.get 0)) (then (throw ${'$'}e0)) (else))
                    (i32.const 42)
                  )
                  (return)
                )
                (i32.const 23)
              )

              (func (export "unreachable-not-caught")
                (block ${'$'}h
                  (try_table (catch_all ${'$'}h) (unreachable))
                  (return)
                )
              )

              (func ${'$'}div (param i32 i32) (result i32)
                (local.get 0) (local.get 1) (i32.div_u)
              )
              (func (export "trap-in-callee") (param i32 i32) (result i32)
                (block ${'$'}h
                  (try_table (result i32) (catch_all ${'$'}h)
                    (call ${'$'}div (local.get 0) (local.get 1))
                  )
                  (return)
                )
                (i32.const 11)
              )

              (func (export "catch-complex-1") (param i32) (result i32)
                (block ${'$'}h1
                  (try_table (result i32) (catch ${'$'}e1 ${'$'}h1)
                    (block ${'$'}h0
                      (try_table (result i32) (catch ${'$'}e0 ${'$'}h0)
                        (if (i32.eqz (local.get 0))
                          (then (throw ${'$'}e0))
                          (else
                            (if (i32.eq (local.get 0) (i32.const 1))
                              (then (throw ${'$'}e1))
                              (else (throw ${'$'}e2))
                            )
                          )
                        )
                        (i32.const 2)
                      )
                      (br 1)
                    )
                    (i32.const 3)
                  )
                  (return)
                )
                (i32.const 4)
              )

              (func (export "catch-complex-2") (param i32) (result i32)
                (block ${'$'}h0
                  (block ${'$'}h1
                    (try_table (result i32) (catch ${'$'}e0 ${'$'}h0) (catch ${'$'}e1 ${'$'}h1)
                      (if (i32.eqz (local.get 0))
                        (then (throw ${'$'}e0))
                        (else
                          (if (i32.eq (local.get 0) (i32.const 1))
                            (then (throw ${'$'}e1))
                            (else (throw ${'$'}e2))
                          )
                        )
                       )
                      (i32.const 2)
                    )
                    (return)
                  )
                  (return (i32.const 4))
                )
                (i32.const 3)
              )

              (func (export "throw-catch-param-i32") (param i32) (result i32)
                (block ${'$'}h (result i32)
                  (try_table (result i32) (catch ${'$'}e-i32 ${'$'}h)
                    (throw ${'$'}e-i32 (local.get 0))
                    (i32.const 2)
                  )
                  (return)
                )
                (return)
              )

              (func (export "throw-catch-param-f32") (param f32) (result f32)
                (block ${'$'}h (result f32)
                  (try_table (result f32) (catch ${'$'}e-f32 ${'$'}h)
                    (throw ${'$'}e-f32 (local.get 0))
                    (f32.const 0)
                  )
                  (return)
                )
                (return)
              )

              (func (export "throw-catch-param-i64") (param i64) (result i64)
                (block ${'$'}h (result i64)
                  (try_table (result i64) (catch ${'$'}e-i64 ${'$'}h)
                    (throw ${'$'}e-i64 (local.get 0))
                    (i64.const 2)
                  )
                  (return)
                )
                (return)
              )

              (func (export "throw-catch-param-f64") (param f64) (result f64)
                (block ${'$'}h (result f64)
                  (try_table (result f64) (catch ${'$'}e-f64 ${'$'}h)
                    (throw ${'$'}e-f64 (local.get 0))
                    (f64.const 0)
                  )
                  (return)
                )
                (return)
              )

              (func (export "throw-catch_ref-param-i32") (param i32) (result i32)
                (block ${'$'}h (result i32 exnref)
                  (try_table (result i32) (catch_ref ${'$'}e-i32 ${'$'}h)
                    (throw ${'$'}e-i32 (local.get 0))
                    (i32.const 2)
                  )
                  (return)
                )
                (drop) (return)
              )

              (func (export "throw-catch_ref-param-f32") (param f32) (result f32)
                (block ${'$'}h (result f32 exnref)
                  (try_table (result f32) (catch_ref ${'$'}e-f32 ${'$'}h)
                    (throw ${'$'}e-f32 (local.get 0))
                    (f32.const 0)
                  )
                  (return)
                )
                (drop) (return)
              )

              (func (export "throw-catch_ref-param-i64") (param i64) (result i64)
                (block ${'$'}h (result i64 exnref)
                  (try_table (result i64) (catch_ref ${'$'}e-i64 ${'$'}h)
                    (throw ${'$'}e-i64 (local.get 0))
                    (i64.const 2)
                  )
                  (return)
                )
                (drop) (return)
              )

              (func (export "throw-catch_ref-param-f64") (param f64) (result f64)
                (block ${'$'}h (result f64 exnref)
                  (try_table (result f64) (catch_ref ${'$'}e-f64 ${'$'}h)
                    (throw ${'$'}e-f64 (local.get 0))
                    (f64.const 0)
                  )
                  (return)
                )
                (drop) (return)
              )

              (func ${'$'}throw-param-i32 (param i32) (throw ${'$'}e-i32 (local.get 0)))
              (func (export "catch-param-i32") (param i32) (result i32)
                (block ${'$'}h (result i32)
                  (try_table (result i32) (catch ${'$'}e-i32 ${'$'}h)
                    (i32.const 0)
                    (call ${'$'}throw-param-i32 (local.get 0))
                  )
                  (return)
                )
              )

              (func (export "catch-imported") (result i32)
                (block ${'$'}h
                  (try_table (result i32) (catch ${'$'}imported-e0 ${'$'}h)
                    (call ${'$'}imported-throw (i32.const 1))
                  )
                  (return)
                )
                (i32.const 2)
              )

              (func (export "catch-imported-alias") (result i32)
                (block ${'$'}h
                  (try_table (result i32) (catch ${'$'}imported-e0 ${'$'}h)
                    (throw ${'$'}imported-e0-alias (i32.const 1))
                  )
                  (return)
                )
                (i32.const 2)
              )

              (func (export "catchless-try") (param i32) (result i32)
                (block ${'$'}h
                  (try_table (result i32) (catch ${'$'}e0 ${'$'}h)
                    (try_table (result i32) (call ${'$'}throw-if (local.get 0)))
                  )
                  (return)
                )
                (i32.const 1)
              )

              (func (export "try-with-param")
                (i32.const 0) (try_table (param i32) (drop))
              )

              (func (export "duplicated-catches") (result i32)
                (block
                  (block
                    (try_table (catch ${'$'}e0 0) (catch ${'$'}e0 1)
                      (throw ${'$'}e0)
                    )
                  )
                  (return (i32.const 2))
                )
                (return (i32.const 3))
              )

              (func (export "catch-all-before-catch") (result i32)
                (block
                  (block
                    (try_table (catch_all 0) (catch ${'$'}e0 1)
                      (throw ${'$'}e0)
                    )
                  )
                  (return (i32.const 2))
                )
                (return (i32.const 3))
              )

              (func (export "catch-all-param") (result i32)
                (i32.const 1)
                (block ${'$'}h
                  (try_table (catch_all ${'$'}h) (throw ${'$'}e-i32 (i32.const 42)))
                  (unreachable)
                )
              )

              (func (export "catch-all-ref-param") (result i32)
                (i32.const 1)
                (block ${'$'}h (result exnref)
                  (try_table (catch_all_ref ${'$'}h) (throw ${'$'}e-i32 (i32.const 42)))
                  (unreachable)
                )
                (drop)
              )

              (func (export "break-try-catch") (result i32)
                (local ${'$'}n i32)
                (block ${'$'}h (result i32)
                  (try_table (catch ${'$'}e-i32 ${'$'}h)
                    (block ${'$'}l
                      (i32.const 1) (i32.const 2) (i32.const 3)
                      (try_table (catch_all ${'$'}l) (br ${'$'}l))
                      (unreachable)
                    )
                    (local.set ${'$'}n (i32.add (local.get ${'$'}n) (i32.const 1)))
                    (throw ${'$'}e-i32 (i32.const 6))
                  )
                  (unreachable)
                )
                (i32.add (local.get ${'$'}n))
              )

              (func (export "break-try-catch-loop") (result i32)
                (local ${'$'}i i32)
                (local ${'$'}n i32)
                (block ${'$'}h (result i32)
                  (try_table (catch ${'$'}e-i32 ${'$'}h)
                    (loop ${'$'}continue
                      (block ${'$'}l
                        (i32.const 1) (i32.const 2) (i32.const 3)
                        (try_table (catch_all ${'$'}l) (br ${'$'}l))
                        (unreachable)
                      )
                      (local.set ${'$'}i (i32.add (local.get ${'$'}i) (i32.const 1)))
                      (br_if ${'$'}continue (i32.lt_u (local.get ${'$'}i) (i32.const 3)))
                    )
                    (local.set ${'$'}n (i32.add (local.get ${'$'}n) (i32.const 1)))
                    (throw ${'$'}e-i32 (i32.const 6))
                  )
                  (unreachable)
                )
                (i32.add (local.get ${'$'}n))
              )

              (func (export "break-try-catch-uncaught")
                (block ${'$'}l
                  (i32.const 1) (i32.const 2) (i32.const 3)
                  (try_table (catch ${'$'}e0 ${'$'}l) (br ${'$'}l))
                  (unreachable)
                )
                (try_table (catch ${'$'}e0 0) (throw ${'$'}e-i32 (i32.const 6)))
              )

              (func ${'$'}return-in-try-catch
                (block ${'$'}h
                  (try_table (catch_all ${'$'}h) (return))
                )
              )
              (func (export "return-try-catch") (result i32)
                (local ${'$'}n i32)
                (block ${'$'}h (result i32)
                  (try_table (catch ${'$'}e-i32 ${'$'}h)
                    (call ${'$'}return-in-try-catch)
                    (local.set ${'$'}n (i32.add (local.get ${'$'}n) (i32.const 1)))
                    (throw ${'$'}e-i32 (i32.const 6))
                  )
                  (unreachable)
                )
                (i32.add (local.get ${'$'}n))
              )

              ;; Additional boundary tests
              (func (export "throw-ref-null-exn")
                (block ${'$'}h
                  (try_table (catch_all ${'$'}h)
                    (throw_ref (ref.null exn))
                  )
                )
              )

              (func (export "throw-ref-null-noexn")
                (block ${'$'}h
                  (try_table (catch_all ${'$'}h)
                    (throw_ref (ref.null noexn))
                  )
                )
              )

              (func (export "throw-catch-v128") (param v128) (result v128)
                (block ${'$'}h (result v128)
                  (try_table (result v128) (catch ${'$'}e-v128 ${'$'}h)
                    (throw ${'$'}e-v128 (local.get 0))
                  )
                  (return)
                )
              )

              (func (export "throw-catch-snan-f32") (result i32)
                (block ${'$'}h (result f32)
                  (try_table (result f32) (catch ${'$'}e-f32 ${'$'}h)
                    (throw ${'$'}e-f32 (f32.reinterpret_i32 (i32.const 0x7f800001)))
                  )
                  (return (i32.const 0))
                )
                (i32.reinterpret_f32)
              )

              (func (export "throw-catch-snan-f64") (result i64)
                (block ${'$'}h (result f64)
                  (try_table (result f64) (catch ${'$'}e-f64 ${'$'}h)
                    (throw ${'$'}e-f64 (f64.reinterpret_i64 (i64.const 0x7ff0000000000001)))
                  )
                  (return (i64.const 0))
                )
                (i64.reinterpret_f64)
              )

              (func ${'$'}dummy-fn (result i32) (i32.const 77))
              (elem declare func ${'$'}dummy-fn)
              (func (export "throw-catch-mixed") (param externref) (result i32 i64 i32 i64 v128 i32 externref i32)
                (local ${'$'}inner exnref)
                (local ${'$'}r_exn exnref)
                (local ${'$'}r_ext externref)
                (local ${'$'}r_fn funcref)
                (local ${'$'}r_v128 v128)
                (local ${'$'}r_f64 f64)
                (local ${'$'}r_f32 f32)
                (local ${'$'}r_i64 i64)
                (local ${'$'}r_i32 i32)
                (block ${'$'}h0 (result exnref)
                  (try_table (catch_ref ${'$'}e0 ${'$'}h0) (throw ${'$'}e0))
                  (unreachable)
                )
                (local.set ${'$'}inner)
                (block ${'$'}h (result i32 i64 f32 f64 v128 funcref externref exnref)
                  (try_table (catch ${'$'}e-mixed ${'$'}h)
                    (throw ${'$'}e-mixed
                      (i32.const 123)
                      (i64.const 456789012345)
                      (f32.reinterpret_i32 (i32.const 0x7f800005))
                      (f64.reinterpret_i64 (i64.const 0x7ff0000000000009))
                      (v128.const i64x2 0x1122334455667788 0x99aabbccddeeff00)
                      (ref.func ${'$'}dummy-fn)
                      (local.get 0)
                      (local.get ${'$'}inner)
                    )
                  )
                  (unreachable)
                )
                (local.set ${'$'}r_exn)
                (local.set ${'$'}r_ext)
                (local.set ${'$'}r_fn)
                (local.set ${'$'}r_v128)
                (local.set ${'$'}r_f64)
                (local.set ${'$'}r_f32)
                (local.set ${'$'}r_i64)
                (local.set ${'$'}r_i32)
                (local.get ${'$'}r_i32)
                (local.get ${'$'}r_i64)
                (i32.reinterpret_f32 (local.get ${'$'}r_f32))
                (i64.reinterpret_f64 (local.get ${'$'}r_f64))
                (local.get ${'$'}r_v128)
                (ref.is_null (local.get ${'$'}r_fn))
                (local.get ${'$'}r_ext)
                (ref.is_null (local.get ${'$'}r_exn))
              )

              ;; Non-empty operand stack prefix preservation across catch
              (func (export "preserve-prefix-stack") (result i32 i64 v128 i32)
                (i32.const 10)
                (i64.const 20)
                (v128.const i64x2 0xaaaaaaaaaaaaaaaa 0x5555555555555555)
                (block ${'$'}h (result i32)
                  (try_table (result i32) (catch ${'$'}e-i32 ${'$'}h)
                    (i32.const 999)
                    (throw ${'$'}e-i32 (i32.const 30))
                  )
                )
              )

              ;; Catch targeting a loop label (re-enters loop with caught payload as loop param)
              (func (export "catch-to-loop") (result i32)
                (local ${'$'}acc i32)
                (local ${'$'}n i32)
                (i32.const 3)
                (loop ${'$'}again (param i32) (result i32)
                  (local.set ${'$'}n)
                  (if (i32.le_s (local.get ${'$'}n) (i32.const 0))
                    (then (return (local.get ${'$'}acc)))
                  )
                  (local.set ${'$'}acc (i32.add (local.get ${'$'}acc) (local.get ${'$'}n)))
                  (try_table (catch ${'$'}e-i32 ${'$'}again)
                    (throw ${'$'}e-i32 (i32.sub (local.get ${'$'}n) (i32.const 1)))
                  )
                  (unreachable)
                )
              )

              ;; nullexnref <: exnref subtyping in global, table, and element segment
              (global ${'$'}g-exn (mut exnref) (ref.null noexn))
              (table ${'$'}t-exn 2 exnref)
              (elem (table ${'$'}t-exn) (i32.const 0) exnref (item (ref.null noexn)))
              (func (export "nullexnref-subtyping") (result i32)
                (local ${'$'}e exnref)
                (block ${'$'}h (result exnref)
                  (try_table (catch_all_ref ${'$'}h) (throw ${'$'}e0))
                  (unreachable)
                )
                (local.set ${'$'}e)
                (global.set ${'$'}g-exn (local.get ${'$'}e))
                (table.set ${'$'}t-exn (i32.const 1) (global.get ${'$'}g-exn))
                (i32.add
                  (ref.is_null (table.get ${'$'}t-exn (i32.const 0)))
                  (i32.mul (i32.const 10) (ref.is_null (table.get ${'$'}t-exn (i32.const 1))))
                )
              )

              ;; Empty-body try_table (no real JVM instructions inside try region)
              (func (export "empty-try-table") (result i32)
                (block ${'$'}h
                  (try_table (catch_all ${'$'}h))
                )
                (i32.const 88)
              )
            )

            (assert_return (invoke "simple-throw-catch" (i32.const 0)) (i32.const 23))
            (assert_return (invoke "simple-throw-catch" (i32.const 1)) (i32.const 42))
            (assert_trap (invoke "unreachable-not-caught") "unreachable")
            (assert_return (invoke "trap-in-callee" (i32.const 7) (i32.const 2)) (i32.const 3))
            (assert_trap (invoke "trap-in-callee" (i32.const 1) (i32.const 0)) "integer divide by zero")
            (assert_return (invoke "catch-complex-1" (i32.const 0)) (i32.const 3))
            (assert_return (invoke "catch-complex-1" (i32.const 1)) (i32.const 4))
            (assert_exception (invoke "catch-complex-1" (i32.const 2)))
            (assert_return (invoke "catch-complex-2" (i32.const 0)) (i32.const 3))
            (assert_return (invoke "catch-complex-2" (i32.const 1)) (i32.const 4))
            (assert_exception (invoke "catch-complex-2" (i32.const 2)))
            (assert_return (invoke "throw-catch-param-i32" (i32.const 0)) (i32.const 0))
            (assert_return (invoke "throw-catch-param-i32" (i32.const 1)) (i32.const 1))
            (assert_return (invoke "throw-catch-param-i32" (i32.const 10)) (i32.const 10))
            (assert_return (invoke "throw-catch-param-f32" (f32.const 5.0)) (f32.const 5.0))
            (assert_return (invoke "throw-catch-param-f32" (f32.const 10.5)) (f32.const 10.5))
            (assert_return (invoke "throw-catch-param-i64" (i64.const 5)) (i64.const 5))
            (assert_return (invoke "throw-catch-param-i64" (i64.const 0)) (i64.const 0))
            (assert_return (invoke "throw-catch-param-i64" (i64.const -1)) (i64.const -1))
            (assert_return (invoke "throw-catch-param-f64" (f64.const 5.0)) (f64.const 5.0))
            (assert_return (invoke "throw-catch-param-f64" (f64.const 10.5)) (f64.const 10.5))
            (assert_return (invoke "throw-catch_ref-param-i32" (i32.const 0)) (i32.const 0))
            (assert_return (invoke "throw-catch_ref-param-i32" (i32.const 1)) (i32.const 1))
            (assert_return (invoke "throw-catch_ref-param-i32" (i32.const 10)) (i32.const 10))
            (assert_return (invoke "throw-catch_ref-param-f32" (f32.const 5.0)) (f32.const 5.0))
            (assert_return (invoke "throw-catch_ref-param-f32" (f32.const 10.5)) (f32.const 10.5))
            (assert_return (invoke "throw-catch_ref-param-i64" (i64.const 5)) (i64.const 5))
            (assert_return (invoke "throw-catch_ref-param-i64" (i64.const 0)) (i64.const 0))
            (assert_return (invoke "throw-catch_ref-param-i64" (i64.const -1)) (i64.const -1))
            (assert_return (invoke "throw-catch_ref-param-f64" (f64.const 5.0)) (f64.const 5.0))
            (assert_return (invoke "throw-catch_ref-param-f64" (f64.const 10.5)) (f64.const 10.5))
            (assert_return (invoke "catch-param-i32" (i32.const 5)) (i32.const 5))
            (assert_return (invoke "catch-imported") (i32.const 2))
            (assert_return (invoke "catch-imported-alias") (i32.const 2))
            (assert_return (invoke "catchless-try" (i32.const 0)) (i32.const 0))
            (assert_return (invoke "catchless-try" (i32.const 1)) (i32.const 1))
            (assert_return (invoke "try-with-param"))
            (assert_return (invoke "duplicated-catches") (i32.const 2))
            (assert_return (invoke "catch-all-before-catch") (i32.const 2))
            (assert_return (invoke "catch-all-param") (i32.const 1))
            (assert_return (invoke "catch-all-ref-param") (i32.const 1))
            (assert_return (invoke "break-try-catch") (i32.const 7))
            (assert_return (invoke "break-try-catch-loop") (i32.const 7))
            (assert_exception (invoke "break-try-catch-uncaught"))
            (assert_return (invoke "return-try-catch") (i32.const 7))

            ;; Boundary assertions
            (assert_trap (invoke "throw-ref-null-exn") "null exception reference")
            (assert_trap (invoke "throw-ref-null-noexn") "null exception reference")
            (assert_return
              (invoke "throw-catch-v128" (v128.const i64x2 0x0123456789abcdef 0xfedcba9876543210))
              (v128.const i64x2 0x0123456789abcdef 0xfedcba9876543210)
            )
            (assert_return (invoke "throw-catch-snan-f32") (i32.const 0x7f800001))
            (assert_return (invoke "throw-catch-snan-f64") (i64.const 0x7ff0000000000001))
            (assert_return
              (invoke "throw-catch-mixed" (ref.extern 42))
              (i32.const 123)
              (i64.const 456789012345)
              (i32.const 0x7f800005)
              (i64.const 0x7ff0000000000009)
              (v128.const i64x2 0x1122334455667788 0x99aabbccddeeff00)
              (i32.const 0)
              (ref.extern 42)
              (i32.const 0)
            )
            (assert_return
              (invoke "preserve-prefix-stack")
              (i32.const 10)
              (i64.const 20)
              (v128.const i64x2 0xaaaaaaaaaaaaaaaa 0x5555555555555555)
              (i32.const 30)
            )
            (assert_return (invoke "catch-to-loop") (i32.const 6))
            (assert_return (invoke "nullexnref-subtyping") (i32.const 1))
            (assert_return (invoke "empty-try-table") (i32.const 88))
            """.trimIndent(),
        )
        val rel = "_custom/exceptions_try_table_core.wast"
        val run = WastRun(wastFile, rel).also { activeRuns.add(it) }
        return listOf(DynamicContainer.dynamicContainer(rel, run.tests()))
    }

    @TestFactory
    fun `core wasm 3_0 return_call core conformance tests`(): List<DynamicNode> {
        val customDir = work.resolve("_custom")
        Files.createDirectories(customDir)
        val wastFile = customDir.resolve("return_call_core.wast")
        Files.writeString(
            wastFile,
            """
            ;; Pure tail-call subset of spec/return_call.wast module 1
            ;; (excluding typed funcref `(ref null ${'$'}t)` tracked under #343),
            ;; plus cross-module mutual recursion, re-export forwarding, v128/multi-value,
            ;; non-param local zero re-initialization, and nullexnref <: exnref subtyping.
            (module
              (import "spectest" "print_i32_f32" (func ${'$'}print_i32_f32 (param i32 f32)))

              (func ${'$'}const-i32 (result i32) (i32.const 0x132))
              (func ${'$'}const-i64 (result i64) (i64.const 0x164))
              (func ${'$'}const-f32 (result f32) (f32.const 0xf32))
              (func ${'$'}const-f64 (result f64) (f64.const 0xf64))

              (func ${'$'}id-i32 (param i32) (result i32) (local.get 0))
              (func ${'$'}id-i64 (param i64) (result i64) (local.get 0))
              (func ${'$'}id-f32 (param f32) (result f32) (local.get 0))
              (func ${'$'}id-f64 (param f64) (result f64) (local.get 0))

              (func ${'$'}f32-i32 (param f32 i32) (result i32) (local.get 1))
              (func ${'$'}i32-i64 (param i32 i64) (result i64) (local.get 1))
              (func ${'$'}f64-f32 (param f64 f32) (result f32) (local.get 1))
              (func ${'$'}i64-f64 (param i64 f64) (result f64) (local.get 1))

              (func (export "type-i32") (result i32) (return_call ${'$'}const-i32))
              (func (export "type-i64") (result i64) (return_call ${'$'}const-i64))
              (func (export "type-f32") (result f32) (return_call ${'$'}const-f32))
              (func (export "type-f64") (result f64) (return_call ${'$'}const-f64))

              (func (export "type-first-i32") (result i32) (return_call ${'$'}id-i32 (i32.const 32)))
              (func (export "type-first-i64") (result i64) (return_call ${'$'}id-i64 (i64.const 64)))
              (func (export "type-first-f32") (result f32) (return_call ${'$'}id-f32 (f32.const 1.32)))
              (func (export "type-first-f64") (result f64) (return_call ${'$'}id-f64 (f64.const 1.64)))

              (func (export "type-second-i32") (result i32)
                (return_call ${'$'}f32-i32 (f32.const 32.1) (i32.const 32))
              )
              (func (export "type-second-i64") (result i64)
                (return_call ${'$'}i32-i64 (i32.const 32) (i64.const 64))
              )
              (func (export "type-second-f32") (result f32)
                (return_call ${'$'}f64-f32 (f64.const 64) (f32.const 32))
              )
              (func (export "type-second-f64") (result f64)
                (return_call ${'$'}i64-f64 (i64.const 64) (f64.const 64.1))
              )

              (func ${'$'}fac-acc (export "fac-acc") (param i64 i64) (result i64)
                (if (result i64) (i64.eqz (local.get 0))
                  (then (local.get 1))
                  (else
                    (return_call ${'$'}fac-acc
                      (i64.sub (local.get 0) (i64.const 1))
                      (i64.mul (local.get 0) (local.get 1))
                    )
                  )
                )
              )

              (func ${'$'}count (export "count") (param i64) (result i64)
                (if (result i64) (i64.eqz (local.get 0))
                  (then (local.get 0))
                  (else (return_call ${'$'}count (i64.sub (local.get 0) (i64.const 1))))
                )
              )

              (func ${'$'}even (export "even") (param i64) (result i32)
                (if (result i32) (i64.eqz (local.get 0))
                  (then (i32.const 44))
                  (else (return_call ${'$'}odd (i64.sub (local.get 0) (i64.const 1))))
                )
              )
              (func ${'$'}odd (export "odd") (param i64) (result i32)
                (if (result i32) (i64.eqz (local.get 0))
                  (then (i32.const 99))
                  (else (return_call ${'$'}even (i64.sub (local.get 0) (i64.const 1))))
                )
              )

              (func ${'$'}tailprint_i32_f32 (export "tailprint_i32_f32") (param i32 f32)
                (return_call ${'$'}print_i32_f32 (local.get 0) (local.get 1))
              )
              (func ${'$'}tailprint_i32_f32-extra (param i32 f32 i64)
                (return_call ${'$'}print_i32_f32 (local.get 0) (local.get 1))
              )

              (func (export "call-tailprint_i32_f32") (param i32 f32) (result i32)
                (call ${'$'}tailprint_i32_f32 (local.get 0) (local.get 1))
                (i32.const 7)
              )
              (func (export "call-tailprint_i32_f32-extra") (param i32 f32) (result i32)
                (call ${'$'}tailprint_i32_f32-extra (local.get 0) (local.get 1) (i64.const 0))
                (i32.const 7)
              )

              (func ${'$'}swizzle (param f64 i64) (result i32 f32)
                (i32.wrap_i64 (local.get 1))
                (f32.demote_f64 (local.get 0))
              )

              (func (export "type-f64-i64-to-i32-f32") (param f64 i64) (result i32 f32)
                (return_call ${'$'}swizzle (local.get 0) (local.get 1))
              )

              ;; Extra boundary cases
              (func ${'$'}self-local-reset (export "self-local-reset") (param i32) (result i32)
                (local ${'$'}tmp i32)
                (if (result i32) (i32.eqz (local.get 0))
                  (then (local.get ${'$'}tmp))
                  (else
                    (local.set ${'$'}tmp (i32.const 999))
                    (return_call ${'$'}self-local-reset (i32.sub (local.get 0) (i32.const 1)))
                  )
                )
              )

              (func ${'$'}ret-nullexn (result nullexnref) (ref.null noexn))
              (func (export "nullexnref-to-exnref") (result i32)
                (ref.is_null (call ${'$'}tail-exn-sub))
              )
              (func ${'$'}tail-exn-sub (result exnref) (return_call ${'$'}ret-nullexn))

              (func ${'$'}v128-pair (param v128 i32) (result v128 i32)
                (local.get 0)
                (i32.add (local.get 1) (i32.const 1))
              )
              (func (export "tail-v128-mv") (param v128 i32) (result v128 i32)
                (return_call ${'$'}v128-pair (local.get 0) (local.get 1))
              )

              (func ${'$'}cycle-a (export "cycle3") (param i32) (result i32)
                (if (result i32) (i32.eqz (local.get 0))
                  (then (i32.const 10))
                  (else (return_call ${'$'}cycle-b (i32.sub (local.get 0) (i32.const 1))))
                )
              )
              (func ${'$'}cycle-b (param i32) (result i32)
                (if (result i32) (i32.eqz (local.get 0))
                  (then (i32.const 20))
                  (else (return_call ${'$'}cycle-c (i32.sub (local.get 0) (i32.const 1))))
                )
              )
              (func ${'$'}cycle-c (param i32) (result i32)
                (if (result i32) (i32.eqz (local.get 0))
                  (then (i32.const 30))
                  (else (return_call ${'$'}cycle-a (i32.sub (local.get 0) (i32.const 1))))
                )
              )
            )

            (assert_return (invoke "type-i32") (i32.const 0x132))
            (assert_return (invoke "type-i64") (i64.const 0x164))
            (assert_return (invoke "type-f32") (f32.const 0xf32))
            (assert_return (invoke "type-f64") (f64.const 0xf64))
            (assert_return (invoke "type-first-i32") (i32.const 32))
            (assert_return (invoke "type-first-i64") (i64.const 64))
            (assert_return (invoke "type-first-f32") (f32.const 1.32))
            (assert_return (invoke "type-first-f64") (f64.const 1.64))
            (assert_return (invoke "type-second-i32") (i32.const 32))
            (assert_return (invoke "type-second-i64") (i64.const 64))
            (assert_return (invoke "type-second-f32") (f32.const 32))
            (assert_return (invoke "type-second-f64") (f64.const 64.1))
            (assert_return (invoke "fac-acc" (i64.const 0) (i64.const 1)) (i64.const 1))
            (assert_return (invoke "fac-acc" (i64.const 1) (i64.const 1)) (i64.const 1))
            (assert_return (invoke "fac-acc" (i64.const 5) (i64.const 1)) (i64.const 120))
            (assert_return (invoke "fac-acc" (i64.const 25) (i64.const 1)) (i64.const 7034535277573963776))
            (assert_return (invoke "count" (i64.const 0)) (i64.const 0))
            (assert_return (invoke "count" (i64.const 1000)) (i64.const 0))
            (assert_return (invoke "count" (i64.const 1_000_000)) (i64.const 0))
            (assert_return (invoke "even" (i64.const 0)) (i32.const 44))
            (assert_return (invoke "even" (i64.const 1)) (i32.const 99))
            (assert_return (invoke "even" (i64.const 100)) (i32.const 44))
            (assert_return (invoke "even" (i64.const 77)) (i32.const 99))
            (assert_return (invoke "even" (i64.const 1_000_000)) (i32.const 44))
            (assert_return (invoke "even" (i64.const 1_000_001)) (i32.const 99))
            (assert_return (invoke "odd" (i64.const 0)) (i32.const 99))
            (assert_return (invoke "odd" (i64.const 1)) (i32.const 44))
            (assert_return (invoke "odd" (i64.const 200)) (i32.const 99))
            (assert_return (invoke "odd" (i64.const 77)) (i32.const 44))
            (assert_return (invoke "odd" (i64.const 1_000_000)) (i32.const 99))
            (assert_return (invoke "odd" (i64.const 999_999)) (i32.const 44))
            (assert_return (invoke "tailprint_i32_f32" (i32.const 5) (f32.const 91.0)))
            (assert_return (invoke "call-tailprint_i32_f32" (i32.const 5) (f32.const 91.0)) (i32.const 7))
            (assert_return (invoke "call-tailprint_i32_f32-extra" (i32.const 5) (f32.const 91.0)) (i32.const 7))
            (assert_return (invoke "type-f64-i64-to-i32-f32" (f64.const 4.2) (i64.const 99)) (i32.const 99) (f32.const 4.2))
            (assert_return (invoke "self-local-reset" (i32.const 5)) (i32.const 0))
            (assert_return (invoke "nullexnref-to-exnref") (i32.const 1))
            (assert_return
              (invoke "tail-v128-mv" (v128.const i64x2 0x1122334455667788 0x99aabbccddeeff00) (i32.const 41))
              (v128.const i64x2 0x1122334455667788 0x99aabbccddeeff00)
              (i32.const 42)
            )
            (assert_return (invoke "cycle3" (i32.const 90_000)) (i32.const 10))
            (assert_return (invoke "cycle3" (i32.const 90_001)) (i32.const 20))
            (assert_return (invoke "cycle3" (i32.const 90_002)) (i32.const 30))
            """.trimIndent(),
        )
        val rel = "_custom/return_call_core.wast"
        val run = WastRun(wastFile, rel).also { activeRuns.add(it) }
        return listOf(DynamicContainer.dynamicContainer(rel, run.tests()))
    }

    @TestFactory
    fun `core wasm 3_0 return_call_indirect core conformance tests`(): List<DynamicNode> {
        val customDir = work.resolve("_custom")
        Files.createDirectories(customDir)
        val wastFile = customDir.resolve("return_call_indirect_core.wast")
        Files.writeString(
            wastFile,
            """
            ;; Pure tail-call subset of spec/return_call_indirect.wast module 1
            ;; (excluding typed funcref `(ref null ${'$'}t)` tracked under #343),
            ;; plus shared-table cross-module mutual recursion and non-tail module termination.
            (module
              (import "spectest" "print_i32_f32" (func ${'$'}print_i32_f32 (param i32 f32)))

              (type ${'$'}proc (func))
              (type ${'$'}out-i32 (func (result i32)))
              (type ${'$'}out-i64 (func (result i64)))
              (type ${'$'}out-f32 (func (result f32)))
              (type ${'$'}out-f64 (func (result f64)))
              (type ${'$'}over-i32 (func (param i32) (result i32)))
              (type ${'$'}over-i64 (func (param i64) (result i64)))
              (type ${'$'}over-f32 (func (param f32) (result f32)))
              (type ${'$'}over-f64 (func (param f64) (result f64)))
              (type ${'$'}f32-i32 (func (param f32 i32) (result i32)))
              (type ${'$'}i32-i64 (func (param i32 i64) (result i64)))
              (type ${'$'}f64-f32 (func (param f64 f32) (result f32)))
              (type ${'$'}i64-f64 (func (param i64 f64) (result f64)))
              (type ${'$'}over-i32-duplicate (func (param i32) (result i32)))
              (type ${'$'}over-i64-duplicate (func (param i64) (result i64)))
              (type ${'$'}over-f32-duplicate (func (param f32) (result f32)))
              (type ${'$'}over-f64-duplicate (func (param f64) (result f64)))

              (func ${'$'}const-i32 (type ${'$'}out-i32) (i32.const 0x132))
              (func ${'$'}const-i64 (type ${'$'}out-i64) (i64.const 0x164))
              (func ${'$'}const-f32 (type ${'$'}out-f32) (f32.const 0xf32))
              (func ${'$'}const-f64 (type ${'$'}out-f64) (f64.const 0xf64))

              (func ${'$'}id-i32 (type ${'$'}over-i32) (local.get 0))
              (func ${'$'}id-i64 (type ${'$'}over-i64) (local.get 0))
              (func ${'$'}id-f32 (type ${'$'}over-f32) (local.get 0))
              (func ${'$'}id-f64 (type ${'$'}over-f64) (local.get 0))

              (func ${'$'}i32-i64 (type ${'$'}i32-i64) (local.get 1))
              (func ${'$'}i64-f64 (type ${'$'}i64-f64) (local.get 1))
              (func ${'$'}f32-i32 (type ${'$'}f32-i32) (local.get 1))
              (func ${'$'}f64-f32 (type ${'$'}f64-f32) (local.get 1))

              (func ${'$'}over-i32-duplicate (type ${'$'}over-i32-duplicate) (local.get 0))
              (func ${'$'}over-i64-duplicate (type ${'$'}over-i64-duplicate) (local.get 0))
              (func ${'$'}over-f32-duplicate (type ${'$'}over-f32-duplicate) (local.get 0))
              (func ${'$'}over-f64-duplicate (type ${'$'}over-f64-duplicate) (local.get 0))

              (func ${'$'}tailprint_i32_f32 (export "tailprint_i32_f32") (param i32 f32)
                (return_call ${'$'}print_i32_f32 (local.get 0) (local.get 1))
              )

              (func ${'$'}swizzle (param f64 i64) (result i32 f32)
                (i32.wrap_i64 (local.get 1))
                (f32.demote_f64 (local.get 0))
              )

              (func ${'$'}type-f64-i64-to-i32-f32 (export "type-f64-i64-to-i32-f32") (param f64 i64) (result i32 f32)
                (return_call ${'$'}swizzle (local.get 0) (local.get 1))
              )

              (table funcref
                (elem
                  ${'$'}const-i32 ${'$'}const-i64 ${'$'}const-f32 ${'$'}const-f64
                  ${'$'}id-i32 ${'$'}id-i64 ${'$'}id-f32 ${'$'}id-f64
                  ${'$'}f32-i32 ${'$'}i32-i64 ${'$'}f64-f32 ${'$'}i64-f64
                  ${'$'}fac ${'$'}fac-acc ${'$'}even ${'$'}odd
                  ${'$'}over-i32-duplicate ${'$'}over-i64-duplicate
                  ${'$'}over-f32-duplicate ${'$'}over-f64-duplicate
                )
              )

              (func (export "type-i32") (result i32) (return_call_indirect (type ${'$'}out-i32) (i32.const 0)))
              (func (export "type-i64") (result i64) (return_call_indirect (type ${'$'}out-i64) (i32.const 1)))
              (func (export "type-f32") (result f32) (return_call_indirect (type ${'$'}out-f32) (i32.const 2)))
              (func (export "type-f64") (result f64) (return_call_indirect (type ${'$'}out-f64) (i32.const 3)))
              (func (export "type-index") (result i64) (return_call_indirect (type ${'$'}over-i64) (i64.const 100) (i32.const 5)))
              (func (export "type-first-i32") (result i32) (return_call_indirect (type ${'$'}over-i32) (i32.const 32) (i32.const 4)))
              (func (export "type-first-i64") (result i64) (return_call_indirect (type ${'$'}over-i64) (i64.const 64) (i32.const 5)))
              (func (export "type-first-f32") (result f32) (return_call_indirect (type ${'$'}over-f32) (f32.const 1.32) (i32.const 6)))
              (func (export "type-first-f64") (result f64) (return_call_indirect (type ${'$'}over-f64) (f64.const 1.64) (i32.const 7)))
              (func (export "type-second-i32") (result i32) (return_call_indirect (type ${'$'}f32-i32) (f32.const 32.1) (i32.const 32) (i32.const 8)))
              (func (export "type-second-i64") (result i64) (return_call_indirect (type ${'$'}i32-i64) (i32.const 32) (i64.const 64) (i32.const 9)))
              (func (export "type-second-f32") (result f32) (return_call_indirect (type ${'$'}f64-f32) (f64.const 64) (f32.const 32) (i32.const 10)))
              (func (export "type-second-f64") (result f64) (return_call_indirect (type ${'$'}i64-f64) (i64.const 64) (f64.const 64.1) (i32.const 11)))

              (func (export "dispatch") (param i32 i64) (result i64)
                (return_call_indirect (type ${'$'}over-i64) (local.get 1) (local.get 0))
              )
              (func (export "dispatch-structural") (param i32) (result i64)
                (return_call_indirect (type ${'$'}over-i64-duplicate) (i64.const 9) (local.get 0))
              )

              (table ${'$'}tab2 funcref (elem ${'$'}tab-f1))
              (table ${'$'}tab3 funcref (elem ${'$'}tab-f2))
              (func ${'$'}tab-f1 (result i32) (i32.const 0x133))
              (func ${'$'}tab-f2 (result i32) (i32.const 0x134))
              (func (export "call-tab") (param ${'$'}i i32) (result i32)
                (if (i32.eq (local.get ${'$'}i) (i32.const 0)) (then (return_call_indirect (type ${'$'}out-i32) (i32.const 0))))
                (if (i32.eq (local.get ${'$'}i) (i32.const 1)) (then (return_call_indirect 1 (type ${'$'}out-i32) (i32.const 0))))
                (if (i32.eq (local.get ${'$'}i) (i32.const 2)) (then (return_call_indirect ${'$'}tab3 (type ${'$'}out-i32) (i32.const 0))))
                (i32.const 0)
              )

              (func ${'$'}fac (export "fac") (type ${'$'}over-i64)
                (return_call_indirect (param i64 i64) (result i64) (local.get 0) (i64.const 1) (i32.const 13))
              )
              (func ${'$'}fac-acc (param i64 i64) (result i64)
                (if (result i64) (i64.eqz (local.get 0))
                  (then (local.get 1))
                  (else
                    (return_call_indirect (param i64 i64) (result i64)
                      (i64.sub (local.get 0) (i64.const 1))
                      (i64.mul (local.get 0) (local.get 1))
                      (i32.const 13)
                    )
                  )
                )
              )

              (func ${'$'}even (export "even") (param i32) (result i32)
                (if (result i32) (i32.eqz (local.get 0))
                  (then (i32.const 44))
                  (else (return_call_indirect (type ${'$'}over-i32) (i32.sub (local.get 0) (i32.const 1)) (i32.const 15)))
                )
              )
              (func ${'$'}odd (export "odd") (param i32) (result i32)
                (if (result i32) (i32.eqz (local.get 0))
                  (then (i32.const 99))
                  (else (return_call_indirect (type ${'$'}over-i32) (i32.sub (local.get 0) (i32.const 1)) (i32.const 14)))
                )
              )

              (table ${'$'}tab4 funcref (elem ${'$'}tailprint_i32_f32 ${'$'}type-f64-i64-to-i32-f32))
              (func (export "call_tailprint") (param i32 f32)
                (return_call_indirect ${'$'}tab4 (param i32 f32) (local.get 0) (local.get 1) (i32.const 0))
              )
              (func (export "call_mpmr") (param f64 i64) (result i32 f32)
                (return_call_indirect ${'$'}tab4 (param f64 i64) (result i32 f32) (local.get 0) (local.get 1) (i32.const 1))
              )
            )

            (assert_return (invoke "type-i32") (i32.const 0x132))
            (assert_return (invoke "type-i64") (i64.const 0x164))
            (assert_return (invoke "type-f32") (f32.const 0xf32))
            (assert_return (invoke "type-f64") (f64.const 0xf64))
            (assert_return (invoke "type-index") (i64.const 100))
            (assert_return (invoke "type-first-i32") (i32.const 32))
            (assert_return (invoke "type-first-i64") (i64.const 64))
            (assert_return (invoke "type-first-f32") (f32.const 1.32))
            (assert_return (invoke "type-first-f64") (f64.const 1.64))
            (assert_return (invoke "type-second-i32") (i32.const 32))
            (assert_return (invoke "type-second-i64") (i64.const 64))
            (assert_return (invoke "type-second-f32") (f32.const 32))
            (assert_return (invoke "type-second-f64") (f64.const 64.1))
            (assert_return (invoke "dispatch" (i32.const 5) (i64.const 2)) (i64.const 2))
            (assert_return (invoke "dispatch" (i32.const 5) (i64.const 5)) (i64.const 5))
            (assert_return (invoke "dispatch" (i32.const 12) (i64.const 5)) (i64.const 120))
            (assert_return (invoke "dispatch" (i32.const 17) (i64.const 2)) (i64.const 2))
            (assert_trap (invoke "dispatch" (i32.const 0) (i64.const 2)) "indirect call type mismatch")
            (assert_trap (invoke "dispatch" (i32.const 15) (i64.const 2)) "indirect call type mismatch")
            (assert_trap (invoke "dispatch" (i32.const 22) (i64.const 2)) "undefined element")
            (assert_trap (invoke "dispatch" (i32.const -1) (i64.const 2)) "undefined element")
            (assert_trap (invoke "dispatch" (i32.const 1213432423) (i64.const 2)) "undefined element")
            (assert_return (invoke "dispatch-structural" (i32.const 5)) (i64.const 9))
            (assert_return (invoke "dispatch-structural" (i32.const 12)) (i64.const 362880))
            (assert_return (invoke "dispatch-structural" (i32.const 17)) (i64.const 9))
            (assert_trap (invoke "dispatch-structural" (i32.const 11)) "indirect call type mismatch")
            (assert_trap (invoke "dispatch-structural" (i32.const 16)) "indirect call type mismatch")
            (assert_return (invoke "call-tab" (i32.const 0)) (i32.const 0x132))
            (assert_return (invoke "call-tab" (i32.const 1)) (i32.const 0x133))
            (assert_return (invoke "call-tab" (i32.const 2)) (i32.const 0x134))
            (assert_return (invoke "fac" (i64.const 0)) (i64.const 1))
            (assert_return (invoke "fac" (i64.const 1)) (i64.const 1))
            (assert_return (invoke "fac" (i64.const 5)) (i64.const 120))
            (assert_return (invoke "fac" (i64.const 25)) (i64.const 7034535277573963776))
            (assert_return (invoke "even" (i32.const 0)) (i32.const 44))
            (assert_return (invoke "even" (i32.const 1)) (i32.const 99))
            (assert_return (invoke "even" (i32.const 100)) (i32.const 44))
            (assert_return (invoke "even" (i32.const 77)) (i32.const 99))
            (assert_return (invoke "even" (i32.const 100_000)) (i32.const 44))
            (assert_return (invoke "even" (i32.const 111_111)) (i32.const 99))
            (assert_return (invoke "odd" (i32.const 0)) (i32.const 99))
            (assert_return (invoke "odd" (i32.const 1)) (i32.const 44))
            (assert_return (invoke "odd" (i32.const 200)) (i32.const 99))
            (assert_return (invoke "odd" (i32.const 77)) (i32.const 44))
            (assert_return (invoke "odd" (i32.const 200_002)) (i32.const 99))
            (assert_return (invoke "odd" (i32.const 300_003)) (i32.const 44))
            (assert_return (invoke "call_tailprint" (i32.const 5) (f32.const 91.0)))
            (assert_return (invoke "call_mpmr" (f64.const 4.2) (i64.const 99)) (i32.const 99) (f32.const 4.2))

            ;; Cross-module shared-table mutual recursion + non-tail leaf termination
            (module ${'$'}shared
              (table (export "tbl") 4 funcref)
            )
            (register "shared" ${'$'}shared)

            (module ${'$'}leaf
              (import "shared" "tbl" (table 4 funcref))
              (func ${'$'}finish (param i32) (result i32 i64)
                (i32.add (local.get 0) (i32.const 100))
                (i64.extend_i32_s (local.get 0))
              )
              (elem (i32.const 2) ${'$'}finish)
            )

            (module ${'$'}modA
              (import "shared" "tbl" (table 4 funcref))
              (func ${'$'}evenA (export "evenA") (param i32) (result i32 i64)
                (if (result i32 i64) (i32.eqz (local.get 0))
                  (then (return_call_indirect (param i32) (result i32 i64) (i32.const 44) (i32.const 2)))
                  (else (return_call_indirect (param i32) (result i32 i64) (i32.sub (local.get 0) (i32.const 1)) (i32.const 1)))
                )
              )
              (elem (i32.const 0) ${'$'}evenA)
            )

            (module ${'$'}modB
              (import "shared" "tbl" (table 4 funcref))
              (func ${'$'}oddB (export "oddB") (param i32) (result i32 i64)
                (if (result i32 i64) (i32.eqz (local.get 0))
                  (then (return_call_indirect (param i32) (result i32 i64) (i32.const 99) (i32.const 2)))
                  (else (return_call_indirect (param i32) (result i32 i64) (i32.sub (local.get 0) (i32.const 1)) (i32.const 0)))
                )
              )
              (elem (i32.const 1) ${'$'}oddB)
            )

            (assert_return (invoke ${'$'}modA "evenA" (i32.const 100_000)) (i32.const 144) (i64.const 44))
            (assert_return (invoke ${'$'}modA "evenA" (i32.const 100_001)) (i32.const 199) (i64.const 99))
            """.trimIndent(),
        )
        val rel = "_custom/return_call_indirect_core.wast"
        val run = WastRun(wastFile, rel).also { activeRuns.add(it) }
        return listOf(DynamicContainer.dynamicContainer(rel, run.tests()))
    }

    private class LinkageException(message: String) : RuntimeException(message)

    private data class ExternHostRef(val id: String) {
        override fun toString(): String = "externref($id)"
    }

    private sealed interface ExportedItem {
        data class Func(
            val funcType: IrFuncType,
            val canonicalSig: String,
            val invoker: (Array<Any?>) -> Array<Any?>,
            val funcRef: FuncRef,
        ) : ExportedItem

        data class Table(
            val table: WasmTable<Any>,
            val elementType: IrValType,
            val minSize: Long,
            val maxSize: Long?,
        ) : ExportedItem

        data class Memory(
            val memory: LinearMemory,
            val initialPages: Int,
            val maxPages: Int?,
        ) : ExportedItem

        data class Global(
            val valType: IrValType,
            val mutability: IrMutability,
            val reader: () -> Any?,
            val importArgValue: Any?,
        ) : ExportedItem

        data class Tag(
            val tag: WasmTag,
            val canonicalSig: String,
        ) : ExportedItem
    }

    private class ModuleRuntime(
        val exports: Map<String, ExportedItem>,
    )

    private class CompiledModuleClassLoader(
        private val compiled: CompiledAotModule,
        parent: ClassLoader = AotCoreCompiler::class.java.classLoader,
    ) : ClassLoader(parent) {
        override fun findClass(name: String): Class<*> {
            val internal = name.replace('.', '/')
            val bytes = compiled.classes[internal] ?: throw ClassNotFoundException(name)
            return defineClass(name, bytes, 0, bytes.size)
        }

        override fun getResourceAsStream(name: String): InputStream? {
            val resPath = compiled.dataResourcePath
            val resBytes = compiled.dataResourceBytes
            if (resPath != null && resBytes != null && name.removePrefix("/") == resPath) {
                return resBytes.inputStream()
            }
            return super.getResourceAsStream(name)
        }
    }

    private inner class WastRun(private val wast: Path, private val rel: String) : AutoCloseable {
        private val out: Path = work.resolve(rel.removeSuffix(".wast"))
        private val registry = HashMap<String, Map<String, ExportedItem>>()
        private val namedModules = HashMap<String, ModuleRuntime>()
        private val namedCompileFailed = HashSet<String>()
        private val namedDefinitions = HashMap<String, ByteArray>()
        private val namedDefinitionFailed = HashSet<String>()
        private val externRefs = HashMap<String, ExternHostRef>()
        private var lastDefinition: ByteArray? = null
        private var lastDefinitionBrokenReason: String? = null
        private var current: ModuleRuntime? = null
        private var brokenReason: String? = null
        private var nextModuleIndex = 0

        init {
            registry["spectest"] = buildSpectestExports()
        }

        override fun close() {
            registry.clear()
            namedModules.clear()
            namedCompileFailed.clear()
            namedDefinitions.clear()
            namedDefinitionFailed.clear()
            externRefs.clear()
            lastDefinition = null
            lastDefinitionBrokenReason = null
            current = null
            brokenReason = null
        }

        fun tests(seenCommandKeys: MutableSet<String>? = null): List<DynamicTest> {
            val commands = convertWastToJson()
            if (commands.isEmpty()) {
                close()
                return emptyList()
            }
            return commands.mapIndexed { index, cmd ->
                val line = cmd.getValue("line").jsonPrimitive.content
                seenCommandKeys?.add("$rel:$line")
                val type = cmd.getValue("type").jsonPrimitive.content
                val actionField = cmd["action"]?.jsonObject?.get("field")?.jsonPrimitive?.content
                val displayName = if (actionField != null) "$rel:$line $type ($actionField)" else "$rel:$line $type"
                DynamicTest.dynamicTest(displayName) {
                    try {
                        val skipReason = skips["$rel:$line"]
                        val failure = runCatching { withTimeout { runCommand(cmd) } }.exceptionOrNull()
                        if (type == "module" || type == "module_instance") {
                            if (failure != null) brokenReason = "$rel:$line" else brokenReason = null
                        } else if (type == "module_definition") {
                            if (failure != null) lastDefinitionBrokenReason = "$rel:$line" else lastDefinitionBrokenReason = null
                        }
                        when {
                            failure is TestAbortedException -> throw failure
                            skipReason != null && failure == null ->
                                throw AssertionError("$rel:$line passes now; remove it from conformance/core-wasm/skip.txt ($skipReason)")
                            skipReason != null ->
                                throw TestAbortedException("skipped: $skipReason (${failure!!.message})")
                            failure != null -> throw failure
                        }
                    } finally {
                        if (index == commands.lastIndex) {
                            close()
                        }
                    }
                }
            }
        }

        private fun withTimeout(block: () -> Unit) {
            val failure = AtomicReference<Throwable?>()
            val t = Thread {
                try {
                    block()
                } catch (e: Throwable) {
                    failure.set(e)
                }
            }
            t.isDaemon = true
            t.start()
            t.join(TIMEOUT_MILLIS)
            if (t.isAlive) {
                t.interrupt()
                throw AssertionError("timed out after ${TIMEOUT_MILLIS / 1000} s")
            }
            failure.get()?.let { throw it }
        }

        private fun convertWastToJson(): List<JsonObject> {
            out.toFile().deleteRecursively()
            Files.createDirectories(out)
            val json = out.resolve("commands.json")
            val p = ProcessBuilder(
                wasmToolsBin,
                "json-from-wast",
                wast.toString(),
                "-o",
                json.toString(),
                "--wasm-dir",
                out.toString(),
            ).redirectErrorStream(true).start()
            val log = p.inputStream.bufferedReader().readText()
            check(p.waitFor() == 0) { "wasm-tools json-from-wast failed for $rel:\n$log" }
            return Json.parseToJsonElement(Files.readString(json))
                .jsonObject
                .getValue("commands")
                .jsonArray
                .map { it.jsonObject }
        }

        private fun runCommand(c: JsonObject) {
            when (val type = c.getValue("type").jsonPrimitive.content) {
                "module" -> {
                    val modName = c["name"]?.jsonPrimitive?.content
                    current = null
                    val wasmPath = resolveWasmFile(c)
                    val inst = try {
                        val wasmBytes = Files.readAllBytes(wasmPath)
                        compileAndInstantiate(wasmBytes)
                    } catch (e: Throwable) {
                        if (modName != null) namedCompileFailed.add(modName)
                        throw e
                    }
                    current = inst
                    if (modName != null) {
                        namedCompileFailed.remove(modName)
                        namedModules[modName] = inst
                    }
                }
                "module_definition" -> {
                    val defName = c["name"]?.jsonPrimitive?.content
                    lastDefinition = null
                    val wasmPath = resolveWasmFile(c)
                    val wasmBytes = try {
                        val bytes = Files.readAllBytes(wasmPath)
                        compileAndVerifyOnly(bytes)
                        bytes
                    } catch (e: Throwable) {
                        if (defName != null) namedDefinitionFailed.add(defName)
                        throw e
                    }
                    lastDefinition = wasmBytes
                    if (defName != null) {
                        namedDefinitionFailed.remove(defName)
                        namedDefinitions[defName] = wasmBytes
                    }
                }
                "module_instance" -> {
                    val defName = c["module"]?.jsonPrimitive?.content
                    val instName = c["instance"]?.jsonPrimitive?.content
                    current = null
                    val wasmBytes = if (defName != null) {
                        if (defName in namedDefinitionFailed) {
                            if (instName != null) namedCompileFailed.add(instName)
                            throw TestAbortedException("module definition $defName failed earlier")
                        }
                        namedDefinitions[defName] ?: error("Unknown module definition '$defName'")
                    } else {
                        lastDefinition ?: lastDefinitionBrokenReason?.let {
                            if (instName != null) namedCompileFailed.add(instName)
                            throw TestAbortedException("module definition failed at $it")
                        } ?: error("No current module definition to instantiate")
                    }
                    val inst = try {
                        compileAndInstantiate(wasmBytes)
                    } catch (e: Throwable) {
                        if (instName != null) namedCompileFailed.add(instName)
                        throw e
                    }
                    current = inst
                    if (instName != null) {
                        namedCompileFailed.remove(instName)
                        namedModules[instName] = inst
                    }
                }
                "register" -> {
                    val asName = c.getValue("as").jsonPrimitive.content
                    val srcName = c["name"]?.jsonPrimitive?.content
                    val srcMod = if (srcName != null) {
                        if (srcName in namedCompileFailed) {
                            throw TestAbortedException("module $srcName failed earlier")
                        }
                        namedModules[srcName] ?: error("Unknown named module '$srcName'")
                    } else {
                        current ?: brokenReason?.let { throw TestAbortedException("module failed at $it") }
                            ?: error("No current module to register")
                    }
                    registry[asName] = srcMod.exports
                }
                "action" -> {
                    executeAction(c.getValue("action").jsonObject)
                }
                "assert_return" -> {
                    val actual = executeAction(c.getValue("action").jsonObject)
                    val expected = c.getValue("expected").jsonArray
                    if (expected.size != actual.size || !expected.indices.all { i -> matchesValue(expected[i].jsonObject, actual[i]) }) {
                        throw AssertionError("Expected ${expected}, got ${actual.map(::formatActual)}")
                    }
                }
                "assert_trap" -> {
                    val expectedText = c["text"]?.jsonPrimitive?.content
                    val e = runCatching { executeAction(c.getValue("action").jsonObject) }.exceptionOrNull()
                    if (e is TestAbortedException) throw e
                    val trap = e?.let { generateSequence(it) { cur -> cur.cause }.filterIsInstance<ComponentTrapException>().firstOrNull() }
                    if (trap == null) {
                        throw AssertionError("Expected a trap ($expectedText), got ${e ?: "a normal return"}", e)
                    }
                    if (!matchesTrapReason(expectedText, trap.message)) {
                        throw AssertionError("Trap message mismatch for '$expectedText': got '${trap.message}'", trap)
                    }
                }
                "assert_exception" -> {
                    val e = runCatching { executeAction(c.getValue("action").jsonObject) }.exceptionOrNull()
                    if (e is TestAbortedException) throw e
                    val exn = e?.let { generateSequence(it) { cur -> cur.cause }.filterIsInstance<WasmException>().firstOrNull() }
                    if (exn == null) {
                        throw AssertionError("Expected a WasmException, got ${e ?: "a normal return"}", e)
                    }
                }
                "assert_exhaustion" -> {
                    val e = runCatching { executeAction(c.getValue("action").jsonObject) }.exceptionOrNull()
                    if (e is TestAbortedException) throw e
                    val hasStackOverflow = e != null && generateSequence(e) { it.cause }.any { it is StackOverflowError }
                    if (!hasStackOverflow) {
                        throw AssertionError("Expected StackOverflowError (${c["text"]?.jsonPrimitive?.content}), got ${e ?: "a normal return"}", e)
                    }
                }
                "assert_invalid" -> {
                    if (c["module_type"]?.jsonPrimitive?.content == "text") {
                        throw TestAbortedException("text-format assert_invalid is out of AOT binary compiler scope")
                    }
                    val wasmPath = resolveWasmFile(c)
                    val wasmBytes = Files.readAllBytes(wasmPath)
                    val e = runCatching {
                        CoreWasmParser.parse(wasmBytes, moduleIndex = nextModuleIndex++)
                    }.exceptionOrNull()
                    if (e !is IllegalArgumentException && e !is UnsupportedWasmFeatureException) {
                        throw AssertionError("Expected invalid module (${c["text"]?.jsonPrimitive?.content}) rejected by CoreWasmParser, got ${e ?: "accepted"}", e)
                    }
                }
                "assert_malformed" -> {
                    val moduleType = c["module_type"]?.jsonPrimitive?.content
                    if (moduleType == "text") {
                        throw TestAbortedException("text-format assert_malformed is out of AOT binary compiler scope")
                    }
                    val fileName = commandFilename(c)
                    val wasmPath = out.resolve(fileName ?: error("Missing filename in $c"))
                    if (!Files.exists(wasmPath)) {
                        error("Missing malformed wasm file $wasmPath")
                    }
                    val wasmBytes = Files.readAllBytes(wasmPath)
                    val e = runCatching {
                        CoreWasmParser.parse(wasmBytes, moduleIndex = nextModuleIndex++)
                    }.exceptionOrNull()
                    if (e !is IllegalArgumentException && e !is UnsupportedWasmFeatureException) {
                        throw AssertionError("Expected malformed module (${c["text"]?.jsonPrimitive?.content}) rejected by CoreWasmParser, got ${e ?: "accepted"}", e)
                    }
                }
                "assert_unlinkable" -> {
                    val wasmPath = resolveWasmFile(c)
                    val wasmBytes = Files.readAllBytes(wasmPath)
                    val e = runCatching { compileAndInstantiate(wasmBytes) }.exceptionOrNull()
                    if (e !is LinkageException) {
                        throw AssertionError("Expected unlinkable error (${c["text"]?.jsonPrimitive?.content}), got ${e ?: "instantiated"}", e)
                    }
                }
                "assert_uninstantiable" -> {
                    val wasmPath = resolveWasmFile(c)
                    val wasmBytes = Files.readAllBytes(wasmPath)
                    val e = runCatching { compileAndInstantiate(wasmBytes) }.exceptionOrNull()
                    val hasTrap = e != null && generateSequence(e) { it.cause }.any {
                        it is ComponentTrapException || it is StackOverflowError
                    }
                    if (!hasTrap) {
                        throw AssertionError("Expected uninstantiable trap (${c["text"]?.jsonPrimitive?.content}), got ${e ?: "instantiated"}", e)
                    }
                }
                else -> throw UnsupportedOperationException("Unsupported command type '$type' in $c")
            }
        }

        private fun commandFilename(c: JsonObject): String? =
            (c["binary_filename"] ?: c["filename"])?.jsonPrimitive?.content

        private fun matchesTrapReason(expected: String?, actual: String?): Boolean {
            if (expected == null) return true
            val exp = expected.lowercase()
            val act = actual.orEmpty().lowercase()
            return when {
                exp.contains("divide by zero") -> act.contains("divide by zero")
                exp.contains("integer overflow") -> act.contains("integer overflow")
                exp.contains("invalid conversion to integer") -> act.contains("invalid conversion to integer")
                exp.contains("unreachable") -> act.contains("unreachable")
                exp.contains("indirect call type mismatch") -> act.contains("indirect call type mismatch")
                exp.contains("out of bounds memory access") ->
                    act.contains("out of bounds") && (act.contains("memory") || act.contains("segment"))
                exp.contains("out of bounds table access") ->
                    act.contains("out of bounds") && (act.contains("table") || act.contains("elem") || act.contains("segment"))
                exp.contains("uninitialized element") -> act.contains("uninitialized element")
                exp.contains("undefined element") ->
                    act.contains("uninitialized element") || (act.contains("out of bounds") && act.contains("table"))
                else -> act.contains(exp)
            }
        }

        private fun resolveWasmFile(c: JsonObject): Path {
            val file = commandFilename(c) ?: error("Missing filename in command $c")
            return out.resolve(file)
        }

        private fun executeAction(action: JsonObject): List<Any?> {
            val modName = action["module"]?.jsonPrimitive?.content
            val targetMod = if (modName != null) {
                if (modName in namedCompileFailed) {
                    throw TestAbortedException("module $modName failed earlier")
                }
                namedModules[modName] ?: error("Unknown instance '$modName'")
            } else {
                current ?: brokenReason?.let { throw TestAbortedException("module failed at $it") }
                    ?: error("No current module instance")
            }
            val field = action.getValue("field").jsonPrimitive.content
            return when (val actType = action.getValue("type").jsonPrimitive.content) {
                "invoke" -> {
                    val exp = targetMod.exports[field] as? ExportedItem.Func
                        ?: error("Export '$field' is not a function")
                    val jsonArgs = action["args"]?.jsonArray.orEmpty()
                    val args = Array(jsonArgs.size) { i -> parseArgValue(jsonArgs[i].jsonObject) }
                    exp.invoker(args).toList()
                }
                "get" -> {
                    val exp = targetMod.exports[field] as? ExportedItem.Global
                        ?: error("Export '$field' is not a global")
                    listOf(exp.reader())
                }
                else -> throw UnsupportedOperationException("Unsupported action '$actType'")
            }
        }

        private fun compileAndVerifyOnly(wasmBytes: ByteArray) {
            val modIdx = nextModuleIndex++
            val ir = CoreWasmParser.parse(wasmBytes, moduleIndex = modIdx)
            val compiled = AotCoreCompiler.compile(ir, "wasm2kt.conformance.core", "Core$modIdx")
            AotCoreCompiler.verifyAll(compiled)
        }

        private fun compileAndInstantiate(wasmBytes: ByteArray): ModuleRuntime {
            val modIdx = nextModuleIndex++
            val ir = CoreWasmParser.parse(wasmBytes, moduleIndex = modIdx)
            val compiled = AotCoreCompiler.compile(ir, "wasm2kt.conformance.core", "Core$modIdx")
            AotCoreCompiler.verifyAll(compiled)

            val resolvedMemories = resolveImportedMemories(ir)
            val resolvedTables = resolveImportedTables(ir)
            val resolvedGlobals = resolveImportedGlobals(ir)
            val resolvedTags = resolveImportedTags(ir)
            val resolvedFuncs = resolveImportedFuncs(ir)

            val loader = CompiledModuleClassLoader(compiled)
            val instanceClass = loader.loadClass(compiled.instanceBinaryName)

            val ctorArgs = ArrayList<Any?>()
            for (m in resolvedMemories) ctorArgs += m.memory
            for (t in resolvedTables) ctorArgs += t.table
            for (g in resolvedGlobals) {
                if (g.valType == IrValType.V128 && g.mutability == IrMutability.CONST) {
                    val v = g.importArgValue as V128Result
                    ctorArgs += v.lo
                    ctorArgs += v.hi
                } else {
                    ctorArgs += g.importArgValue
                }
            }
            for (tag in resolvedTags) ctorArgs += tag.tag

            val importsInterface = compiled.importsInterfaceInternalName?.let { internal ->
                val ifaceClass = loader.loadClass(internal.replace('/', '.'))
                val impByMethod = ir.importedFunctions.indices.associate { idx ->
                    val imp = ir.importedFunctions[idx]
                    "imp_${imp.funcIndex}" to resolvedFuncs[idx]
                }
                Proxy.newProxyInstance(loader, arrayOf(ifaceClass)) { _, method, rawArgs ->
                    val resolved = impByMethod[method.name]
                        ?: error("Unexpected import bridge call: ${method.name}")
                    invokeImportBridge(method, rawArgs, resolved)
                }
            }
            if (importsInterface != null) {
                ctorArgs += importsInterface
            }

            val ctors = instanceClass.constructors
            val funcRefCtor = ctors.firstOrNull { ctor ->
                ctor.parameterCount == ctorArgs.size + 1 &&
                    ctor.parameterTypes.last() == Array<FuncRef>::class.java
            }
            val chosenCtor = if (funcRefCtor != null) {
                ctorArgs.add(Array(resolvedFuncs.size) { idx -> resolvedFuncs[idx].funcRef })
                funcRefCtor
            } else {
                ctors.single { it.parameterCount == ctorArgs.size }
            }

            val instance = try {
                chosenCtor.newInstance(*ctorArgs.toTypedArray())
            } catch (e: InvocationTargetException) {
                throw e.targetException
            }

            val exportMap = buildExportsMap(ir, compiled, loader, instance, resolvedMemories, resolvedTables, resolvedGlobals, resolvedTags, resolvedFuncs)
            return ModuleRuntime(exportMap)
        }

        private fun lookupImport(moduleName: String, fieldName: String): ExportedItem {
            val modExports = registry[moduleName]
                ?: throw LinkageException("unknown import: module '$moduleName'")
            return modExports[fieldName]
                ?: throw LinkageException("unknown import: '$moduleName'.'$fieldName'")
        }

        private fun resolveImportedMemories(ir: IrModule): List<ExportedItem.Memory> =
            ir.importedMemories.map { imp ->
                val item = lookupImport(imp.module, imp.name) as? ExportedItem.Memory
                    ?: throw LinkageException("incompatible import type for memory '${imp.module}'.'${imp.name}'")
                val currentPages = item.memory.pages()
                if (currentPages < imp.memoryType.initialPages) {
                    throw LinkageException("incompatible import type: memory min $currentPages < ${imp.memoryType.initialPages}")
                }
                val reqMax = imp.memoryType.maxPages
                if (reqMax != null) {
                    val actMax = item.maxPages
                        ?: throw LinkageException("incompatible import type: memory unbounded max vs required $reqMax")
                    if (actMax > reqMax) {
                        throw LinkageException("incompatible import type: memory max $actMax > $reqMax")
                    }
                }
                item
            }

        private fun resolveImportedTables(ir: IrModule): List<ExportedItem.Table> =
            ir.importedTables.map { imp ->
                val item = lookupImport(imp.module, imp.name) as? ExportedItem.Table
                    ?: throw LinkageException("incompatible import type for table '${imp.module}'.'${imp.name}'")
                if (item.elementType != imp.tableType.elementType) {
                    throw LinkageException("incompatible import type: table elem ${item.elementType} != ${imp.tableType.elementType}")
                }
                val currentSize = item.table.size().toLong()
                if (currentSize < imp.tableType.limits.min) {
                    throw LinkageException("incompatible import type: table min $currentSize < ${imp.tableType.limits.min}")
                }
                val reqMax = imp.tableType.limits.max
                if (reqMax != null) {
                    val actMax = item.maxSize
                        ?: throw LinkageException("incompatible import type: table unbounded max vs required $reqMax")
                    if (actMax > reqMax) {
                        throw LinkageException("incompatible import type: table max $actMax > $reqMax")
                    }
                }
                item
            }

        private fun resolveImportedGlobals(ir: IrModule): List<ExportedItem.Global> =
            ir.importedGlobals.map { imp ->
                val item = lookupImport(imp.module, imp.name) as? ExportedItem.Global
                    ?: throw LinkageException("incompatible import type for global '${imp.module}'.'${imp.name}'")
                val typeMatches = when (imp.globalType.mutability) {
                    IrMutability.CONST -> item.valType.isAssignableTo(imp.globalType.valueType)
                    IrMutability.VAR -> item.valType == imp.globalType.valueType
                }
                if (!typeMatches || item.mutability != imp.globalType.mutability) {
                    throw LinkageException(
                        "incompatible import type for global '${imp.module}'.'${imp.name}': " +
                            "${item.mutability} ${item.valType} vs ${imp.globalType.mutability} ${imp.globalType.valueType}",
                    )
                }
                item
            }

        private fun resolveImportedTags(ir: IrModule): List<ExportedItem.Tag> =
            ir.importedTags.map { imp ->
                val expectedSig = ir.types[imp.typeIndex].compactSignature
                val item = lookupImport(imp.module, imp.name) as? ExportedItem.Tag
                    ?: throw LinkageException("incompatible import type for tag '${imp.module}'.'${imp.name}'")
                if (item.canonicalSig != expectedSig) {
                    throw LinkageException(
                        "incompatible import type for tag '${imp.module}'.'${imp.name}': " +
                            "${item.canonicalSig} vs $expectedSig",
                    )
                }
                item
            }

        private fun resolveImportedFuncs(ir: IrModule): List<ExportedItem.Func> =
            ir.importedFunctions.map { imp ->
                val expectedType = ir.types[imp.typeIndex]
                val item = lookupImport(imp.module, imp.name) as? ExportedItem.Func
                    ?: throw LinkageException("incompatible import type for func '${imp.module}'.'${imp.name}'")
                if (item.funcType != expectedType) {
                    throw LinkageException(
                        "incompatible import type for func '${imp.module}'.'${imp.name}': " +
                            "${item.funcType} vs $expectedType",
                    )
                }
                item
            }

        private fun invokeImportBridge(
            method: java.lang.reflect.Method,
            rawArgs: Array<Any?>?,
            target: ExportedItem.Func,
        ): Any? {
            val ft = target.funcType
            val params = ft.params
            val argsList = rawArgs ?: EMPTY_ARGS
            val hasSpill = method.parameterTypes.lastOrNull() == AotSpillFrame::class.java
            val directWasmArgs = ArrayList<Any?>(params.size)
            val directJvmCount = if (hasSpill) argsList.size - 1 else argsList.size
            var jvmIdx = 0
            var wasmIdx = 0
            while (jvmIdx < directJvmCount) {
                if (params[wasmIdx] == IrValType.V128) {
                    val lo = argsList[jvmIdx++] as Long
                    val hi = argsList[jvmIdx++] as Long
                    directWasmArgs += V128Result(lo, hi)
                } else {
                    directWasmArgs += argsList[jvmIdx++]
                }
                wasmIdx++
            }
            val wasmArgs: Array<Any?> = if (!hasSpill) {
                directWasmArgs.toTypedArray()
            } else {
                val spill = argsList.last() as AotSpillFrame
                unpackSpilledArgs(params, directWasmArgs.toTypedArray(), wasmIdx, spill)
            }
            val results = target.invoker(wasmArgs)
            return when (ft.results.size) {
                0 -> null
                1 -> results[0]
                else -> {
                    val tupleClass = method.returnType
                    val tupleCtor = tupleClass.constructors.single()
                    val ctorArgs = ArrayList<Any?>(ft.results.size + 4)
                    for (i in ft.results.indices) {
                        if (ft.results[i] == IrValType.V128) {
                            val v = results[i] as V128Result
                            ctorArgs += v.lo
                            ctorArgs += v.hi
                        } else {
                            ctorArgs += results[i]
                        }
                    }
                    tupleCtor.newInstance(*ctorArgs.toTypedArray())
                }
            }
        }

        private fun buildExportsMap(
            ir: IrModule,
            compiled: CompiledAotModule,
            loader: CompiledModuleClassLoader,
            instance: Any,
            resolvedMemories: List<ExportedItem.Memory>,
            resolvedTables: List<ExportedItem.Table>,
            resolvedGlobals: List<ExportedItem.Global>,
            resolvedTags: List<ExportedItem.Tag>,
            resolvedFuncs: List<ExportedItem.Func>,
        ): Map<String, ExportedItem> {
            val map = LinkedHashMap<String, ExportedItem>(compiled.exports.size)
            val memByIndex = HashMap<Int, ExportedItem.Memory>()
            resolvedMemories.forEachIndexed { idx, m -> memByIndex[idx] = m }
            val tabByIndex = HashMap<Int, ExportedItem.Table>()
            resolvedTables.forEachIndexed { idx, t -> tabByIndex[idx] = t }
            val globByIndex = HashMap<Int, ExportedItem.Global>()
            resolvedGlobals.forEachIndexed { idx, g -> globByIndex[idx] = g }
            val tagByIndex = HashMap<Int, ExportedItem.Tag>()
            resolvedTags.forEachIndexed { idx, tag -> tagByIndex[idx] = tag }

            for (exp in compiled.exports) {
                when (exp) {
                    is CompiledExport.Function -> {
                        val target = exp.target
                        val ownerClass = loader.loadClass(target.ownerInternalName.replace('/', '.'))
                        val params = target.funcType.params
                        val directCount = params.size - target.overflowParamCount
                        val jvmDirectCount = (0 until directCount).sumOf {
                            if (params[it] == IrValType.V128) 2 else 1
                        }
                        val method = ownerClass.methods.single {
                            it.name == target.methodName && it.parameterCount == jvmDirectCount + 1
                        }
                        val invoker: (Array<Any?>) -> Array<Any?> = { wasmArgs ->
                            if (target.overflowParamCount > 0) {
                                val spill = instance.javaClass.getField("spill").get(instance) as AotSpillFrame
                                packSpilledArgs(params, wasmArgs, directCount, spill)
                            }
                            val callArgs = arrayOfNulls<Any?>(jvmDirectCount + 1)
                            var jvmIdx = 0
                            for (i in 0 until directCount) {
                                if (params[i] == IrValType.V128) {
                                    val v = wasmArgs[i] as V128Result
                                    callArgs[jvmIdx++] = v.lo
                                    callArgs[jvmIdx++] = v.hi
                                } else {
                                    callArgs[jvmIdx++] = wasmArgs[i]
                                }
                            }
                            callArgs[jvmDirectCount] = instance
                            val rawRet = try {
                                method.invoke(null, *callArgs)
                            } catch (e: InvocationTargetException) {
                                throw e.targetException
                            }
                            extractResults(target.funcType, rawRet)
                        }
                        val funcRef: FuncRef = if (exp.index < resolvedFuncs.size) {
                            resolvedFuncs[exp.index].funcRef
                        } else {
                            FuncRef.core(instance as CoreModuleInstance, exp.index, target.funcType.compactSignature)
                        }
                        map[exp.name] = ExportedItem.Func(
                            funcType = target.funcType,
                            canonicalSig = target.funcType.compactSignature,
                            invoker = invoker,
                            funcRef = funcRef,
                        )
                    }
                    is CompiledExport.Memory -> {
                        val mem = instance.javaClass.getField(exp.fieldName).get(instance) as LinearMemory
                        val maxPages = ir.memoryTypeOrNull(exp.index)?.maxPages
                        map[exp.name] = memByIndex[exp.index] ?: ExportedItem.Memory(
                            memory = mem,
                            initialPages = exp.memoryType.initialPages,
                            maxPages = maxPages,
                        )
                    }
                    is CompiledExport.Table -> {
                        @Suppress("UNCHECKED_CAST")
                        val tab = instance.javaClass.getField(exp.fieldName).get(instance) as WasmTable<Any>
                        val tType = ir.tableTypeOrNull(exp.index) ?: exp.tableType
                        map[exp.name] = tabByIndex[exp.index] ?: ExportedItem.Table(
                            table = tab,
                            elementType = tType.elementType,
                            minSize = tType.limits.min,
                            maxSize = tType.limits.max,
                        )
                    }
                    is CompiledExport.Global -> {
                        val existing = globByIndex[exp.index]
                        map[exp.name] = existing ?: if (exp.globalType.valueType == IrValType.V128) {
                            if (exp.isBoxedCell) {
                                val cell = instance.javaClass.getField(exp.fieldName).get(instance) as V128Global
                                ExportedItem.Global(
                                    valType = exp.globalType.valueType,
                                    mutability = exp.globalType.mutability,
                                    reader = { V128Result(cell.lo, cell.hi) },
                                    importArgValue = cell,
                                )
                            } else {
                                val loField = instance.javaClass.getField("${exp.fieldName}_lo")
                                val hiField = instance.javaClass.getField("${exp.fieldName}_hi")
                                val initVal = V128Result(loField.getLong(instance), hiField.getLong(instance))
                                ExportedItem.Global(
                                    valType = exp.globalType.valueType,
                                    mutability = exp.globalType.mutability,
                                    reader = { V128Result(loField.getLong(instance), hiField.getLong(instance)) },
                                    importArgValue = initVal,
                                )
                            }
                        } else {
                            val field = instance.javaClass.getField(exp.fieldName)
                            val rawVal = field.get(instance)
                            if (exp.isBoxedCell) {
                                val cell = rawVal!!
                                val valueField = cell.javaClass.getField("value")
                                ExportedItem.Global(
                                    valType = exp.globalType.valueType,
                                    mutability = exp.globalType.mutability,
                                    reader = { valueField.get(cell) },
                                    importArgValue = cell,
                                )
                            } else {
                                ExportedItem.Global(
                                    valType = exp.globalType.valueType,
                                    mutability = exp.globalType.mutability,
                                    reader = { field.get(instance) },
                                    importArgValue = rawVal,
                                )
                            }
                        }
                    }
                    is CompiledExport.Tag -> {
                        val existing = tagByIndex[exp.index]
                        map[exp.name] = existing ?: ExportedItem.Tag(
                            tag = instance.javaClass.getField(exp.fieldName).get(instance) as WasmTag,
                            canonicalSig = exp.tagType.compactSignature,
                        )
                    }
                }
            }
            return map
        }

        private fun packSpilledArgs(
            params: List<IrValType>,
            wasmArgs: Array<Any?>,
            directCount: Int,
            spill: AotSpillFrame,
        ) {
            var i32 = 0
            var i64 = 0
            var f32 = 0
            var f64 = 0
            var ref = 0
            var v128 = 0
            for (i in directCount until params.size) {
                val v = wasmArgs[i]
                when (params[i]) {
                    IrValType.I32 -> spill.i32[i32++] = v as Int
                    IrValType.I64 -> spill.i64[i64++] = v as Long
                    IrValType.F32 -> spill.f32[f32++] = v as Float
                    IrValType.F64 -> spill.f64[f64++] = v as Double
                    IrValType.V128 -> {
                        val r = v as V128Result
                        val base = v128++ * 2
                        spill.v128[base] = r.lo
                        spill.v128[base + 1] = r.hi
                    }
                    IrValType.FUNCREF,
                    IrValType.EXTERNREF,
                    IrValType.EXNREF,
                    IrValType.NULLEXNREF,
                    -> spill.refs[ref++] = v
                }
            }
        }

        private fun unpackSpilledArgs(
            params: List<IrValType>,
            directArgs: Array<Any?>,
            directCount: Int,
            spill: AotSpillFrame,
        ): Array<Any?> {
            val out = arrayOfNulls<Any?>(params.size)
            for (i in 0 until directCount) out[i] = directArgs[i]
            var i32 = 0
            var i64 = 0
            var f32 = 0
            var f64 = 0
            var ref = 0
            var v128 = 0
            for (i in directCount until params.size) {
                out[i] = when (params[i]) {
                    IrValType.I32 -> spill.i32[i32++]
                    IrValType.I64 -> spill.i64[i64++]
                    IrValType.F32 -> spill.f32[f32++]
                    IrValType.F64 -> spill.f64[f64++]
                    IrValType.V128 -> {
                        val base = v128++ * 2
                        V128Result(spill.v128[base], spill.v128[base + 1])
                    }
                    IrValType.FUNCREF,
                    IrValType.EXTERNREF,
                    IrValType.EXNREF,
                    IrValType.NULLEXNREF,
                    -> spill.refs[ref++]
                }
            }
            return out
        }

        private fun extractResults(ft: IrFuncType, rawRet: Any?): Array<Any?> = when (ft.results.size) {
            0 -> EMPTY_ARGS
            1 -> if (ft.results[0] == IrValType.V128) {
                val r = rawRet as V128Result
                arrayOf(V128Result(r.lo, r.hi))
            } else {
                arrayOf(rawRet)
            }
            else -> {
                val obj = rawRet!!
                val cls = obj.javaClass
                Array(ft.results.size) { i ->
                    if (ft.results[i] == IrValType.V128) {
                        V128Result(
                            cls.getField("v${i}_lo").getLong(obj),
                            cls.getField("v${i}_hi").getLong(obj),
                        )
                    } else {
                        cls.getField("v$i").get(obj)
                    }
                }
            }
        }

        private fun parseArgValue(obj: JsonObject): Any? {
            val type = obj.getValue("type").jsonPrimitive.content
            if (type == "v128") {
                return parseV128Arg(obj)
            }
            val value = obj["value"]?.jsonPrimitive?.content
            return when (type) {
                "i32" -> parseI32(value!!)
                "i64" -> parseI64(value!!)
                "f32" -> Float.fromBits(parseI32(value!!))
                "f64" -> Double.fromBits(parseI64(value!!))
                "funcref" -> when (value) {
                    "null" -> null
                    else -> error("Unsupported funcref arg value: $obj")
                }
                "externref" -> when (value) {
                    null -> error("Missing externref arg value: $obj")
                    "null" -> null
                    else -> externRefs.getOrPut(value) { ExternHostRef(value) }
                }
                "exnref", "nullexnref" -> when (value) {
                    "null" -> null
                    else -> error("Unsupported $type arg value: $obj")
                }
                else -> error("Unsupported arg type '$type' in $obj")
            }
        }

        private fun parseV128Arg(obj: JsonObject): V128Result {
            val laneType = obj.getValue("lane_type").jsonPrimitive.content
            val lanes = obj.getValue("value").jsonArray.map { it.jsonPrimitive.content }
            var lo = 0L
            var hi = 0L
            when (laneType) {
                "i8" -> {
                    require(lanes.size == 16) { "Expected 16 i8 lanes: $obj" }
                    for (i in 0 until 8) lo = lo or ((parseI32(lanes[i]).toLong() and 0xFFL) shl (i * 8))
                    for (i in 0 until 8) hi = hi or ((parseI32(lanes[i + 8]).toLong() and 0xFFL) shl (i * 8))
                }
                "i16" -> {
                    require(lanes.size == 8) { "Expected 8 i16 lanes: $obj" }
                    for (i in 0 until 4) lo = lo or ((parseI32(lanes[i]).toLong() and 0xFFFFL) shl (i * 16))
                    for (i in 0 until 4) hi = hi or ((parseI32(lanes[i + 4]).toLong() and 0xFFFFL) shl (i * 16))
                }
                "i32", "f32" -> {
                    require(lanes.size == 4) { "Expected 4 $laneType lanes: $obj" }
                    lo = (parseI32(lanes[0]).toLong() and 0xFFFF_FFFFL) or ((parseI32(lanes[1]).toLong() and 0xFFFF_FFFFL) shl 32)
                    hi = (parseI32(lanes[2]).toLong() and 0xFFFF_FFFFL) or ((parseI32(lanes[3]).toLong() and 0xFFFF_FFFFL) shl 32)
                }
                "i64", "f64" -> {
                    require(lanes.size == 2) { "Expected 2 $laneType lanes: $obj" }
                    lo = parseI64(lanes[0])
                    hi = parseI64(lanes[1])
                }
                else -> error("Unsupported v128 lane_type '$laneType' in $obj")
            }
            return V128Result(lo, hi)
        }

        private fun matchesValue(expected: JsonObject, actual: Any?): Boolean {
            val type = expected.getValue("type").jsonPrimitive.content
            if (type == "either") {
                val alternatives = expected.getValue("values").jsonArray
                return alternatives.any { alt -> matchesValue(alt.jsonObject, actual) }
            }
            if (type == "v128") {
                return matchesV128(expected, actual)
            }
            val value = expected["value"]?.jsonPrimitive?.content
            return when (type) {
                "i32" -> actual is Int && actual == parseI32(value!!)
                "i64" -> actual is Long && actual == parseI64(value!!)
                "f32" -> {
                    if (actual !is Float) return false
                    matchesF32Bits(value!!, java.lang.Float.floatToRawIntBits(actual))
                }
                "f64" -> {
                    if (actual !is Double) return false
                    matchesF64Bits(value!!, java.lang.Double.doubleToRawLongBits(actual))
                }
                "funcref" -> when (value) {
                    null -> actual is FuncRef
                    "null" -> actual == null
                    else -> false
                }
                "externref" -> when (value) {
                    null -> actual != null
                    "null" -> actual == null
                    else -> (actual as? ExternHostRef)?.id == value
                }
                "exnref", "nullexnref" -> when (value) {
                    null -> actual is WasmException
                    "null" -> actual == null
                    else -> false
                }
                "refnull" -> actual == null
                else -> error("Unsupported expected type '$type' in $expected")
            }
        }

        private fun matchesF32Bits(expected: String, bits: Int): Boolean = when (expected) {
            "nan:canonical" -> (bits and 0x7fff_ffff) == 0x7fc0_0000
            "nan:arithmetic" -> (bits and 0x7fc0_0000) == 0x7fc0_0000
            else -> bits == parseI32(expected)
        }

        private fun matchesF64Bits(expected: String, bits: Long): Boolean = when (expected) {
            "nan:canonical" -> (bits and 0x7fff_ffff_ffff_ffffL) == 0x7ff8_0000_0000_0000L
            "nan:arithmetic" -> (bits and 0x7ff8_0000_0000_0000L) == 0x7ff8_0000_0000_0000L
            else -> bits == parseI64(expected)
        }

        private fun matchesV128(expected: JsonObject, actual: Any?): Boolean {
            if (actual !is V128Result) return false
            val laneType = expected.getValue("lane_type").jsonPrimitive.content
            val lanes = expected.getValue("value").jsonArray.map { it.jsonPrimitive.content }
            return when (laneType) {
                "i8" -> lanes.size == 16 && (0 until 16).all { i ->
                    val half = if (i < 8) actual.lo else actual.hi
                    val actualLane = ((half ushr ((i and 7) * 8)) and 0xFFL).toInt()
                    actualLane == (parseI32(lanes[i]) and 0xFF)
                }
                "i16" -> lanes.size == 8 && (0 until 8).all { i ->
                    val half = if (i < 4) actual.lo else actual.hi
                    val actualLane = ((half ushr ((i and 3) * 16)) and 0xFFFFL).toInt()
                    actualLane == (parseI32(lanes[i]) and 0xFFFF)
                }
                "i32" -> lanes.size == 4 && (0 until 4).all { i ->
                    val half = if (i < 2) actual.lo else actual.hi
                    val actualLane = (half ushr ((i and 1) * 32)).toInt()
                    actualLane == parseI32(lanes[i])
                }
                "i64" -> lanes.size == 2 &&
                    actual.lo == parseI64(lanes[0]) &&
                    actual.hi == parseI64(lanes[1])
                "f32" -> lanes.size == 4 && (0 until 4).all { i ->
                    val half = if (i < 2) actual.lo else actual.hi
                    val bits = (half ushr ((i and 1) * 32)).toInt()
                    matchesF32Bits(lanes[i], bits)
                }
                "f64" -> lanes.size == 2 &&
                    matchesF64Bits(lanes[0], actual.lo) &&
                    matchesF64Bits(lanes[1], actual.hi)
                else -> error("Unsupported v128 lane_type '$laneType' in $expected")
            }
        }

        private fun parseI32(s: String): Int =
            s.toIntOrNull() ?: s.toUInt().toInt()

        private fun parseI64(s: String): Long =
            s.toLongOrNull() ?: s.toULong().toLong()

        private fun formatActual(v: Any?): String = when (v) {
            is Float -> "f32(${v}, bits=0x${Integer.toHexString(java.lang.Float.floatToRawIntBits(v))})"
            is Double -> "f64(${v}, bits=0x${java.lang.Long.toHexString(java.lang.Double.doubleToRawLongBits(v))})"
            is V128Result -> "v128(lo=0x${v.lo.toULong().toString(16).padStart(16, '0')}, hi=0x${v.hi.toULong().toString(16).padStart(16, '0')})"
            else -> v.toString()
        }

        private fun buildSpectestExports(): Map<String, ExportedItem> {
            fun hostFunc(params: List<IrValType>, name: String): ExportedItem.Func {
                val ft = IrFuncType(params, emptyList())
                val sig = ft.compactSignature
                val fRef = FuncRef.host(sig, HostTrampoline { null })
                return ExportedItem.Func(
                    funcType = ft,
                    canonicalSig = sig,
                    invoker = { EMPTY_ARGS },
                    funcRef = fRef,
                )
            }

            @Suppress("UNCHECKED_CAST")
            val table = WasmTable<Any>(10, 20)
            val memory = LinearMemory(1, 2)
            return mapOf(
                "print" to hostFunc(emptyList(), "print"),
                "print_i32" to hostFunc(listOf(IrValType.I32), "print_i32"),
                "print_i64" to hostFunc(listOf(IrValType.I64), "print_i64"),
                "print_f32" to hostFunc(listOf(IrValType.F32), "print_f32"),
                "print_f64" to hostFunc(listOf(IrValType.F64), "print_f64"),
                "print_i32_f32" to hostFunc(listOf(IrValType.I32, IrValType.F32), "print_i32_f32"),
                "print_f64_f64" to hostFunc(listOf(IrValType.F64, IrValType.F64), "print_f64_f64"),
                "global_i32" to ExportedItem.Global(IrValType.I32, IrMutability.CONST, { 666 }, 666),
                "global_i64" to ExportedItem.Global(IrValType.I64, IrMutability.CONST, { 666L }, 666L),
                "global_f32" to ExportedItem.Global(IrValType.F32, IrMutability.CONST, { 666.6f }, 666.6f),
                "global_f64" to ExportedItem.Global(IrValType.F64, IrMutability.CONST, { 666.6 }, 666.6),
                "table" to ExportedItem.Table(table, IrValType.FUNCREF, 10L, 20L),
                "memory" to ExportedItem.Memory(memory, 1, 2),
            )
        }
    }
}
