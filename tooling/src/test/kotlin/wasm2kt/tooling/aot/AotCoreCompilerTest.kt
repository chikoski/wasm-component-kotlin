@file:OptIn(wasm2kt.runtime.canonical.InternalWasm2KtApi::class)

package wasm2kt.tooling.aot

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import org.objectweb.asm.ClassReader
import org.objectweb.asm.tree.ClassNode
import org.objectweb.asm.tree.LineNumberNode
import wasm2kt.runtime.ComponentTrapException
import wasm2kt.runtime.aot.AotDispatchSupport
import wasm2kt.runtime.aot.FuncRef
import wasm2kt.runtime.aot.FuncTable
import wasm2kt.runtime.aot.HostTrampoline
import wasm2kt.runtime.aot.I32Global
import wasm2kt.runtime.aot.LinearMemory
import wasm2kt.runtime.aot.WasmTable
import wasm2kt.runtime.aot.registerHostTrampoline
import wasm2kt.tooling.Decomposer
import wasm2kt.tooling.ir.ChicoryWasmAdapter
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.name
import kotlin.io.path.nameWithoutExtension
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class AotCoreCompilerTest {
    private val fixturesDir: Path = Paths.get(System.getProperty("wasm2kt.fixtures"))
    private val rootDir: Path = Paths.get(System.getProperty("wasm2kt.rootDir"))

    @Test
    fun `all fixture core modules including heavy compile cleanly with zero interpreter fallback and pass CheckClassAdapter`(@TempDir tempDir: Path) {
        val componentFiles = fixturesDir.listDirectoryEntries("*.wasm").sortedBy { it.name }.toMutableList()
        val extraWasm = System.getProperty("wasm2kt.extraWasm")?.takeIf { it.isNotBlank() }?.let { Paths.get(it) }
        if (extraWasm != null) {
            assertTrue(Files.isRegularFile(extraWasm), "Expected wasm2kt.extraWasm to exist at $extraWasm")
            componentFiles.add(extraWasm)
        }

        var checkedHeavy366 = false
        for (component in componentFiles) {
            val decomposed = tempDir.resolve(component.nameWithoutExtension)
            Decomposer.decompose(component, decomposed)
            val coreFiles = coreModulesSorted(decomposed)
            assertTrue(coreFiles.isNotEmpty(), "${component.name} must produce at least one core module")
            for ((modIdx, coreFile) in coreFiles) {
                val ir = ChicoryWasmAdapter.convert(Files.readAllBytes(coreFile), moduleIndex = modIdx)
                val compiled = AotCoreCompiler.compile(
                    ir = ir,
                    packageName = "wasm2kt.test.fixtures.${sanitizePkg(component.nameWithoutExtension)}",
                    baseSimpleName = "Core$modIdx",
                )
                val report = AotCoreCompiler.verifyAll(compiled)
                assertEquals(0, compiled.stats.interpretedFunctions, "${component.name}#core$modIdx must not fall back to interpreter")
                val topMethods = compiled.methodCodeBytes.entries.sortedByDescending { it.value }.take(8).joinToString { "${it.key}=${it.value}" }
                assertEquals(0, report.artOversizedMethods, "${component.name}#core$modIdx must have 0 ART oversized methods (max=${report.maxMethodCodeBytes} in ${report.maxMethodName}; top: $topMethods)")
                assertTrue(
                    report.maxMethodCodeBytes <= 8_000,
                    "${component.name}#core$modIdx max method ${report.maxMethodName} is ${report.maxMethodCodeBytes} bytes (expected <= 8000; top: $topMethods)",
                )
                assertTrue(report.maxConstantPoolCount < 65_535, "${component.name}#core$modIdx CP overflow")

                if (component.name == "heavy.wasm" && modIdx == 0) {
                    val f366Len = compiled.methodCodeBytes.entries.first { ".func_366(" in it.key }.value
                    assertTrue(f366Len <= 8_000, "heavy.wasm func_366 root len=$f366Len exceeds 8000")
                    assertTrue(compiled.stats.splitFunctions >= 1)
                    checkedHeavy366 = true
                }
            }
        }
        assertTrue(checkedHeavy366, "Expected to verify heavy.wasm func_366")
    }

    @Test
    fun `all runtime-chicory component core modules compile and pass CheckClassAdapter`() {
        val componentsDir = rootDir.resolve("runtime-chicory/src/test/resources/components")
        val coreWasms = Files.walk(componentsDir).use { stream ->
            stream.filter { it.name.startsWith("core") && it.name.endsWith(".wasm") }
                .sorted()
                .toList()
        }
        assertTrue(coreWasms.size >= 35)
        for ((i, coreFile) in coreWasms.withIndex()) {
            val idx = coreFile.name.removePrefix("core").removeSuffix(".wasm").toInt()
            val ir = ChicoryWasmAdapter.convert(Files.readAllBytes(coreFile), moduleIndex = idx)
            val compiled = AotCoreCompiler.compile(ir, "wasm2kt.test.comp$i", "Core$idx")
            val report = AotCoreCompiler.verifyAll(compiled)
            assertEquals(0, compiled.stats.interpretedFunctions)
            assertEquals(0, report.artOversizedMethods)
        }
    }

    @Test
    fun `semantic edge cases execute identically to Wasm spec on compiled JVM classes`(@TempDir tempDir: Path) {
        val mod = wasmModule(
            1 to typeSection(
                funcType(listOf(I32, I32), listOf(I32)), // 0: i32_div_s
                funcType(listOf(I64, I64), listOf(I64)), // 1: i64_div_s
                funcType(listOf(I32, I32), listOf(I32)), // 2: i32_rem_s
                funcType(listOf(F32), listOf(I32)), // 3: i32.trunc_f32_s
                funcType(listOf(F64), listOf(I64)), // 4: i64.trunc_f64_u
                funcType(listOf(F32), listOf(F32)), // 5: nan preserve store/load/abs/neg
                funcType(listOf(I32), listOf(I32)), // 6: memory.grow visibility across callee
                funcType(emptyList(), listOf(I32, I64, F32)), // 7: multi-value return
                funcType(listOf(I32), listOf(I32)), // 8: br_table + block (result i32) (unreachable)
            ),
            3 to funcSection(0, 1, 2, 3, 4, 5, 6, 7, 8, 6),
            5 to memorySection(0x00 to 1, 0x01 to 1, 0x01 to 2), // mem0 unbounded (init 1), mem1 (1..2)
            6 to globalSection(
                // extended-const global: (10 + 5) * 3 = 45
                globalDef(I32, true, listOf(0x41, 0x0A, 0x41, 0x05, 0x6A, 0x41, 0x03, 0x6C, 0x0B)),
            ),
            7 to exportSection(
                "i32DivS" to (0x00 to 0),
                "i64DivS" to (0x00 to 1),
                "i32RemS" to (0x00 to 2),
                "truncF32S" to (0x00 to 3),
                "truncF64U" to (0x00 to 4),
                "nanPreserve" to (0x00 to 5),
                "growVisible" to (0x00 to 6),
                "multiVal" to (0x00 to 7),
                "brTableEdge" to (0x00 to 8),
                "helperGrow" to (0x00 to 9),
                "g0" to (0x03 to 0),
                "m1" to (0x02 to 1),
            ),
            10 to codeSection(
                // 0: i32.div_s
                codeBody(emptyList(), listOf(0x20, 0x00, 0x20, 0x01, 0x6D)),
                // 1: i64.div_s
                codeBody(emptyList(), listOf(0x20, 0x00, 0x20, 0x01, 0x7F)),
                // 2: i32.rem_s
                codeBody(emptyList(), listOf(0x20, 0x00, 0x20, 0x01, 0x6F)),
                // 3: i32.trunc_f32_s
                codeBody(emptyList(), listOf(0x20, 0x00, 0xA8)),
                // 4: i64.trunc_f64_u
                codeBody(emptyList(), listOf(0x20, 0x00, 0xB1)),
                // 5: store f32 at addr 8, load f32, f32.neg, f32.abs, reinterpret roundtrip
                codeBody(
                    emptyList(),
                    listOf(
                        0x41, 0x08, // addr
                        0x20, 0x00, // val
                        0x38, 0x02, 0x00, // f32.store
                        0x41, 0x08, // addr
                        0x2A, 0x02, 0x00, // f32.load
                        0x8C, // f32.neg
                        0x8B, // f32.abs -> Wait: flip sign once more after abs with copysign from input
                        0x20, 0x00, // original sign
                        0x98, // f32.copysign
                    ),
                ),
                // 6: caller stores 77 to mem0[0], calls helperGrow(1), then writes to newly grown mem0[65536] and reads mem0[0] + mem0[65536]
                codeBody(
                    listOf(1 to I32),
                    listOf(0x41, 0x00, 0x41) + sleb(77L) + listOf(0x36, 0x02, 0x00) + // mem0[0] = 77
                        listOf(0x41, 0x01, 0x10, 0x09, 0x21, 0x01) + // local1 = call 9(1) -> old pages (1)
                        // Now mem0 has grown to 2 pages; write 66 at 65536
                        listOf(0x41) + sleb(65536L) + listOf(0x41) + sleb(66L) + listOf(0x36, 0x02, 0x00) + // mem0[65536] = 66
                        listOf(0x41, 0x00, 0x28, 0x02, 0x00) + // mem0[0] (77)
                        listOf(0x41) + sleb(65536L) + listOf(0x28, 0x02, 0x00, 0x6A) + // + mem0[65536] (66)
                        listOf(0x20, 0x01, 0x6A), // + oldPages (1) = 144
                ),
                // 7: multi-value () -> (i32, i64, f32) reading global 0 (45) and mutating global 0 += 1
                codeBody(
                    emptyList(),
                    listOf(
                        0x23, 0x00, // global.get 0
                        0x23, 0x00, 0x41, 0x01, 0x6A, 0x24, 0x00, // g0 = g0 + 1
                        0x42) + sleb(1234567890123L) +
                        listOf(0x43) + f32LeBytes(java.lang.Float.floatToRawIntBits(2.5f)),
                ),
                // 8: br_table + (block (result i32) (unreachable)) dead region inside live fn
                codeBody(
                    emptyList(),
                    listOf(
                        0x02, 0x7F, // block (result i32)
                        0x41, 0x0A, // extra item on stack to test unwind!
                        0x02, 0x7F, // block (result i32)
                        0x00, // unreachable!
                        0x0B, // end dead block -> stack still polymorphic inside outer block? NO, handleEnd resets poly?
                        // Wait: if inner block was unreachable, outer block after inner block is dead on JVM!
                        // Wait: let's test an unreachable inner block INSIDE an if branch instead so normal fallthrough is live:
                        0x1A, 0x1A, // unreachable path dropped
                        0x0B,
                    ).let {
                        listOf(
                            0x02, 0x7F, // outer block (result i32)
                            0x02, 0x40, // inner block ()
                            0x02, 0x40, // case0 block ()
                            0x41, 0x2A, // dead excess on stack (height 1)
                            0x20, 0x00, // selector
                            0x0E, 0x02, 0x00, 0x01, 0x00, // br_table [0, 1] dflt=0 (all void labels unwinding excess 42!)
                            0x0B, // end case0 -> lands here if sel == 0 or >=2
                            0x41, 0x0B, // push 11
                            0x0C, 0x01, // br outer(11)
                            0x0B, // end inner -> lands here if sel == 1
                            0x41, 0x16, // push 22
                            0x0B, // end outer -> 22
                        )
                    },
                ),
                // 9: helperGrow(delta: i32, unused: i32): grows mem0 by arg0, returns prev pages
                codeBody(emptyList(), listOf(0x20, 0x00, 0x40, 0x00)),
            ),
            11 to dataSection(
                activeData(1, listOf(0x41, 0x10, 0x0B), "hello-mem1".encodeToByteArray()),
            ),
        )

        val ir = ChicoryWasmAdapter.convert(mod, moduleIndex = 0)
        val classesOut = tempDir.resolve("classes")
        val resOut = tempDir.resolve("resources")
        val compiled = AotCoreCompiler.compileToDirectory(ir, classesOut, resOut, "wasm2kt.test.sem", "Core0")
        val dataPath = assertNotNull(compiled.dataResourcePath)
        assertTrue(Files.isRegularFile(resOut.resolve(dataPath)))
        assertFalse(Files.exists(resOut.resolve("wasm2kt/test/sem/Core0.meta")))
        AotCoreCompiler.verifyAll(compiled)

        val loader = CompiledModuleLoader(compiled)
        val inst1 = loader.instantiate()
        val inst2 = loader.instantiate()

        assertThrows<ComponentTrapException> { loader.invoke(inst1, "i32DivS", 10, 0) }
        assertThrows<ComponentTrapException> { loader.invoke(inst1, "i32DivS", Int.MIN_VALUE, -1) }
        assertEquals(-5, loader.invoke(inst1, "i32DivS", 10, -2))
        assertEquals(0, loader.invoke(inst1, "i32RemS", Int.MIN_VALUE, -1))
        assertThrows<ComponentTrapException> { loader.invoke(inst1, "i64DivS", Long.MIN_VALUE, -1L) }

        assertThrows<ComponentTrapException> { loader.invoke(inst1, "truncF32S", Float.NaN) }
        assertThrows<ComponentTrapException> { loader.invoke(inst1, "truncF32S", 2147483648.0f) }
        assertEquals(Int.MIN_VALUE, loader.invoke(inst1, "truncF32S", -2147483648.0f))
        assertThrows<ComponentTrapException> { loader.invoke(inst1, "truncF64U", -1.0) }
        assertEquals(-1L shl 11, loader.invoke(inst1, "truncF64U", 18446744073709551616.0 - 2048.0))

        // NaN bit pattern preservation (negative signaling NaN)
        val nanBits = 0xFF80_1234.toInt()
        val outNan = loader.invoke(inst1, "nanPreserve", java.lang.Float.intBitsToFloat(nanBits)) as Float
        assertEquals(nanBits, java.lang.Float.floatToRawIntBits(outNan))

        // LinearMemory growth visible across callee without stale caching
        assertEquals(144, loader.invoke(inst1, "growVisible", 0))

        // Separate instances do not share mutable state (globals / linear memory)
        val mv1 = loader.invoke(inst1, "multiVal")!!
        val mv2 = loader.invoke(inst2, "multiVal")!!
        val mvClass = mv1.javaClass
        assertEquals(45, mvClass.getField("v0").getInt(mv1))
        assertEquals(1234567890123L, mvClass.getField("v1").getLong(mv1))
        assertEquals(2.5f, mvClass.getField("v2").getFloat(mv1))
        assertEquals(45, mvClass.getField("v0").getInt(mv2)) // inst2 still 45!
        val mv1Again = loader.invoke(inst1, "multiVal")!!
        assertEquals(46, mvClass.getField("v0").getInt(mv1Again))

        // Memory 1 initialized from fixed binary data resource path
        val m1 = loader.exportedMemory(inst1, "m1")
        assertEquals("hello-mem1", m1.readBytes(16, 10).decodeToString())

        // br_table unwind
        assertEquals(11, loader.invoke(inst1, "brTableEdge", 0))
        assertEquals(22, loader.invoke(inst1, "brTableEdge", 1))
        assertEquals(11, loader.invoke(inst1, "brTableEdge", 99))
    }

    @Test
    fun `two-level tableswitch splits call_indirect across 2000 functions and validates cross-module signatures`() {
        val count = 2_000
        val bodies = (0 until count).map { i ->
            // fn i: (x: i32) -> x + i * 3
            codeBody(emptyList(), listOf(0x20, 0x00, 0x41) + sleb((i * 3).toLong()) + listOf(0x6A))
        } + listOf(
            // dispatcher test caller fn count: (arg, elemIdx) -> call_indirect(type 0)
            codeBody(emptyList(), listOf(0x20, 0x00, 0x20, 0x01, 0x11, 0x00, 0x00)),
            // signature mismatch caller fn count+1: (elemIdx) -> call_indirect(type 2: () -> ())
            codeBody(emptyList(), listOf(0x20, 0x00, 0x11, 0x02, 0x00)),
        )
        val funcTypes = List(count) { 0 } + listOf(1, 3)
        val mod = wasmModule(
            1 to typeSection(
                funcType(listOf(I32), listOf(I32)),
                funcType(listOf(I32, I32), listOf(I32)),
                funcType(emptyList(), emptyList()),
                funcType(listOf(I32), emptyList()),
            ),
            3 to funcSection(*funcTypes.toIntArray()),
            4 to tableSection(funcrefTable(count + 2)),
            7 to exportSection(
                "callAt" to (0x00 to count),
                "callMismatch" to (0x00 to count + 1),
                "tab" to (0x01 to 0),
            ),
            9 to elementSection(
                // active elem segment offset 0 with func indices 0..1999 (all 2000 functions)
                listOf(0x00, 0x41, 0x00, 0x0B) + uleb(count) + (0 until count).flatMap { uleb(it) },
            ),
            10 to codeSection(*bodies.toTypedArray()),
        )

        val ir = ChicoryWasmAdapter.convert(mod, moduleIndex = 0)
        val compiled = AotCoreCompiler.compile(ir, "wasm2kt.test.bigtbl", "Core0")
        val report = AotCoreCompiler.verifyAll(compiled)
        assertEquals(0, compiled.stats.interpretedFunctions)
        assertEquals(0, report.artOversizedMethods)
        assertTrue(
            report.maxMethodCodeBytes <= 8_000,
            "Max method in 2000-func dispatch module was ${report.maxMethodCodeBytes} (${report.maxMethodName})",
        )

        val loader = CompiledModuleLoader(compiled)
        val inst = loader.instantiate()
        assertEquals(10, loader.invoke(inst, "callAt", 10, 0))
        assertEquals(10 + 127 * 3, loader.invoke(inst, "callAt", 10, 127))
        assertEquals(10 + 128 * 3, loader.invoke(inst, "callAt", 10, 128))
        assertEquals(10 + 1000 * 3, loader.invoke(inst, "callAt", 10, 1000))
        assertEquals(10 + 1999 * 3, loader.invoke(inst, "callAt", 10, 1999))
        assertThrows<ComponentTrapException> { loader.invoke(inst, "callAt", 10, count) } // uninitialized slot
        assertThrows<ComponentTrapException> { loader.invoke(inst, "callAt", 10, count + 50) } // OOB
        assertThrows<ComponentTrapException> { loader.invoke(inst, "callMismatch", 0) } // signature mismatch

        // Cross-module host trampoline & foreign CoreModuleInstance via shared FuncTable
        val tab = loader.exportedTable<FuncRef>(inst, "tab")
        tab.registerHostTrampoline(count, "(I)I", HostTrampoline { args -> longArrayOf(args[0] * 11) })
        assertEquals(77, loader.invoke(inst, "callAt", 7, count))

        val foreignMod = wasmModule(
            1 to typeSection(funcType(listOf(I32), listOf(I32))),
            3 to funcSection(0),
            7 to exportSection("f" to (0x00 to 0)),
            10 to codeSection(codeBody(emptyList(), listOf(0x20, 0x00, 0x41, 0x05, 0x6A))),
        )
        val foreignCompiled = AotCoreCompiler.compile(ChicoryWasmAdapter.convert(foreignMod, 1), "wasm2kt.test.foreign", "Core1")
        AotCoreCompiler.verifyAll(foreignCompiled)
        val foreignLoader = CompiledModuleLoader(foreignCompiled)
        val foreignInst = foreignLoader.instantiate()
        tab.set(count + 1, FuncRef.core(foreignInst, 0, "(I)I"))
        assertEquals(15, loader.invoke(inst, "callAt", 10, count + 1))

        // Regression (M1): FuncRef.Host sharing owner === inst & funcIndex must still dispatch via HostTrampoline
        val sameOwnerHost = FuncRef.host(
            signature = "(I)I",
            trampoline = HostTrampoline { args -> longArrayOf(args[0] * 100L) },
            owner = inst,
            funcIndex = 0,
        )
        tab.set(count, sameOwnerHost)
        assertEquals(700, loader.invoke(inst, "callAt", 7, count))
    }

    @Test
    fun `pre-emission splitter handles over-70KB function with over 300 locals and LineNumberTable`() {
        // Function 0: (x: i32, depth: i32) -> i32
        // 320 locals (> 350 JVM slots with i64s), huge straight-line + nested if/loop body > 70 KB JVM bytecode,
        // conditional local writes, external br/return inside nested loops, and recursive self-call.
        val i32Locals = 260
        val i64Locals = 60
        val insns = mutableListOf<Int>()
        // Initialize a spread of locals so liveIn/liveOut spans > 255 slots!
        for (l in 2 until 2 + i32Locals) {
            insns += listOf(0x20, 0x00, 0x41) + sleb((l % 17).toLong()) + listOf(0x6A, 0x21) + uleb(l)
        }
        for (idx in 0 until i64Locals) {
            val l = 2 + i32Locals + idx
            insns += listOf(0x42) + sleb((idx + 1).toLong()) + listOf(0x21) + uleb(l)
        }

        // Loop + outer block + if with early br / return and 1600 repeating basic blocks of math (~75 KB JVM bytecode)
        insns += listOf(0x02, 0x40) // block void
        insns += listOf(0x20, 0x01, 0x45, 0x04, 0x40) // if depth == 0
        repeat(1_800) { step ->
            val targetLocal = 2 + (step % 250)
            val auxLocal = 2 + ((step * 7 + 3) % 250)
            insns += listOf(0x20) + uleb(targetLocal)
            insns += listOf(0x20) + uleb(auxLocal)
            insns += listOf(0x6A, 0x41, 0x01, 0x6A, 0x21) + uleb(targetLocal)
            if (step % 200 == 0) {
                // Conditional local write + outer br edge
                insns += listOf(0x20, 0x00, 0x41) + sleb(-999) + listOf(0x46, 0x04, 0x40) // if x == -999
                insns += listOf(0x41, 0x2A, 0x0F) // return 42!
                insns += listOf(0x0B)
            }
        }
        // Touch i64 locals inside main body so they remain live across splits
        for (idx in 0 until i64Locals) {
            val l = 2 + i32Locals + idx
            insns += listOf(0x20) + uleb(l)
            insns += listOf(0x42, 0x01, 0x7C, 0x21) + uleb(l)
        }
        insns += listOf(0x0B) // end if depth == 0
        insns += listOf(0x0B) // end block

        // If depth > 0, recursively call self(x, depth - 1) and add result
        insns += listOf(0x20, 0x01, 0x41, 0x00, 0x4A, 0x04, 0x7F) // if depth > 0 -> i32
        insns += listOf(0x20, 0x00, 0x20, 0x01, 0x41, 0x01, 0x6B, 0x10, 0x00, 0x41, 0x01, 0x6A) // call 0(x, depth-1) + 1
        insns += listOf(0x05) // else
        insns += listOf(0x20, 0x02, 0x20) + uleb(2 + 249) + listOf(0x6A) // local[2] + local[251]
        insns += listOf(0x20) + uleb(2 + i32Locals) + listOf(0xA7, 0x6A) // + i32.wrap(i64_0)
        insns += listOf(0x0B) // end if

        val mod = wasmModule(
            1 to typeSection(funcType(listOf(I32, I32), listOf(I32))),
            3 to funcSection(0),
            7 to exportSection("big" to (0x00 to 0)),
            10 to codeSection(codeBody(listOf(i32Locals to I32, i64Locals to I64), insns)),
        )

        val ir = ChicoryWasmAdapter.convert(mod, moduleIndex = 0)
        val compiled = AotCoreCompiler.compile(ir, "wasm2kt.test.bigfn", "Core0")
        val report = AotCoreCompiler.verifyAll(compiled)
        assertEquals(0, compiled.stats.interpretedFunctions)
        assertEquals(0, report.artOversizedMethods)
        assertTrue(compiled.stats.generatedSplitHelpers >= 4, "Expected multiple pre-split helpers, got ${compiled.stats.generatedSplitHelpers}")
        assertTrue(report.maxMethodCodeBytes <= 8_000, "Max split method size=${report.maxMethodCodeBytes} (${report.maxMethodName})")

        // Verify LineNumberTable exists in FuncGroup_0
        val fgBytes = compiled.classes.getValue("wasm2kt/test/bigfn/Core0FuncGroup_0")
        val cn = ClassNode()
        ClassReader(fgBytes).accept(cn, 0)
        val hasLines = cn.methods.any { m ->
            var cur = m.instructions.first
            var found = false
            while (cur != null) {
                if (cur is LineNumberNode) found = true
                cur = cur.next
            }
            found
        }
        assertTrue(hasLines, "Expected LineNumberTable entries in generated FuncGroup_0")

        // Execute split + spilled + recursive calls and verify exact semantics
        val loader = CompiledModuleLoader(compiled)
        val inst = loader.instantiate()
        assertEquals(42, loader.invoke(inst, "big", -999, 0))
        val expectedBase = loader.invoke(inst, "big", 5, 0) as Int
        assertEquals(expectedBase + 2, loader.invoke(inst, "big", 5, 2))
    }

    @Test
    fun `handles wide parameter signatures exceeding 255 JVM slots and shared cross-module globals`() {
        val paramCount = 260
        val sumInsns = mutableListOf<Int>(0x41, 0x00)
        for (i in 0 until paramCount) {
            sumInsns += listOf(0x20) + uleb(i) + listOf(0x6A)
        }
        val modA = wasmModule(
            1 to typeSection(funcType(List(paramCount) { I32 }, listOf(I32))),
            3 to funcSection(0),
            6 to globalSection(globalDef(I32, true, listOf(0x41, 0x07, 0x0B))),
            7 to exportSection("sum260" to (0x00 to 0), "sharedG" to (0x03 to 0)),
            10 to codeSection(codeBody(emptyList(), sumInsns)),
        )
        val compiledA = AotCoreCompiler.compile(ChicoryWasmAdapter.convert(modA, 0), "wasm2kt.test.wide", "Core0")
        AotCoreCompiler.verifyAll(compiledA)
        val loaderA = CompiledModuleLoader(compiledA)
        val instA = loaderA.instantiate()
        val sumArgs = Array<Any?>(paramCount) { i -> i + 1 }
        val expectedSum = (1..paramCount).sum()
        assertEquals(expectedSum, loaderA.invoke(instA, "sum260", *sumArgs))

        val sharedCell = loaderA.exportedGlobalCell(instA, "sharedG") as I32Global
        assertEquals(7, sharedCell.value)

        // Module B imports sharedG from A and increments it.
        val modB = wasmModule(
            1 to typeSection(funcType(emptyList(), listOf(I32))),
            2 to importSection(globalImport("a", "sharedG", I32, mutable = true)),
            3 to funcSection(0),
            7 to exportSection("inc" to (0x00 to 0)),
            10 to codeSection(codeBody(emptyList(), listOf(0x23, 0x00, 0x41, 0x05, 0x6A, 0x24, 0x00, 0x23, 0x00))),
        )
        val compiledB = AotCoreCompiler.compile(ChicoryWasmAdapter.convert(modB, 1), "wasm2kt.test.wideB", "Core1")
        AotCoreCompiler.verifyAll(compiledB)
        val loaderB = CompiledModuleLoader(compiledB)
        val instB = loaderB.instantiate(sharedCell)
        assertEquals(12, loaderB.invoke(instB, "inc"))
        assertEquals(12, sharedCell.value)
    }

    @Test
    fun `compiles and instantiates table with u32 max limit 0xFFFFFFFF`() {
        val modBytes = wasmModule(
            1 to typeSection(funcType(emptyList(), listOf(I32))),
            3 to funcSection(0),
            4 to tableSection(listOf(FUNCREF, 0x01, 0x00, 0xFF, 0xFF, 0xFF, 0xFF, 0x0F)),
            7 to exportSection("tab" to (0x01 to 0), "sz" to (0x00 to 0)),
            10 to codeSection(codeBody(emptyList(), listOf(0xFC, 0x10, 0x00))),
        )
        val compiled = AotCoreCompiler.compile(ChicoryWasmAdapter.convert(modBytes, 0), "wasm2kt.test.tablemax", "Core0")
        AotCoreCompiler.verifyAll(compiled)
        val loader = CompiledModuleLoader(compiled)
        val inst = loader.instantiate()
        val tab = loader.exportedTable<FuncRef>(inst, "tab")
        assertEquals(WasmTable.MAX_TABLE_SIZE, tab.maxSize)
        assertEquals(0, loader.invoke(inst, "sz"))
    }

    @Test
    fun `emits InnerClasses attributes for Imports and multi-value tuple nested classes`(@TempDir tempDir: Path) {
        val modBytes = wasmModule(
            1 to typeSection(funcType(listOf(I32), listOf(I32, I64))),
            2 to importSection(strBytes("env") + strBytes("pair") + listOf(0x00, 0x00)),
            3 to funcSection(0),
            7 to exportSection("run" to (0x00 to 1)),
            10 to codeSection(codeBody(emptyList(), listOf(0x20, 0x00, 0x10, 0x00))),
        )
        val classesDir = tempDir.resolve("classes")
        val resDir = tempDir.resolve("res")
        val compiled = AotCoreCompiler.compileToDirectory(
            ChicoryWasmAdapter.convert(modBytes, 0),
            classesDir,
            resDir,
            "wasm2kt.test.inner",
            "Core0",
        )
        AotCoreCompiler.verifyAll(compiled)

        val instNode = ClassNode().also { ClassReader(compiled.classes.getValue("wasm2kt/test/inner/Core0Instance")).accept(it, 0) }
        val innerNames = instNode.innerClasses.map { it.name }.toSet()
        assertTrue("wasm2kt/test/inner/Core0Instance\$Imports" in innerNames)
        assertTrue("wasm2kt/test/inner/Core0Instance\$Result_IJ" in innerNames)

        val ktSrc = tempDir.resolve("Caller.kt")
        Files.writeString(
            ktSrc,
            """
            package wasm2kt.test.inner.caller
            import wasm2kt.test.inner.Core0Instance
            import wasm2kt.test.inner.Core0FuncGroup_0
            fun callIt(): Long {
                val imp = object : Core0Instance.Imports {
                    override fun imp_0(p0: Int): Core0Instance.Result_IJ =
                        Core0Instance.Result_IJ().apply { v0 = p0 + 1; v1 = p0.toLong() * 10L }
                }
                val inst = Core0Instance(imp)
                val res = Core0FuncGroup_0.func_1(5, inst)
                return res.v0.toLong() + res.v1
            }
            """.trimIndent(),
        )
        val outDir = tempDir.resolve("caller-classes")
        Files.createDirectories(outDir)
        val classpath = listOf(System.getProperty("java.class.path"), classesDir.toString())
            .joinToString(java.io.File.pathSeparator)
        val exit = org.jetbrains.kotlin.cli.jvm.K2JVMCompiler().exec(
            System.err,
            "-jvm-target", "17", "-no-stdlib",
            "-classpath", classpath,
            "-d", outDir.toString(),
            ktSrc.toString(),
        )
        assertEquals(org.jetbrains.kotlin.cli.common.ExitCode.OK, exit)
        val loader = java.net.URLClassLoader(arrayOf(outDir.toUri().toURL(), classesDir.toUri().toURL()), javaClass.classLoader)
        val result = loader.loadClass("wasm2kt.test.inner.caller.CallerKt").getDeclaredMethod("callIt").invoke(null) as Long
        assertEquals(56L, result)
    }

    // ---------------------------------------------------------------- Test helpers

    internal class CompiledModuleLoader(
        val compiled: CompiledAotModule,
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

        fun instantiate(vararg ctorArgs: Any?): Any {
            val cls = loadClass(compiled.instanceBinaryName)
            val ctor = cls.constructors.first { it.parameterCount == ctorArgs.size }
            return ctor.newInstance(*ctorArgs)
        }

        fun invoke(instance: Any, exportName: String, vararg args: Any?): Any? {
            val exp = compiled.exports.filterIsInstance<CompiledExport.Function>().single { it.name == exportName }
            val target = exp.target
            val ownerClass = loadClass(target.ownerInternalName.replace('/', '.'))
            val method = ownerClass.methods.single { it.name == target.methodName && it.parameterCount == args.size + 1 - target.overflowParamCount }
            val directCount = target.funcType.params.size - target.overflowParamCount
            if (target.overflowParamCount > 0) {
                val spillField = instance.javaClass.getField("spill").get(instance) as wasm2kt.runtime.aot.AotSpillFrame
                val i32s = intArrayOf(0)
                val i64s = intArrayOf(0)
                val f32s = intArrayOf(0)
                val f64s = intArrayOf(0)
                val refs = intArrayOf(0)
                for (i in directCount until target.funcType.params.size) {
                    val v = args[i]
                    when (target.funcType.params[i]) {
                        wasm2kt.tooling.ir.IrValType.I32 -> spillField.i32[i32s[0]++] = v as Int
                        wasm2kt.tooling.ir.IrValType.I64 -> spillField.i64[i64s[0]++] = v as Long
                        wasm2kt.tooling.ir.IrValType.F32 -> spillField.f32[f32s[0]++] = v as Float
                        wasm2kt.tooling.ir.IrValType.F64 -> spillField.f64[f64s[0]++] = v as Double
                        wasm2kt.tooling.ir.IrValType.FUNCREF, wasm2kt.tooling.ir.IrValType.EXTERNREF -> spillField.refs[refs[0]++] = v
                    }
                }
            }
            val callArgs = arrayOfNulls<Any?>(directCount + 1)
            for (i in 0 until directCount) callArgs[i] = args[i]
            callArgs[directCount] = instance
            return try {
                method.invoke(null, *callArgs)
            } catch (e: java.lang.reflect.InvocationTargetException) {
                throw e.targetException
            }
        }

        fun exportedMemory(instance: Any, name: String): LinearMemory {
            val exp = compiled.exports.filterIsInstance<CompiledExport.Memory>().single { it.name == name }
            return instance.javaClass.getField(exp.fieldName).get(instance) as LinearMemory
        }

        @Suppress("UNCHECKED_CAST")
        fun <T : Any> exportedTable(instance: Any, name: String): wasm2kt.runtime.aot.WasmTable<T> {
            val exp = compiled.exports.filterIsInstance<CompiledExport.Table>().single { it.name == name }
            return instance.javaClass.getField(exp.fieldName).get(instance) as wasm2kt.runtime.aot.WasmTable<T>
        }

        fun exportedGlobalCell(instance: Any, name: String): Any {
            val exp = compiled.exports.filterIsInstance<CompiledExport.Global>().single { it.name == name }
            return instance.javaClass.getField(exp.fieldName).get(instance)!!
        }
    }

    private fun coreModulesSorted(dir: Path): List<Pair<Int, Path>> {
        val corePattern = Regex("""core(\d+)\.wasm""")
        return Files.list(dir).use { stream ->
            stream.toList().mapNotNull { path ->
                val match = corePattern.matchEntire(path.name) ?: return@mapNotNull null
                match.groupValues[1].toInt() to path
            }.sortedBy { it.first }
        }
    }

    private fun sanitizePkg(name: String): String = name.replace('-', '_')

    private companion object {
        const val I32 = 0x7F
        const val I64 = 0x7E
        const val F32 = 0x7D
        const val F64 = 0x7C
        const val FUNCREF = 0x70
    }

    private fun uleb(v: Int): List<Int> {
        val out = mutableListOf<Int>()
        var x = v
        do {
            var b = x and 0x7F
            x = x ushr 7
            if (x != 0) b = b or 0x80
            out += b
        } while (x != 0)
        return out
    }

    private fun sleb(v: Long): List<Int> {
        val out = mutableListOf<Int>()
        var x = v
        var more = true
        while (more) {
            val b = (x and 0x7F).toInt()
            x = x shr 7
            val sign = (b and 0x40) != 0
            more = !((x == 0L && !sign) || (x == -1L && sign))
            out += if (more) (b or 0x80) else b
        }
        return out
    }

    private fun strBytes(s: String): List<Int> {
        val utf8 = s.toByteArray(Charsets.UTF_8)
        return uleb(utf8.size) + utf8.map { it.toInt() and 0xFF }
    }

    private fun f32LeBytes(rawBits: Int): List<Int> =
        (0 until 4).map { i -> (rawBits ushr (i * 8)) and 0xFF }

    private fun funcType(params: List<Int>, results: List<Int>): List<Int> =
        listOf(0x60) + uleb(params.size) + params + uleb(results.size) + results

    private fun typeSection(vararg types: List<Int>): List<Int> =
        uleb(types.size) + types.flatMap { it }

    private fun globalImport(module: String, name: String, valType: Int, mutable: Boolean): List<Int> =
        strBytes(module) + strBytes(name) + listOf(0x03, valType, if (mutable) 0x01 else 0x00)

    private fun importSection(vararg imports: List<Int>): List<Int> =
        uleb(imports.size) + imports.flatMap { it }

    private fun funcSection(vararg typeIndices: Int): List<Int> =
        uleb(typeIndices.size) + typeIndices.flatMap { uleb(it) }

    private fun funcrefTable(min: Int): List<Int> = listOf(FUNCREF, 0x00) + uleb(min)

    private fun tableSection(vararg tables: List<Int>): List<Int> =
        uleb(tables.size) + tables.flatMap { it }

    private fun memorySection(vararg entries: Pair<Int, Int>): List<Int> {
        val out = mutableListOf<Int>()
        var count = 0
        var i = 0
        while (i < entries.size) {
            val (flag, min) = entries[i]
            if (flag == 0x00) {
                out += listOf(0x00) + uleb(min)
                i += 1
            } else {
                val max = entries[i + 1].second
                out += listOf(flag) + uleb(min) + uleb(max)
                i += 2
            }
            count++
        }
        return uleb(count) + out
    }

    private fun globalDef(valType: Int, mutable: Boolean, initExprWithEnd: List<Int>): List<Int> =
        listOf(valType, if (mutable) 0x01 else 0x00) + initExprWithEnd

    private fun globalSection(vararg globals: List<Int>): List<Int> =
        uleb(globals.size) + globals.flatMap { it }

    private fun exportSection(vararg exports: Pair<String, Pair<Int, Int>>): List<Int> =
        uleb(exports.size) + exports.flatMap { (name, kindIdx) ->
            strBytes(name) + listOf(kindIdx.first) + uleb(kindIdx.second)
        }

    private fun elementSection(vararg segments: List<Int>): List<Int> =
        uleb(segments.size) + segments.flatMap { it }

    private fun activeData(memIndex: Int, offsetExprWithEnd: List<Int>, bytes: ByteArray): List<Int> {
        val header = if (memIndex == 0) {
            listOf(0x00) + offsetExprWithEnd
        } else {
            listOf(0x02) + uleb(memIndex) + offsetExprWithEnd
        }
        return header + uleb(bytes.size) + bytes.map { it.toInt() and 0xFF }
    }

    private fun dataSection(vararg segments: List<Int>): List<Int> =
        uleb(segments.size) + segments.flatMap { it }

    private fun codeBody(locals: List<Pair<Int, Int>>, insns: List<Int>): List<Int> {
        val b = mutableListOf<Int>()
        b += uleb(locals.size)
        for ((count, vt) in locals) {
            b += uleb(count)
            b += vt
        }
        b += insns
        b += 0x0B
        return uleb(b.size) + b
    }

    private fun codeSection(vararg bodies: List<Int>): List<Int> =
        uleb(bodies.size) + bodies.flatMap { it }

    private fun wasmModule(vararg sections: Pair<Int, List<Int>>): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(byteArrayOf(0x00, 0x61, 0x73, 0x6D, 0x01, 0x00, 0x00, 0x00))
        for ((id, body) in sections) {
            out.write(id)
            for (b in uleb(body.size)) out.write(b)
            for (b in body) out.write(b)
        }
        return out.toByteArray()
    }

    @Test
    fun `emitRawCallDispatch implements RawCallableCoreModule for imported and defined functions including floats and multi-value`() {
        val funcImp = strBytes("host") + strBytes("inc") + listOf(0x00) + uleb(0)
        val mod = wasmModule(
            1 to typeSection(
                funcType(listOf(I32), listOf(I32)),           // type 0: imported i32->i32
                funcType(listOf(F32, F64), listOf(F64)),      // type 1: float/double arithmetic
                funcType(emptyList(), emptyList()),           // type 2: void
                funcType(listOf(I32), listOf(I32, I64)),      // type 3: multi-value
            ),
            2 to importSection(funcImp),
            3 to funcSection(1, 2, 3),
            10 to codeSection(
                // func 1 (def 0): f32.promote_f64 + f64
                codeBody(emptyList(), listOf(0x20, 0x00, 0xBB, 0x20, 0x01, 0xA0)),
                // func 2 (def 1): nop void
                codeBody(emptyList(), listOf(0x01)),
                // func 3 (def 2): (x) -> (call $inc(x), i64.extend_i32_s(x) * 2)
                codeBody(
                    emptyList(),
                    listOf(0x20, 0x00, 0x10, 0x00, 0x20, 0x00, 0xAC, 0x42, 0x02, 0x7E),
                ),
            ),
        )
        val ir = ChicoryWasmAdapter.convert(mod, moduleIndex = 0)

        // Default options do not implement RawCallableCoreModule.
        val defaultCompiled = AotCoreCompiler.compile(ir, "wasm2kt.test.noraw", "Core0")
        val defaultLoader = CompiledModuleLoader(defaultCompiled)
        val defaultImportsIface = defaultLoader.loadClass("wasm2kt.test.noraw.Core0Instance\$Imports")
        val noopProxy = java.lang.reflect.Proxy.newProxyInstance(defaultLoader, arrayOf(defaultImportsIface)) { _, _, args ->
            (args!![0] as Int) + 1
        }
        val defaultInst = defaultLoader.instantiate(noopProxy, arrayOf(FuncRef.host("(I)I", HostTrampoline { a -> longArrayOf(a[0] + 1) })))
        assertTrue(defaultInst !is wasm2kt.runtime.aot.RawCallableCoreModule)

        // emitRawCallDispatch = true implements RawCallableCoreModule and dispatches all function indices.
        val rawCompiled = AotCoreCompiler.compile(
            ir,
            "wasm2kt.test.raw",
            "Core0",
            options = AotCompileOptions(emitRawCallDispatch = true),
        )
        AotCoreCompiler.verifyAll(rawCompiled)
        val rawLoader = CompiledModuleLoader(rawCompiled)
        val rawImportsIface = rawLoader.loadClass("wasm2kt.test.raw.Core0Instance\$Imports")
        val incProxy = java.lang.reflect.Proxy.newProxyInstance(rawLoader, arrayOf(rawImportsIface)) { _, _, args ->
            (args!![0] as Int) + 10
        }
        val rawInst = rawLoader.instantiate(incProxy, arrayOf(FuncRef.host("(I)I", HostTrampoline { a -> longArrayOf(a[0] + 10) })))
        val rawCallable = rawInst as wasm2kt.runtime.aot.RawCallableCoreModule

        // func 0: imported i32 -> i32
        assertEquals(listOf(15L), rawCallable.invokeRaw(0, longArrayOf(5L))!!.toList())
        // func 1: (f32, f64) -> f64
        val f32Bits = java.lang.Float.floatToRawIntBits(1.5f).toLong()
        val f64Bits = java.lang.Double.doubleToRawLongBits(2.25)
        val resF64 = java.lang.Double.longBitsToDouble(rawCallable.invokeRaw(1, longArrayOf(f32Bits, f64Bits))!!.single())
        assertEquals(3.75, resF64)
        // func 2: void
        assertEquals(null, rawCallable.invokeRaw(2, LongArray(0)))
        // func 3: multi-value (i32, i64)
        assertEquals(listOf(17L, 14L), rawCallable.invokeRaw(3, longArrayOf(7L))!!.toList())
        // Out of bounds index traps
        assertThrows<ComponentTrapException> { rawCallable.invokeRaw(99, LongArray(0)) }
    }

    @Test
    fun `specializes fixed-size memories in bytecode and keeps growable memories on LinearMemory`() {
        // Helper: check if Core0Instance contains mem_0_data and FuncGroup_0 calls AotOps with [B.
        fun inspectMemoryLowering(compiled: CompiledAotModule): Pair<Boolean, Set<String>> {
            val instNode = ClassNode()
            ClassReader(compiled.classes.getValue(compiled.instanceInternalName)).accept(instNode, 0)
            val hasDataField = instNode.fields.any { it.name == "mem_0_data" && it.desc == "[B" }

            val descs = LinkedHashSet<String>()
            for ((name, bytes) in compiled.classes) {
                if (!name.contains("FuncGroup_")) continue
                val cn = ClassNode()
                ClassReader(bytes).accept(cn, 0)
                for (mn in cn.methods) {
                    var insn = mn.instructions.first
                    while (insn != null) {
                        if (insn is org.objectweb.asm.tree.MethodInsnNode && insn.owner == AotNames.OPS_INTERNAL) {
                            descs += "${insn.name}${insn.desc}"
                        }
                        insn = insn.next
                    }
                }
            }
            return hasDataField to descs
        }

        // 1. Non-exported memory without memory.grow -> specialized to mem_0_data ([B) + constant memory.size
        val fixedPrivateMod = wasmModule(
            1 to typeSection(funcType(listOf(I32, I32), listOf(I32))),
            3 to funcSection(0),
            5 to memorySection(0x00 to 1),
            7 to exportSection("rw" to (0x00 to 0)),
            10 to codeSection(
                codeBody(
                    emptyList(),
                    // store(0, x); load(0) + memory.size()
                    listOf(0x41, 0x00, 0x20, 0x00, 0x36, 0x02, 0x00, 0x41, 0x00, 0x28, 0x02, 0x00, 0x3F, 0x00, 0x6A),
                ),
            ),
        )
        val compiledPrivate = AotCoreCompiler.compile(ChicoryWasmAdapter.convert(fixedPrivateMod, 0), "wasm2kt.test.memfixedpriv", "Core0")
        AotCoreCompiler.verifyAll(compiledPrivate)
        val (privHasField, privOps) = inspectMemoryLowering(compiledPrivate)
        assertTrue(privHasField, "Expected mem_0_data field for non-exported non-growing memory")
        assertTrue(privOps.contains("storeI32(II[B)V"), "Expected ByteArray storeI32, got $privOps")
        assertTrue(privOps.contains("loadI32(I[B)I"), "Expected ByteArray loadI32, got $privOps")
        val privLoader = CompiledModuleLoader(compiledPrivate)
        val privInst = privLoader.instantiate()
        assertEquals(42 + 1, privLoader.invoke(privInst, "rw", 42, 0))

        // 2. Exported memory with maxPages == initialPages (even with memory.grow insn) -> specialized
        val fixedMaxMod = wasmModule(
            1 to typeSection(funcType(listOf(I32), listOf(I32))),
            3 to funcSection(0),
            5 to memorySection(0x01 to 2, 0x00 to 2),
            7 to exportSection("tryGrow" to (0x00 to 0), "memory" to (0x02 to 0)),
            10 to codeSection(
                codeBody(
                    emptyList(),
                    // store(0, 77); r = memory.grow(arg0); return load(0) + r
                    listOf(0x41, 0x00, 0x41) + sleb(77L) + listOf(0x36, 0x02, 0x00, 0x20, 0x00, 0x40, 0x00, 0x41, 0x00, 0x28, 0x02, 0x00, 0x6A),
                ),
            ),
        )
        val compiledFixedMax = AotCoreCompiler.compile(ChicoryWasmAdapter.convert(fixedMaxMod, 0), "wasm2kt.test.memfixedmax", "Core0")
        AotCoreCompiler.verifyAll(compiledFixedMax)
        val (maxHasField, maxOps) = inspectMemoryLowering(compiledFixedMax)
        assertTrue(maxHasField, "Expected mem_0_data when maxPages == initialPages")
        assertTrue(maxOps.contains("loadI32(I[B)I"))
        val maxLoader = CompiledModuleLoader(compiledFixedMax)
        val maxInst = maxLoader.instantiate()
        assertEquals(77 + 2, maxLoader.invoke(maxInst, "tryGrow", 0))
        assertEquals(77 - 1, maxLoader.invoke(maxInst, "tryGrow", 1))

        // 3. Exported growable memory (maxPages != initialPages) -> stays on LinearMemory
        val exportedGrowableMod = wasmModule(
            1 to typeSection(funcType(listOf(I32), listOf(I32))),
            3 to funcSection(0),
            5 to memorySection(0x01 to 1, 0x00 to 4),
            7 to exportSection("readAt" to (0x00 to 0), "memory" to (0x02 to 0)),
            10 to codeSection(codeBody(emptyList(), listOf(0x20, 0x00, 0x28, 0x02, 0x00))),
        )
        val compiledExpGrowable = AotCoreCompiler.compile(ChicoryWasmAdapter.convert(exportedGrowableMod, 0), "wasm2kt.test.memexpgrow", "Core0")
        AotCoreCompiler.verifyAll(compiledExpGrowable)
        val (expHasField, expOps) = inspectMemoryLowering(compiledExpGrowable)
        assertFalse(expHasField, "Exported growable memory must not specialize without component-wide proof")
        assertTrue(expOps.contains("loadI32(I${AotNames.LINEAR_MEMORY_DESC})I"))

        // 4. Module with memory.grow -> stays on LinearMemory and sees post-grow backing array
        val growableMod = wasmModule(
            1 to typeSection(funcType(listOf(I32), listOf(I32))),
            3 to funcSection(0),
            5 to memorySection(0x01 to 1, 0x00 to 4),
            7 to exportSection("growWriteRead" to (0x00 to 0)),
            10 to codeSection(
                codeBody(
                    emptyList(),
                    // old = memory.grow(arg0); store(65536, 99); return load(65536) + old
                    listOf(
                        0x20, 0x00, 0x40, 0x00,
                        0x41, 0x80, 0x80, 0x04, 0x41) + sleb(99L) + listOf(0x36, 0x02, 0x00,
                        0x41, 0x80, 0x80, 0x04, 0x28, 0x02, 0x00,
                        0x6A,
                    ),
                ),
            ),
        )
        val compiledGrowable = AotCoreCompiler.compile(ChicoryWasmAdapter.convert(growableMod, 0), "wasm2kt.test.memgrow", "Core0")
        AotCoreCompiler.verifyAll(compiledGrowable)
        val (growHasField, growOps) = inspectMemoryLowering(compiledGrowable)
        assertFalse(growHasField, "Growable memory must not emit mem_0_data")
        assertTrue(growOps.contains("loadI32(I${AotNames.LINEAR_MEMORY_DESC})I"))
        val growLoader = CompiledModuleLoader(compiledGrowable)
        val growInst = growLoader.instantiate()
        assertEquals(99 + 1, growLoader.invoke(growInst, "growWriteRead", 1))
    }

    @Test
    fun `AotComponentCompiler resolves component-wide fixed-size and growable shared memories`(@TempDir tempDir: Path) {
        fun hasDataField(compiled: CompiledAotModule): Boolean {
            val cn = ClassNode()
            ClassReader(compiled.classes.getValue(compiled.instanceInternalName)).accept(cn, 0)
            return cn.fields.any { it.name == "mem_0_data" && it.desc == "[B" }
        }

        fun defMemMod(initialPages: Int, maxPages: Int?, withGrowOp: Boolean = false): ByteArray {
            val bodies = mutableListOf(
                codeBody(emptyList(), listOf(0x20, 0x00, 0x28, 0x02, 0x00)),
                codeBody(emptyList(), listOf(0x20, 0x00, 0x20, 0x01, 0x36, 0x02, 0x00)),
                codeBody(emptyList(), listOf(0x3F, 0x00)),
            )
            val funcTypes = mutableListOf(0, 1, 2)
            val exports = mutableListOf("load0" to (0x00 to 0), "store0" to (0x00 to 1), "size0" to (0x00 to 2), "memory" to (0x02 to 0))
            if (withGrowOp) {
                funcTypes += 0
                bodies += codeBody(emptyList(), listOf(0x20, 0x00, 0x40, 0x00))
                exports += "grow0" to (0x00 to 3)
            }
            val memSpec = if (maxPages != null) listOf(0x01 to initialPages, 0x00 to maxPages) else listOf(0x00 to initialPages)
            return wasmModule(
                1 to typeSection(
                    funcType(listOf(I32), listOf(I32)),
                    funcType(listOf(I32, I32), emptyList()),
                    funcType(emptyList(), listOf(I32)),
                ),
                3 to funcSection(*funcTypes.toIntArray()),
                5 to memorySection(*memSpec.toTypedArray()),
                7 to exportSection(*exports.toTypedArray()),
                10 to codeSection(*bodies.toTypedArray()),
            )
        }

        fun impMemMod(reexportMemory: Boolean = false, withGrowOp: Boolean = false): ByteArray {
            val funcTypes = mutableListOf(0, 1, 2)
            val bodies = mutableListOf(
                codeBody(emptyList(), listOf(0x20, 0x00, 0x28, 0x02, 0x00)),
                codeBody(emptyList(), listOf(0x20, 0x00, 0x20, 0x01, 0x36, 0x02, 0x00)),
                codeBody(emptyList(), listOf(0x3F, 0x00)),
            )
            val exports = mutableListOf("load1" to (0x00 to 0), "store1" to (0x00 to 1), "size1" to (0x00 to 2))
            if (reexportMemory) exports += "memory" to (0x02 to 0)
            if (withGrowOp) {
                funcTypes += 0
                bodies += codeBody(emptyList(), listOf(0x20, 0x00, 0x40, 0x00))
                exports += "grow1" to (0x00 to 3)
            }
            return wasmModule(
                1 to typeSection(
                    funcType(listOf(I32), listOf(I32)),
                    funcType(listOf(I32, I32), emptyList()),
                    funcType(emptyList(), listOf(I32)),
                ),
                2 to importSection(strBytes("m") + strBytes("memory") + listOf(0x02, 0x00, 0x01)),
                3 to funcSection(*funcTypes.toIntArray()),
                7 to exportSection(*exports.toTypedArray()),
                10 to codeSection(*bodies.toTypedArray()),
            )
        }

        fun writePlan(dir: Path, modules: List<Pair<String, ByteArray>>, modulesJson: String, initsJson: String) {
            Files.createDirectories(dir)
            for ((name, bytes) in modules) Files.write(dir.resolve(name), bytes)
            Files.writeString(
                dir.resolve("plan.json"),
                """
                {
                  "version": 6,
                  "modules": $modulesJson,
                  "initializers": $initsJson,
                  "trampolines": [],
                  "options": [],
                  "imports": [],
                  "resourceTables": [],
                  "streamTables": [],
                  "futureTables": [],
                  "errorContextTables": [],
                  "exports": []
                }
                """.trimIndent(),
            )
        }

        // 1. Shared fixed memory across exporter & importer: compiles with mem_0_data AND aliases at runtime
        val fixedDir = tempDir.resolve("comp-fixed")
        writePlan(
            fixedDir,
            listOf("core0.wasm" to defMemMod(1, 4), "core1.wasm" to impMemMod()),
            """
            [
              {"index": 0, "file": "core0.wasm", "imports": []},
              {"index": 1, "file": "core1.wasm", "imports": [{"module": "m", "name": "memory", "kind": "memory"}]}
            ]
            """,
            """
            [
              {"op": "instantiate", "instance": 0, "module": 0, "args": []},
              {"op": "instantiate", "instance": 1, "module": 1, "args": [
                {"module": "m", "name": "memory", "def": {"kind": "export", "instance": 0, "name": "memory"}}
              ]}
            ]
            """,
        )
        val fixedComp = AotComponentCompiler.compileInMemory(fixedDir, "wasm2kt.test.compfixed")
        AotCoreCompiler.verifyAll(fixedComp.modules.getValue(0))
        AotCoreCompiler.verifyAll(fixedComp.modules.getValue(1))
        assertTrue(hasDataField(fixedComp.modules.getValue(0)), "core0 exported memory never grown in component must specialize")
        assertTrue(hasDataField(fixedComp.modules.getValue(1)), "core1 imported fixed memory must specialize")

        // Execute both compiled instances with shared LinearMemory to verify bidirectional visibility & memory.size
        val l0 = CompiledModuleLoader(fixedComp.modules.getValue(0))
        val l1 = CompiledModuleLoader(fixedComp.modules.getValue(1))
        val i0 = l0.instantiate()
        val sharedMem = i0.javaClass.getField(AotNames.memoryFieldName(0)).get(i0)
        val i1 = l1.instantiate(sharedMem)
        l0.invoke(i0, "store0", 16, 0x12345678)
        assertEquals(0x12345678, l1.invoke(i1, "load1", 16))
        l1.invoke(i1, "store1", 32, -987654)
        assertEquals(-987654, l0.invoke(i0, "load0", 32))
        assertEquals(1, l0.invoke(i0, "size0"))
        assertEquals(1, l1.invoke(i1, "size1"))

        // 2. Shared memory grown by importer disables specialization in both modules
        val growDir = tempDir.resolve("comp-grow")
        writePlan(
            growDir,
            listOf("core0.wasm" to defMemMod(1, 4), "core1.wasm" to impMemMod(withGrowOp = true)),
            """
            [
              {"index": 0, "file": "core0.wasm", "imports": []},
              {"index": 1, "file": "core1.wasm", "imports": [{"module": "m", "name": "memory", "kind": "memory"}]}
            ]
            """,
            """
            [
              {"op": "instantiate", "instance": 0, "module": 0, "args": []},
              {"op": "instantiate", "instance": 1, "module": 1, "args": [
                {"module": "m", "name": "memory", "def": {"kind": "export", "instance": 0, "name": "memory"}}
              ]}
            ]
            """,
        )
        val growComp = AotComponentCompiler.compileInMemory(growDir, "wasm2kt.test.compgrow")
        AotCoreCompiler.verifyAll(growComp.modules.getValue(0))
        AotCoreCompiler.verifyAll(growComp.modules.getValue(1))
        assertFalse(hasDataField(growComp.modules.getValue(0)), "core0 memory grown by core1 must not specialize")
        assertFalse(hasDataField(growComp.modules.getValue(1)), "core1 memory grown by core1 must not specialize")

        // 3. Same importer module bound to two instances with DIFFERENT page counts disables specialization on importer
        val diffPagesDir = tempDir.resolve("comp-diff-pages")
        writePlan(
            diffPagesDir,
            listOf("core0.wasm" to defMemMod(1, 1), "core1.wasm" to defMemMod(2, 2), "core2.wasm" to impMemMod()),
            """
            [
              {"index": 0, "file": "core0.wasm", "imports": []},
              {"index": 1, "file": "core1.wasm", "imports": []},
              {"index": 2, "file": "core2.wasm", "imports": [{"module": "m", "name": "memory", "kind": "memory"}]}
            ]
            """,
            """
            [
              {"op": "instantiate", "instance": 0, "module": 0, "args": []},
              {"op": "instantiate", "instance": 1, "module": 1, "args": []},
              {"op": "instantiate", "instance": 2, "module": 2, "args": [
                {"module": "m", "name": "memory", "def": {"kind": "export", "instance": 0, "name": "memory"}}
              ]},
              {"op": "instantiate", "instance": 3, "module": 2, "args": [
                {"module": "m", "name": "memory", "def": {"kind": "export", "instance": 1, "name": "memory"}}
              ]}
            ]
            """,
        )
        val diffPagesComp = AotComponentCompiler.compileInMemory(diffPagesDir, "wasm2kt.test.compdiff")
        assertTrue(hasDataField(diffPagesComp.modules.getValue(0)))
        assertTrue(hasDataField(diffPagesComp.modules.getValue(1)))
        assertFalse(hasDataField(diffPagesComp.modules.getValue(2)), "distinctPages.size > 1 must disable importer specialization")

        // 4. Same importer slot bound to one fixed and one growable memory disables specialization on importer
        val mixedDir = tempDir.resolve("comp-mixed")
        writePlan(
            mixedDir,
            listOf("core0.wasm" to defMemMod(1, 1), "core1.wasm" to defMemMod(1, 4, withGrowOp = true), "core2.wasm" to impMemMod()),
            """
            [
              {"index": 0, "file": "core0.wasm", "imports": []},
              {"index": 1, "file": "core1.wasm", "imports": []},
              {"index": 2, "file": "core2.wasm", "imports": [{"module": "m", "name": "memory", "kind": "memory"}]}
            ]
            """,
            """
            [
              {"op": "instantiate", "instance": 0, "module": 0, "args": []},
              {"op": "instantiate", "instance": 1, "module": 1, "args": []},
              {"op": "instantiate", "instance": 2, "module": 2, "args": [
                {"module": "m", "name": "memory", "def": {"kind": "export", "instance": 0, "name": "memory"}}
              ]},
              {"op": "instantiate", "instance": 3, "module": 2, "args": [
                {"module": "m", "name": "memory", "def": {"kind": "export", "instance": 1, "name": "memory"}}
              ]}
            ]
            """,
        )
        val mixedComp = AotComponentCompiler.compileInMemory(mixedDir, "wasm2kt.test.compmixed")
        assertTrue(hasDataField(mixedComp.modules.getValue(0)))
        assertFalse(hasDataField(mixedComp.modules.getValue(1)))
        assertFalse(hasDataField(mixedComp.modules.getValue(2)), "mixed fixed+growable import bindings must disable importer specialization")

        // 5. Re-exported memory chain (core0 -> core1 -> core2) + two consumers importing same memory
        val reexportGrowDir = tempDir.resolve("comp-reexport-grow")
        writePlan(
            reexportGrowDir,
            listOf(
                "core0.wasm" to defMemMod(1, 4),
                "core1.wasm" to impMemMod(reexportMemory = true),
                "core2.wasm" to impMemMod(withGrowOp = true),
            ),
            """
            [
              {"index": 0, "file": "core0.wasm", "imports": []},
              {"index": 1, "file": "core1.wasm", "imports": [{"module": "m", "name": "memory", "kind": "memory"}]},
              {"index": 2, "file": "core2.wasm", "imports": [{"module": "m", "name": "memory", "kind": "memory"}]}
            ]
            """,
            """
            [
              {"op": "instantiate", "instance": 0, "module": 0, "args": []},
              {"op": "instantiate", "instance": 1, "module": 1, "args": [
                {"module": "m", "name": "memory", "def": {"kind": "export", "instance": 0, "name": "memory"}}
              ]},
              {"op": "instantiate", "instance": 2, "module": 2, "args": [
                {"module": "m", "name": "memory", "def": {"kind": "export", "instance": 1, "name": "memory"}}
              ]}
            ]
            """,
        )
        val reexportGrowComp = AotComponentCompiler.compileInMemory(reexportGrowDir, "wasm2kt.test.compreexportgrow")
        assertFalse(hasDataField(reexportGrowComp.modules.getValue(0)), "growth downstream through re-export must disable exporter")
        assertFalse(hasDataField(reexportGrowComp.modules.getValue(1)), "growth downstream must disable middle re-exporter")
        assertFalse(hasDataField(reexportGrowComp.modules.getValue(2)))

        // 6. Memory with max == initial containing memory.grow + two fixed consumers stays specialized
        val fixedWithGrowOpDir = tempDir.resolve("comp-maxeq-growop")
        writePlan(
            fixedWithGrowOpDir,
            listOf(
                "core0.wasm" to defMemMod(1, 1),
                "core1.wasm" to impMemMod(),
                "core2.wasm" to impMemMod(withGrowOp = true),
            ),
            """
            [
              {"index": 0, "file": "core0.wasm", "imports": []},
              {"index": 1, "file": "core1.wasm", "imports": [{"module": "m", "name": "memory", "kind": "memory"}]},
              {"index": 2, "file": "core2.wasm", "imports": [{"module": "m", "name": "memory", "kind": "memory"}]}
            ]
            """,
            """
            [
              {"op": "instantiate", "instance": 0, "module": 0, "args": []},
              {"op": "instantiate", "instance": 1, "module": 1, "args": [
                {"module": "m", "name": "memory", "def": {"kind": "export", "instance": 0, "name": "memory"}}
              ]},
              {"op": "instantiate", "instance": 2, "module": 2, "args": [
                {"module": "m", "name": "memory", "def": {"kind": "export", "instance": 0, "name": "memory"}}
              ]}
            ]
            """,
        )
        val maxEqComp = AotComponentCompiler.compileInMemory(fixedWithGrowOpDir, "wasm2kt.test.compmaxeq")
        assertTrue(hasDataField(maxEqComp.modules.getValue(0)), "max == initial remains fixed despite memory.grow op")
        assertTrue(hasDataField(maxEqComp.modules.getValue(1)), "peer importer specializes")
        assertTrue(hasDataField(maxEqComp.modules.getValue(2)), "importer with failing memory.grow op stays specialized when max == initial")
    }

    @Test
    fun `loop backing-array and byteLength hoisting optimizes pure loops while preserving grow and call visibility`() {
        fun collectOpsAndMemCalls(compiled: CompiledAotModule): Pair<Set<String>, Set<String>> {
            val ops = LinkedHashSet<String>()
            val memCalls = LinkedHashSet<String>()
            for ((name, bytes) in compiled.classes) {
                if (!name.contains("FuncGroup_")) continue
                val cn = ClassNode()
                ClassReader(bytes).accept(cn, 0)
                for (mn in cn.methods) {
                    var insn = mn.instructions.first
                    while (insn != null) {
                        if (insn is org.objectweb.asm.tree.MethodInsnNode) {
                            when (insn.owner) {
                                AotNames.OPS_INTERNAL -> ops += "${insn.name}${insn.desc}"
                                AotNames.LINEAR_MEMORY_INTERNAL -> memCalls += "${insn.name}${insn.desc}"
                            }
                        }
                        insn = insn.next
                    }
                }
            }
            return ops to memCalls
        }

        // 1. Function grows memory BEFORE entering pure loop with block param (param i32) -> result i32:
        //    loop must hoist post-grow backingArray + byteLength, avoid LinearMemory.pages() inside loop,
        //    use Bounded ops, and trap beyond post-grow byteLength!
        val growThenLoopMod = wasmModule(
            1 to typeSection(
                funcType(listOf(I32), listOf(I32)),
            ),
            3 to funcSection(0),
            5 to memorySection(0x01 to 1, 0x00 to 4),
            7 to exportSection("growAndSum" to (0x00 to 0)),
            10 to codeSection(
                codeBody(
                    listOf(2 to I32),
                    listOf(
                        // grow by 1 page -> logical size becomes 131072, discard prev
                        0x41, 0x01, 0x40, 0x00, 0x1A,
                        // store(65536, 11), store(65540, 22) in second page
                        0x41, 0x80, 0x80, 0x04, 0x41, 0x0B, 0x36, 0x02, 0x00,
                        0x41, 0x84, 0x80, 0x04, 0x41, 0x16, 0x36, 0x02, 0x00,
                        // loop with initial param 0 on stack (type 0: (i32) -> i32)
                        0x41, 0x00,
                        0x03) + sleb(0L) + listOf(
                        0x22, 0x01, // tee local 1 (idx)
                        0x41, 0x04, 0x6C, // idx * 4
                        0x41, 0x80, 0x80, 0x04, 0x6A, // + 65536
                        0x28, 0x02, 0x00, // i32.load
                        0x3F, 0x00, // memory.size (uses hoisted lengthSlot >>> 16)
                        0x6A, // + pages
                        0x20, 0x02, 0x6A, // + sum
                        0x21, 0x02, // set sum
                        0x20, 0x01, 0x41, 0x01, 0x6A, // idx + 1
                        0x22, 0x01, // tee idx+1
                        0x20, 0x00, 0x49, // (idx+1) < count
                        0x04, 0x7F, // if (result i32)
                        0x20, 0x01, 0x0C, 0x01, // br 1 (loop start with param idx+1)
                        0x05,
                        0x20, 0x02, // else sum
                        0x0B,
                        0x0B, // end loop
                    ),
                ),
            ),
        )
        val compiledPureLoop = AotCoreCompiler.compile(ChicoryWasmAdapter.convert(growThenLoopMod, 0), "wasm2kt.test.hoistpure", "Core0")
        AotCoreCompiler.verifyAll(compiledPureLoop)
        val (pureOps, pureMemCalls) = collectOpsAndMemCalls(compiledPureLoop)
        assertTrue(pureOps.contains("loadI32Bounded(I[BI)I"), "Expected hoisted loop to use loadI32Bounded, got $pureOps")
        assertTrue(
            pureOps.contains("storeI32(II${AotNames.LINEAR_MEMORY_DESC})V"),
            "Function body containing memory.grow must keep pre-loop stores on LinearMemory, got $pureOps",
        )
        assertFalse(pureMemCalls.contains("pages()I"), "Hoisted pure loop must compute memory.size via lengthSlot without calling pages(), got $pureMemCalls")
        val pureLoader = CompiledModuleLoader(compiledPureLoop)
        val pureInst = pureLoader.instantiate()
        // 2 iterations on fresh 2-page memory: (11 + 2) + (22 + 2) = 37
        assertEquals(37, pureLoader.invoke(pureInst, "growAndSum", 2))
        // Exceeding post-grow byteLength inside the hoisted loop must still trap cleanly (new inst grows 1->2 pages = 131072 bytes; count 16385 reads offset 131072)
        val trapInst = pureLoader.instantiate()
        assertThrows<ComponentTrapException> { pureLoader.invoke(trapInst, "growAndSum", 16385) }

        // 1b. Pure growable function (no memory.grow or calls, >= 2 accesses) hoists at function level
        val pureFnMod = wasmModule(
            1 to typeSection(funcType(listOf(I32, I32), listOf(I32))),
            3 to funcSection(0),
            5 to memorySection(0x01 to 1, 0x00 to 4),
            7 to exportSection("writeTwiceSum" to (0x00 to 0), "memory" to (0x02 to 0)),
            10 to codeSection(
                codeBody(
                    emptyList(),
                    listOf(
                        0x20, 0x00, 0x41, 0x07, 0x36, 0x02, 0x00,
                        0x20, 0x01, 0x41, 0x09, 0x36, 0x02, 0x00,
                        0x20, 0x00, 0x28, 0x02, 0x00,
                        0x20, 0x01, 0x28, 0x02, 0x00,
                        0x6A,
                    ),
                ),
            ),
        )
        val compiledPureFn = AotCoreCompiler.compile(ChicoryWasmAdapter.convert(pureFnMod, 0), "wasm2kt.test.hoistfn", "Core0")
        AotCoreCompiler.verifyAll(compiledPureFn)
        val (pureFnOps, _) = collectOpsAndMemCalls(compiledPureFn)
        assertTrue(pureFnOps.contains("storeI32Bounded(II[BI)V"), "Expected function-level storeI32Bounded, got $pureFnOps")
        assertTrue(pureFnOps.contains("loadI32Bounded(I[BI)I"), "Expected function-level loadI32Bounded, got $pureFnOps")
        val pureFnLoader = CompiledModuleLoader(compiledPureFn)
        assertEquals(16, pureFnLoader.invoke(pureFnLoader.instantiate(), "writeTwiceSum", 0, 8))

        // 1c. Fixed-size pure loop uses non-Bounded ByteArray overload
        val fixedLoopMod = wasmModule(
            1 to typeSection(funcType(listOf(I32), listOf(I32))),
            3 to funcSection(0),
            5 to memorySection(0x01 to 1, 0x00 to 1),
            7 to exportSection("sumFixedLoop" to (0x00 to 0)),
            10 to codeSection(
                codeBody(
                    listOf(1 to I32),
                    listOf(
                        0x41, 0x00, 0x41, 0x2A, 0x36, 0x02, 0x00,
                        0x03, 0x40,
                        0x41, 0x00, 0x28, 0x02, 0x00, 0x20, 0x01, 0x6A, 0x21, 0x01,
                        0x20, 0x00, 0x41, 0x01, 0x6B, 0x22, 0x00, 0x0D, 0x00,
                        0x0B,
                        0x20, 0x01,
                    ),
                ),
            ),
        )
        val compiledFixedLoop = AotCoreCompiler.compile(ChicoryWasmAdapter.convert(fixedLoopMod, 0), "wasm2kt.test.hoistfixedloop", "Core0")
        AotCoreCompiler.verifyAll(compiledFixedLoop)
        val (fixedOps, _) = collectOpsAndMemCalls(compiledFixedLoop)
        assertTrue(fixedOps.contains("loadI32(I[B)I"), "Fixed-size pure loop must use ByteArray loadI32, got $fixedOps")
        assertFalse(fixedOps.contains("loadI32Bounded(I[BI)I"))
        val fixedLoader = CompiledModuleLoader(compiledFixedLoop)
        assertEquals(84, fixedLoader.invoke(fixedLoader.instantiate(), "sumFixedLoop", 2))

        // 1d. Nested loops (outer hoists -> inner reuses; outer has call -> pure inner hoists independently)
        val cleanNestedLoopMod = wasmModule(
            1 to typeSection(funcType(listOf(I32), listOf(I32)), funcType(emptyList(), emptyList())),
            3 to funcSection(0, 1),
            5 to memorySection(0x01 to 1, 0x00 to 4),
            7 to exportSection("outerCallInnerHoist" to (0x00 to 0), "memory" to (0x02 to 0)),
            10 to codeSection(
                codeBody(
                    listOf(1 to I32),
                    listOf(
                        0x41, 0x00, 0x41, 0x05, 0x36, 0x02, 0x00, // store(0, 5)
                        0x03, 0x40, // outer loop with call
                        0x10, 0x01, // call noop
                        0x41, 0x02, 0x21, 0x01, // i = 2
                        0x03, 0x40, // inner pure loop
                        0x41, 0x00, // addr 0
                        0x41, 0x00, 0x28, 0x02, 0x00, 0x41, 0x01, 0x6A, // load(0) + 1
                        0x36, 0x02, 0x00, // store(0, load(0)+1)
                        0x20, 0x01, 0x41, 0x01, 0x6B, 0x22, 0x01, 0x0D, 0x00,
                        0x0B, // end inner
                        0x20, 0x00, 0x41, 0x01, 0x6B, 0x22, 0x00, 0x0D, 0x00,
                        0x0B, // end outer
                        0x41, 0x00, 0x28, 0x02, 0x00,
                    ),
                ),
                codeBody(emptyList(), emptyList()),
            ),
        )
        val compiledNested = AotCoreCompiler.compile(ChicoryWasmAdapter.convert(cleanNestedLoopMod, 0), "wasm2kt.test.hoistnested", "Core0")
        AotCoreCompiler.verifyAll(compiledNested)
        val (nestedOps, _) = collectOpsAndMemCalls(compiledNested)
        assertTrue(nestedOps.contains("loadI32Bounded(I[BI)I"), "Pure inner loop inside calling outer loop must hoist, got $nestedOps")
        assertTrue(nestedOps.contains("loadI32(I${AotNames.LINEAR_MEMORY_DESC})I"), "Trailing load after call must stay on LinearMemory, got $nestedOps")
        val nestedLoader = CompiledModuleLoader(compiledNested)
        // initial 5 + 2*(inner 2 increments) = 9
        assertEquals(9, nestedLoader.invoke(nestedLoader.instantiate(), "outerCallInnerHoist", 2))

        // 2. Loop containing memory.grow directly must NOT hoist that memory; multi-memory keeps non-growing mem1 hoisted
        val cleanMultiMemGrowLoopMod = wasmModule(
            1 to typeSection(funcType(listOf(I32), listOf(I32))),
            3 to funcSection(0),
            5 to memorySection(0x01 to 1, 0x00 to 4, 0x01 to 1, 0x00 to 4),
            7 to exportSection("growInsideLoop" to (0x00 to 0), "mem1" to (0x02 to 1)),
            10 to codeSection(
                codeBody(
                    listOf(1 to I32),
                    listOf(
                        0x03, 0x40,
                        0x41, 0x01, 0x40, 0x00,
                        0x41, 0x80, 0x80, 0x04, 0x6C, // * 65536
                        0x22, 0x01,
                        0x41, 0x2A, 0x36, 0x02, 0x00, // store mem 0
                        0x20, 0x01, 0x28, 0x02, 0x00, 0x1A, // load mem 0, drop
                        0x41, 0x00, 0x28, 0x42, 0x01, 0x00, 0x1A, // load mem 1 (fixed=false -> Bounded!)
                        0x20, 0x00, 0x41, 0x01, 0x6B, 0x22, 0x00, 0x0D, 0x00,
                        0x0B,
                        0x3F, 0x00,
                    ),
                ),
            ),
        )
        val compiledGrowInLoop = AotCoreCompiler.compile(ChicoryWasmAdapter.convert(cleanMultiMemGrowLoopMod, 0), "wasm2kt.test.hoistgrow", "Core0")
        AotCoreCompiler.verifyAll(compiledGrowInLoop)
        val (growInLoopOps, _) = collectOpsAndMemCalls(compiledGrowInLoop)
        assertTrue(growInLoopOps.contains("loadI32(I${AotNames.LINEAR_MEMORY_DESC})I"), "Grown mem0 inside loop must not hoist")
        assertTrue(growInLoopOps.contains("loadI32Bounded(I[BI)I"), "Non-growing mem1 inside same loop must hoist")
        val growInLoopLoader = CompiledModuleLoader(compiledGrowInLoop)
        assertEquals(3, growInLoopLoader.invoke(growInLoopLoader.instantiate(), "growInsideLoop", 2))

        // 3. Loop containing call, call_indirect, or OutlinedCallNode must NOT hoist
        val callInLoopMod = wasmModule(
            1 to typeSection(funcType(emptyList(), listOf(I32)), funcType(listOf(I32), listOf(I32))),
            3 to funcSection(0, 1, 1),
            4 to tableSection(funcrefTable(1)),
            5 to memorySection(0x01 to 1, 0x00 to 4),
            7 to exportSection("callInLoop" to (0x00 to 1), "callIndirectInLoop" to (0x00 to 2)),
            9 to elementSection(listOf(0x00, 0x41, 0x00, 0x0B, 0x01, 0x00)),
            10 to codeSection(
                // func 0: old = memory.grow(1); return old * 65536
                codeBody(emptyList(), listOf(0x41, 0x01, 0x40, 0x00, 0x41, 0x80, 0x80, 0x04, 0x6C)),
                // func 1: loop calling func 0 via direct call
                codeBody(
                    listOf(1 to I32),
                    listOf(
                        0x03, 0x40,
                        0x10, 0x00, 0x22, 0x01,
                        0x41) + sleb(85L) + listOf(0x36, 0x02, 0x00,
                        0x20, 0x01, 0x28, 0x02, 0x00, 0x1A,
                        0x20, 0x00, 0x41, 0x01, 0x6B, 0x22, 0x00, 0x0D, 0x00,
                        0x0B,
                        0x20, 0x01, 0x28, 0x02, 0x00,
                    ),
                ),
                // func 2: loop calling func 0 via call_indirect (must NOT hoist!)
                codeBody(
                    listOf(1 to I32),
                    listOf(
                        0x03, 0x40,
                        0x41, 0x00, 0x11, 0x00, 0x00, 0x22, 0x01, // call_indirect type 0, table 0
                        0x41) + sleb(91L) + listOf(0x36, 0x02, 0x00,
                        0x20, 0x01, 0x28, 0x02, 0x00, 0x1A,
                        0x20, 0x00, 0x41, 0x01, 0x6B, 0x22, 0x00, 0x0D, 0x00,
                        0x0B,
                        0x20, 0x01, 0x28, 0x02, 0x00,
                    ),
                ),
            ),
        )
        val compiledCallInLoop = AotCoreCompiler.compile(ChicoryWasmAdapter.convert(callInLoopMod, 0), "wasm2kt.test.hoistcall", "Core0")
        AotCoreCompiler.verifyAll(compiledCallInLoop)
        val (callInLoopOps, _) = collectOpsAndMemCalls(compiledCallInLoop)
        assertTrue(callInLoopOps.contains("loadI32(I${AotNames.LINEAR_MEMORY_DESC})I"), "Loop with call / call_indirect must not hoist")
        assertFalse(callInLoopOps.contains("loadI32Bounded(I[BI)I"))
        val callLoader = CompiledModuleLoader(compiledCallInLoop)
        assertEquals(85, callLoader.invoke(callLoader.instantiate(), "callInLoop", 2))
        assertEquals(91, callLoader.invoke(callLoader.instantiate(), "callIndirectInLoop", 2))

        // 4. OutlinedCallNode (method splitting) preserves hoisting inside outlined helpers while preventing
        //    hoisting across OutlinedCallNode boundaries in the parent body.
        val outlinedMod = wasmModule(
            1 to typeSection(funcType(listOf(I32), listOf(I32))),
            3 to funcSection(0),
            5 to memorySection(0x01 to 1, 0x00 to 4),
            7 to exportSection("splitSum" to (0x00 to 0)),
            10 to codeSection(
                codeBody(
                    listOf(1 to I32),
                    // Grow at top so mem 0 stays growable, then a pure loop (gets outlined at tiny split threshold)
                    listOf(
                        0x41, 0x01, 0x40, 0x00, 0x1A,
                        0x41, 0x80, 0x80, 0x04, 0x41, 0x1E, 0x36, 0x02, 0x00,
                        0x03, 0x40,
                        0x41, 0x80, 0x80, 0x04, 0x28, 0x02, 0x00, 0x20, 0x01, 0x6A, 0x21, 0x01,
                        0x20, 0x00, 0x41, 0x01, 0x6B, 0x22, 0x00, 0x0D, 0x00,
                        0x0B,
                        0x20, 0x01,
                    ),
                ),
            ),
        )
        val compiledOutlined = AotCoreCompiler.compile(
            ChicoryWasmAdapter.convert(outlinedMod, 0),
            "wasm2kt.test.hoistoutlined",
            "Core0",
            options = AotCompileOptions(targetMethodBytes = 20),
        )
        AotCoreCompiler.verifyAll(compiledOutlined)
        val outlinedLoader = CompiledModuleLoader(compiledOutlined)
        assertEquals(60, outlinedLoader.invoke(outlinedLoader.instantiate(), "splitSum", 2))
    }

    @Test
    fun `external call_indirect uses invokeExternalRaw fast path for pure numeric Host and RawCallableCoreModule targets`() {
        // Module has call_indirect signatures: ()I, (II)I, (FD)FD, and (R)I.
        val callerMod = wasmModule(
            1 to typeSection(
                funcType(emptyList(), listOf(I32)),           // type 0: () -> i32
                funcType(listOf(I32, I32), listOf(I32)),      // type 1: (i32, i32) -> i32
                funcType(listOf(F32, F64), listOf(F32, F64)), // type 2: (f32, f64) -> (f32, f64)
                funcType(listOf(FUNCREF), listOf(I32)),       // type 3: (funcref) -> i32
            ),
            3 to funcSection(0, 1, 2, 3),
            4 to tableSection(funcrefTable(8)),
            7 to exportSection(
                "tab" to (0x01 to 0),
                "call0" to (0x00 to 0),
                "call2" to (0x00 to 1),
                "callMv" to (0x00 to 2),
                "callRef" to (0x00 to 3),
            ),
            10 to codeSection(
                // call0(): call_indirect[0] type 0
                codeBody(emptyList(), listOf(0x41, 0x00, 0x11, 0x00, 0x00)),
                // call2(a, b): call_indirect[1] type 1
                codeBody(emptyList(), listOf(0x20, 0x00, 0x20, 0x01, 0x41, 0x01, 0x11, 0x01, 0x00)),
                // callMv(f, d): call_indirect[2] type 2
                codeBody(emptyList(), listOf(0x20, 0x00, 0x20, 0x01, 0x41, 0x02, 0x11, 0x02, 0x00)),
                // callRef(r): call_indirect[3] type 3
                codeBody(emptyList(), listOf(0x20, 0x00, 0x41, 0x03, 0x11, 0x03, 0x00)),
            ),
        )
        val compiled = AotCoreCompiler.compile(ChicoryWasmAdapter.convert(callerMod, 0), "wasm2kt.test.rawind", "Core0")
        AotCoreCompiler.verifyAll(compiled)

        // Inspect emitted Dispatch_0 bytecode to confirm raw fast path is emitted for numeric signatures only.
        val dispatchBytes = compiled.classes.entries.single { it.key.contains("Dispatch_") }.value
        val cn = org.objectweb.asm.tree.ClassNode()
        org.objectweb.asm.ClassReader(dispatchBytes).accept(cn, 0)
        fun methodCalls(name: String): Set<String> =
            cn.methods.single { it.name == name }.instructions.toArray()
                .filterIsInstance<org.objectweb.asm.tree.MethodInsnNode>()
                .mapTo(HashSet()) { "${it.owner.substringAfterLast('/')}.${it.name}${it.desc}" }
        val call0Calls = methodCalls("callIndirect_0")
        val call2Calls = methodCalls("callIndirect_1")
        val callMvCalls = methodCalls("callIndirect_2")
        val callRefCalls = methodCalls("callIndirect_3")
        assertTrue(call0Calls.any { it.startsWith("AotDispatchSupport.invokeExternalRaw(") })
        assertTrue(call2Calls.any { it.startsWith("AotDispatchSupport.invokeExternalRaw(") })
        assertTrue(callMvCalls.any { it.startsWith("AotDispatchSupport.invokeExternalRaw(") })
        assertFalse(callRefCalls.any { it.startsWith("AotDispatchSupport.invokeExternalRaw(") })
        assertTrue(callRefCalls.any { it.startsWith("AotDispatchSupport.invokeExternal(") })

        val loader = CompiledModuleLoader(compiled)
        val inst = loader.instantiate()
        val tab = loader.exportedTable<FuncRef>(inst, "tab")

        // 1. HostTrampoline targets (0-arg, numeric, multi-value float/double preserving NaN payload).
        val nanF32Bits = 0x7FC0_2468
        val nanF64Bits = 0x7FF8_1357_9BDF_2468uL.toLong()
        tab.registerHostTrampoline(0, "()I", HostTrampoline { args ->
            assertSame(AotDispatchSupport.EMPTY_LONGS, args)
            longArrayOf(42L)
        })
        tab.registerHostTrampoline(1, "(II)I", HostTrampoline { args -> longArrayOf(args[0] * 10L + args[1]) })
        tab.registerHostTrampoline(2, "(FD)FD", HostTrampoline { args -> longArrayOf(args[0], args[1]) })
        tab.set(3, FuncRef.core(object : wasm2kt.runtime.aot.CoreModuleInstance {
            override fun invokeIndirect(funcIndex: Int, args: Array<Any?>): Array<Any?>? =
                arrayOf(if (args[0] == null) 7 else 99)
        }, 0, "(R)I"))

        assertEquals(42, loader.invoke(inst, "call0"))
        assertEquals(37, loader.invoke(inst, "call2", 3, 7))
        val mvRes = loader.invoke(inst, "callMv", java.lang.Float.intBitsToFloat(nanF32Bits), java.lang.Double.longBitsToDouble(nanF64Bits))!!
        assertEquals(nanF32Bits, java.lang.Float.floatToRawIntBits(mvRes.javaClass.getField("v0").getFloat(mvRes)))
        assertEquals(nanF64Bits, java.lang.Double.doubleToRawLongBits(mvRes.javaClass.getField("v1").getDouble(mvRes)))
        assertEquals(7, loader.invoke(inst, "callRef", null))

        // 2. Foreign RawCallableCoreModule target bypasses invokeIndirect.
        val foreignRaw = wasmModule(
            1 to typeSection(funcType(listOf(I32, I32), listOf(I32))),
            3 to funcSection(0),
            7 to exportSection("add" to (0x00 to 0)),
            10 to codeSection(codeBody(emptyList(), listOf(0x20, 0x00, 0x20, 0x01, 0x6A))),
        )
        val foreignRawCompiled = AotCoreCompiler.compile(
            ChicoryWasmAdapter.convert(foreignRaw, 1),
            "wasm2kt.test.rawforeign",
            "Core1",
            options = AotCompileOptions(emitRawCallDispatch = true),
        )
        AotCoreCompiler.verifyAll(foreignRawCompiled)
        val foreignRawInst = CompiledModuleLoader(foreignRawCompiled).instantiate()
        tab.set(1, FuncRef.core(foreignRawInst, 0, "(II)I"))
        assertEquals(19, loader.invoke(inst, "call2", 12, 7))

        // 3. Foreign non-raw CoreModuleInstance target still works via Object[] fallback.
        val foreignPlainInst = object : wasm2kt.runtime.aot.CoreModuleInstance {
            override fun invokeIndirect(funcIndex: Int, args: Array<Any?>): Array<Any?>? =
                arrayOf((args[0] as Int) - (args[1] as Int))
        }
        tab.set(1, FuncRef.core(foreignPlainInst, 0, "(II)I"))
        assertEquals(5, loader.invoke(inst, "call2", 12, 7))
    }

    @Test
    fun `multi-memory aliasing across imported memories disables hoisting on memory grow while keeping fixed memories hoisted`() {
        // Two imported growable memories (0 and 1, both 1..4 pages) plus one fixed-size defined memory (2, 1..1 pages).
        val memImp0 = strBytes("env") + strBytes("m0") + listOf(0x02, 0x01) + uleb(1) + uleb(4)
        val memImp1 = strBytes("env") + strBytes("m1") + listOf(0x02, 0x01) + uleb(1) + uleb(4)
        val mod = wasmModule(
            1 to typeSection(funcType(listOf(I32), listOf(I32))),
            2 to importSection(memImp0, memImp1),
            3 to funcSection(0),
            5 to memorySection(0x01 to 1, 0x00 to 1), // mem 2 fixed 1..1
            7 to exportSection("aliasGrow" to (0x00 to 0)),
            10 to codeSection(
                codeBody(
                    listOf(1 to I32),
                    listOf(
                        // fixed mem2[0] = 7
                        0x41, 0x00, 0x41, 0x07, 0x36, 0x42, 0x02, 0x00,
                        0x03, 0x40, // loop
                        // memory.grow 0 by 1 page -> returns old pages; write 42 at oldPages*65536 via aliased mem1!
                        0x41, 0x01, 0x40, 0x00,
                        0x41, 0x80, 0x80, 0x04, 0x6C,
                        0x22, 0x01, // local 1 = oldPages * 65536
                        0x41, 0x2A, 0x36, 0x42, 0x01, 0x00, // i32.store mem=1 addr=local1 val=42
                        0x20, 0x01, 0x28, 0x42, 0x01, 0x00, 0x1A, // i32.load mem=1 addr=local1; drop
                        0x3F, 0x01, 0x1A, // memory.size 1; drop
                        // fixed mem2[0] load (must still hoist!)
                        0x41, 0x00, 0x28, 0x42, 0x02, 0x00, 0x1A,
                        0x20, 0x00, 0x41, 0x01, 0x6B, 0x22, 0x00, 0x0D, 0x00,
                        0x0B,
                        // Return mem1[local1] + memory.size 1 * 100 + mem2[0] (42 + 300 + 7 = 349 for count=2)
                        0x20, 0x01, 0x28, 0x42, 0x01, 0x00,
                        0x3F, 0x01, 0x41, 0xE4, 0x00, 0x6C, 0x6A,
                        0x41, 0x00, 0x28, 0x42, 0x02, 0x00, 0x6A,
                    ),
                ),
            ),
        )
        val compiled = AotCoreCompiler.compile(ChicoryWasmAdapter.convert(mod, 0), "wasm2kt.test.aliasmem", "Core0")
        AotCoreCompiler.verifyAll(compiled)

        val memCalls = mutableListOf<String>()
        val fnClass = ClassNode().also {
            ClassReader(compiled.classes.getValue("wasm2kt/test/aliasmem/Core0FuncGroup_0")).accept(it, 0)
        }
        val aliasMethod = fnClass.methods.single { it.name == "func_0" }
        var cur = aliasMethod.instructions.first
        while (cur != null) {
            if (cur is org.objectweb.asm.tree.MethodInsnNode && cur.owner == AotNames.OPS_INTERNAL) {
                memCalls += "${cur.name}${cur.desc}"
            }
            cur = cur.next
        }
        assertFalse(memCalls.any { it.contains("Bounded") }, "Aliased imported growable mem1 must not use hoisted Bounded ops: $memCalls")
        assertTrue(memCalls.any { it == "loadI32(I${AotNames.LINEAR_MEMORY_DESC})I" }, "Aliased mem1 load must go through LinearMemory: $memCalls")
        assertTrue(memCalls.any { it == "storeI32(II${AotNames.LINEAR_MEMORY_DESC})V" }, "Aliased mem1 store must go through LinearMemory: $memCalls")
        assertTrue(memCalls.any { it == "loadI32(I[B)I" }, "Fixed-size mem2 must still hoist to byte[]: $memCalls")

        // Instantiate passing the exact same LinearMemory instance to both imported memory slots 0 and 1.
        val shared = LinearMemory(initialPages = 1, maxPages = 4)
        val loader = CompiledModuleLoader(compiled)
        val inst = loader.instantiate(shared, shared)
        assertEquals(349, loader.invoke(inst, "aliasGrow", 2))
        assertEquals(3, shared.pages())
    }

    @Test
    fun `selective frame layout only allocates arrays for types crossing split boundaries`() {
        // Case 1: 70 i32 locals + 4 f64 locals; only local 1 (i32) crosses split boundaries.
        // Unused f64 locals must NOT trigger double[] frame array allocation.
        val i32Count = 70
        val f64Count = 4
        val insns = mutableListOf<Int>()
        // Initialize local 1 (crosses split)
        insns += listOf(0x20, 0x00, 0x21, 0x01)
        // Large straight-line region touching ONLY local 1 (cross-boundary) and local 2 (hot local inside slice)
        repeat(40) { step ->
            val hot = 2 + (step % 10)
            insns += listOf(0x20, 0x01, 0x41, 0x01, 0x6A, 0x21, 0x01)
            insns += listOf(0x41, 0x03, 0x21) + uleb(hot)
            insns += listOf(0x20) + uleb(hot) + listOf(0x20, 0x01, 0x6A, 0x21, 0x01)
        }
        // Touch f64 locals ONLY in root after all split regions (never crosses any split boundary!)
        for (k in 0 until f64Count) {
            val idx = 1 + i32Count + k
            insns += listOf(0x44, 0, 0, 0, 0, 0, 0, 0xF0, 0x3F, 0x21) + uleb(idx)
            insns += listOf(0x20) + uleb(idx) + listOf(0x1A)
        }
        insns += listOf(0x20, 0x01)

        val mod = wasmModule(
            1 to typeSection(funcType(listOf(I32), listOf(I32))),
            3 to funcSection(0),
            7 to exportSection("selective" to (0x00 to 0)),
            10 to codeSection(codeBody(listOf(i32Count to I32, f64Count to F64), insns)),
        )
        val compiled = AotCoreCompiler.compile(
            ChicoryWasmAdapter.convert(mod, 0),
            "wasm2kt.test.selective",
            "Core0",
            options = AotCompileOptions(targetMethodBytes = 400),
        )
        AotCoreCompiler.verifyAll(compiled)
        assertTrue(compiled.stats.generatedSplitHelpers >= 1, "Expected function to split")

        val fnClass = ClassNode().also {
            ClassReader(compiled.classes.getValue("wasm2kt/test/selective/Core0FuncGroup_0")).accept(it, 0)
        }
        val helpers = fnClass.methods.filter { it.name.contains("\$s") }
        assertTrue(helpers.isNotEmpty(), "Expected split helper methods")
        for (h in helpers) {
            assertFalse(h.desc.contains("[D"), "Non-crossing f64 locals must not allocate/pass double[] in ${h.name}${h.desc}")
            assertFalse(h.desc.contains("[J"), "Unused long[] must not appear in ${h.name}${h.desc}")
            assertFalse(h.desc.contains("[F"), "Unused float[] must not appear in ${h.name}${h.desc}")
        }
        val root = fnClass.methods.single { it.name == "func_0" }
        var arrayAllocs = 0
        var cur = root.instructions.first
        while (cur != null) {
            if (cur.opcode == org.objectweb.asm.Opcodes.NEWARRAY) {
                arrayAllocs++
                val operand = (cur as org.objectweb.asm.tree.IntInsnNode).operand
                assertEquals(org.objectweb.asm.Opcodes.T_INT, operand, "Only int[] should be allocated")
            }
            cur = cur.next
        }
        assertEquals(1, arrayAllocs, "Expected at most one int[] allocation for crossing i32 locals")

        val loader = CompiledModuleLoader(compiled)
        val inst = loader.instantiate()
        assertEquals(10 + 40 * 4, loader.invoke(inst, "selective", 10))

        // Case 2: 70 i32 locals split with ZERO locals crossing any split boundary -> zero frame arrays allocated!
        val zeroCrossInsns = mutableListOf<Int>()
        repeat(4) { b ->
            val l = 1 + b * 2
            zeroCrossInsns += listOf(0x02, 0x40) // block
            repeat(25) {
                zeroCrossInsns += listOf(0x41, 0x01, 0x21) + uleb(l)
                zeroCrossInsns += listOf(0x20) + uleb(l) + listOf(0x41, 0x01, 0x6A, 0x1A)
            }
            zeroCrossInsns += listOf(0x0B)
        }
        zeroCrossInsns += listOf(0x41) + sleb(77) // constant return so param 0 is not live across any split
        val zeroCrossMod = wasmModule(
            1 to typeSection(funcType(listOf(I32), listOf(I32))),
            3 to funcSection(0),
            7 to exportSection("zeroCross" to (0x00 to 0)),
            10 to codeSection(codeBody(listOf(i32Count to I32), zeroCrossInsns)),
        )
        val zeroCrossCompiled = AotCoreCompiler.compile(
            ChicoryWasmAdapter.convert(zeroCrossMod, 0),
            "wasm2kt.test.zerocross",
            "Core0",
            options = AotCompileOptions(targetMethodBytes = 400),
        )
        AotCoreCompiler.verifyAll(zeroCrossCompiled)
        assertTrue(zeroCrossCompiled.stats.generatedSplitHelpers >= 1, "Expected zero-cross function to split")
        val zcClass = ClassNode().also {
            ClassReader(zeroCrossCompiled.classes.getValue("wasm2kt/test/zerocross/Core0FuncGroup_0")).accept(it, 0)
        }
        val zcRoot = zcClass.methods.single { it.name == "func_0" }
        var zcAllocs = 0
        var zcCur = zcRoot.instructions.first
        while (zcCur != null) {
            if (zcCur.opcode == org.objectweb.asm.Opcodes.NEWARRAY || zcCur.opcode == org.objectweb.asm.Opcodes.ANEWARRAY) {
                zcAllocs++
            }
            zcCur = zcCur.next
        }
        assertEquals(0, zcAllocs, "Zero cross-boundary locals must allocate zero heap frame arrays")
        val zcLoader = CompiledModuleLoader(zeroCrossCompiled)
        assertEquals(77, zcLoader.invoke(zcLoader.instantiate(), "zeroCross", 77))
    }

    @Test
    fun `fuses comparisons eqz and ref_is_null into if and br_if preserving IEEE-754 NaN polarity`() {
        val EXTERNREF = 0x6F
        val mod = wasmModule(
            1 to typeSection(
                funcType(listOf(I32, I32), listOf(I32)), // 0: i32 cmp if / br_if
                funcType(listOf(F32, F32), listOf(I32)), // 1: f32 all 6 cmp via if
                funcType(listOf(F64, F64), listOf(I32)), // 2: f64 all 6 cmp via br_if
                funcType(listOf(EXTERNREF), listOf(I32)), // 3: ref.is_null + if / br_if
                funcType(listOf(I64, I64), listOf(I32)), // 4: i64 eqz + lt_u
            ),
            3 to funcSection(0, 1, 2, 3, 4),
            7 to exportSection(
                "i32Cmp" to (0x00 to 0),
                "f32CmpIf" to (0x00 to 1),
                "f64CmpBrIf" to (0x00 to 2),
                "refIsNull" to (0x00 to 3),
                "i64Cmp" to (0x00 to 4),
            ),
            10 to codeSection(
                // 0: i32.lt_u with nop + if, and i32.eqz with br_if (direct + unwind excess)
                codeBody(
                    listOf(1 to I32),
                    listOf(
                        0x20, 0x00, 0x20, 0x01, 0x49, 0x01, // i32.lt_u; nop
                        0x04, 0x40, 0x20, 0x02, 0x41, 0x01, 0x6A, 0x21, 0x02, 0x0B,
                        0x02, 0x40, // block
                        0x20, 0x00, 0x45, 0x0D, 0x00, // i32.eqz; br_if 0
                        0x20, 0x02, 0x41, 0x02, 0x6A, 0x21, 0x02,
                        0x0B,
                        0x20, 0x02,
                    ),
                ),
                // 1: f32 bitmask for (eq, ne, lt, le, gt, ge) using fused `if`
                codeBody(
                    listOf(1 to I32),
                    listOf(
                        0x20, 0x00, 0x20, 0x01, 0x5B, 0x04, 0x40, 0x20, 0x02, 0x41, 0x01, 0x6A, 0x21, 0x02, 0x0B, // eq: 1
                        0x20, 0x00, 0x20, 0x01, 0x5C, 0x04, 0x40, 0x20, 0x02, 0x41, 0x02, 0x6A, 0x21, 0x02, 0x0B, // ne: 2
                        0x20, 0x00, 0x20, 0x01, 0x5D, 0x04, 0x40, 0x20, 0x02, 0x41, 0x04, 0x6A, 0x21, 0x02, 0x0B, // lt: 4
                        0x20, 0x00, 0x20, 0x01, 0x5F, 0x04, 0x40, 0x20, 0x02, 0x41, 0x08, 0x6A, 0x21, 0x02, 0x0B, // le: 8
                        0x20, 0x00, 0x20, 0x01, 0x5E, 0x04, 0x40, 0x20, 0x02, 0x41, 0x10, 0x6A, 0x21, 0x02, 0x0B, // gt: 16
                        0x20, 0x00, 0x20, 0x01, 0x60, 0x04, 0x40, 0x20, 0x02, 0x41, 0x20, 0x6A, 0x21, 0x02, 0x0B, // ge: 32
                        0x20, 0x02,
                    ),
                ),
                // 2: f64 bitmask for (eq, ne, lt, le, gt, ge) using fused `br_if` (with excess stack item trampoline unwind)
                codeBody(
                    listOf(1 to I32),
                    run {
                        val ops = listOf(0x61 to 1, 0x62 to 2, 0x63 to 4, 0x65 to 8, 0x64 to 16, 0x66 to 32)
                        val body = mutableListOf<Int>()
                        for ((opc, bit) in ops) {
                            body += listOf(0x02, 0x40) // block
                            body += listOf(0x41, 0x7B) // excess item on stack for trampoline unwind
                            body += listOf(0x20, 0x00, 0x20, 0x01, opc, 0x0D, 0x00) // br_if 0 (unwinds excess 123)
                            body += listOf(0x1A) // drop excess
                            body += listOf(0x20, 0x02, 0x41, bit, 0x6A, 0x21, 0x02) // add bit if false
                            body += listOf(0x0B)
                        }
                        body += listOf(0x20, 0x02)
                        body
                    },
                ),
                // 3: ref.is_null fused with if and br_if
                codeBody(
                    listOf(1 to I32),
                    listOf(
                        0x20, 0x00, 0xD1, 0x04, 0x40, 0x41, 0x01, 0x21, 0x01, 0x05, 0x41, 0x02, 0x21, 0x01, 0x0B,
                        0x02, 0x40, 0x20, 0x00, 0xD1, 0x0D, 0x00, 0x20, 0x01, 0x41, 0x0A, 0x6A, 0x21, 0x01, 0x0B,
                        0x20, 0x01,
                    ),
                ),
                // 4: i64.eqz + if, i64.lt_u + br_if
                codeBody(
                    listOf(1 to I32),
                    listOf(
                        0x20, 0x00, 0x50, 0x04, 0x40, 0x41, 0x01, 0x21, 0x02, 0x0B,
                        0x02, 0x40, 0x20, 0x00, 0x20, 0x01, 0x54, 0x0D, 0x00, 0x20, 0x02, 0x41, 0x02, 0x6A, 0x21, 0x02, 0x0B,
                        0x20, 0x02,
                    ),
                ),
            ),
        )
        val compiled = AotCoreCompiler.compile(ChicoryWasmAdapter.convert(mod, 0), "wasm2kt.test.fuse", "Core0")
        AotCoreCompiler.verifyAll(compiled)

        // Verify no GOTO diamonds remain in fused methods (every condition was fused into a single branch).
        val fnClass = ClassNode().also {
            ClassReader(compiled.classes.getValue("wasm2kt/test/fuse/Core0FuncGroup_0")).accept(it, 0)
        }
        for (name in listOf("func_0", "func_2", "func_4")) {
            val m = fnClass.methods.single { it.name == name }
            var iconst0BeforeGoto = 0
            var cur = m.instructions.first
            while (cur != null) {
                if (cur.opcode == org.objectweb.asm.Opcodes.ICONST_0 && cur.next?.opcode == org.objectweb.asm.Opcodes.GOTO) {
                    iconst0BeforeGoto++
                }
                cur = cur.next
            }
            assertEquals(0, iconst0BeforeGoto, "Method $name should fuse all comparisons without 0/1 branch diamonds")
        }
        val refMethod = fnClass.methods.single { it.name == "func_3" }
        var hasRefNullJump = false
        var rc = refMethod.instructions.first
        while (rc != null) {
            if (rc.opcode == org.objectweb.asm.Opcodes.IFNULL || rc.opcode == org.objectweb.asm.Opcodes.IFNONNULL) {
                hasRefNullJump = true
            }
            rc = rc.next
        }
        assertTrue(hasRefNullJump, "ref.is_null + if/br_if must fuse into IFNULL/IFNONNULL")

        val loader = CompiledModuleLoader(compiled)
        val inst = loader.instantiate()

        // i32 unsigned + eqz
        assertEquals(3, loader.invoke(inst, "i32Cmp", 1, -1)) // 1 <u MAX_UINT (1), not eqz (2) -> 3
        assertEquals(2, loader.invoke(inst, "i32Cmp", -1, 1)) // MAX_UINT !<u 1 (0), not eqz (2) -> 2
        assertEquals(1, loader.invoke(inst, "i32Cmp", 0, 1)) // 0 <u 1 (1), eqz (0) -> 1

        // f32 IEEE-754 NaN polarity (bits: eq=1, ne=2, lt=4, le=8, gt=16, ge=32)
        assertEquals(2, loader.invoke(inst, "f32CmpIf", Float.NaN, 1.0f)) // only ne is true
        assertEquals(2, loader.invoke(inst, "f32CmpIf", 1.0f, Float.NaN))
        assertEquals(2, loader.invoke(inst, "f32CmpIf", Float.NaN, Float.NaN))
        assertEquals(1 + 8 + 32, loader.invoke(inst, "f32CmpIf", -0.0f, 0.0f)) // eq, le, ge
        assertEquals(2 + 4 + 8, loader.invoke(inst, "f32CmpIf", 1.0f, 2.0f)) // ne, lt, le
        assertEquals(2 + 16 + 32, loader.invoke(inst, "f32CmpIf", 2.0f, 1.0f)) // ne, gt, ge

        // f64 IEEE-754 NaN polarity (bit added when comparison is FALSE -> expect 63 xor trueMask)
        assertEquals(63 xor 2, loader.invoke(inst, "f64CmpBrIf", Double.NaN, 1.0))
        assertEquals(63 xor 2, loader.invoke(inst, "f64CmpBrIf", 1.0, Double.NaN))
        assertEquals(63 xor 2, loader.invoke(inst, "f64CmpBrIf", Double.NaN, Double.NaN))
        assertEquals(63 xor (1 + 8 + 32), loader.invoke(inst, "f64CmpBrIf", -0.0, 0.0))
        assertEquals(63 xor (2 + 4 + 8), loader.invoke(inst, "f64CmpBrIf", 1.0, 2.0))
        assertEquals(63 xor (2 + 16 + 32), loader.invoke(inst, "f64CmpBrIf", 2.0, 1.0))

        // ref.is_null
        assertEquals(1, loader.invoke(inst, "refIsNull", null))
        assertEquals(12, loader.invoke(inst, "refIsNull", "non-null"))

        // i64.eqz + i64.lt_u
        assertEquals(1, loader.invoke(inst, "i64Cmp", 0L, 5L)) // eqz=1, 0 <u 5 -> 1
        assertEquals(0, loader.invoke(inst, "i64Cmp", 1L, -1L)) // eqz=0, 1 <u MAX_ULONG -> 0
        assertEquals(2, loader.invoke(inst, "i64Cmp", -1L, 1L)) // eqz=0, MAX_ULONG !<u 1 -> 2
    }
}
