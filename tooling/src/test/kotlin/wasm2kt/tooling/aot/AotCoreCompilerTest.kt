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
import wasm2kt.tooling.ir.CoreWasmParser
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
                val ir = CoreWasmParser.parse(Files.readAllBytes(coreFile), moduleIndex = modIdx)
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
    fun `all pre-decomposed component core modules compile and pass CheckClassAdapter`() {
        val componentsDir = rootDir.resolve("fixtures/decomposed")
        val coreWasms = Files.walk(componentsDir).use { stream ->
            stream.filter { it.name.startsWith("core") && it.name.endsWith(".wasm") }
                .sorted()
                .toList()
        }
        assertTrue(coreWasms.size >= 35)
        for ((i, coreFile) in coreWasms.withIndex()) {
            val idx = coreFile.name.removePrefix("core").removeSuffix(".wasm").toInt()
            val ir = CoreWasmParser.parse(Files.readAllBytes(coreFile), moduleIndex = idx)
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

        val ir = CoreWasmParser.parse(mod, moduleIndex = 0)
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

        val ir = CoreWasmParser.parse(mod, moduleIndex = 0)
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
        val foreignCompiled = AotCoreCompiler.compile(CoreWasmParser.parse(foreignMod, 1), "wasm2kt.test.foreign", "Core1")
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

        val ir = CoreWasmParser.parse(mod, moduleIndex = 0)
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
        val compiledA = AotCoreCompiler.compile(CoreWasmParser.parse(modA, 0), "wasm2kt.test.wide", "Core0")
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
        val compiledB = AotCoreCompiler.compile(CoreWasmParser.parse(modB, 1), "wasm2kt.test.wideB", "Core1")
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
        val compiled = AotCoreCompiler.compile(CoreWasmParser.parse(modBytes, 0), "wasm2kt.test.tablemax", "Core0")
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
            CoreWasmParser.parse(modBytes, 0),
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
            val directCount = target.funcType.params.size - target.overflowParamCount
            val directJvmArgs = ArrayList<Any?>(directCount + 4)
            for (i in 0 until directCount) {
                if (target.funcType.params[i] == wasm2kt.tooling.ir.IrValType.V128) {
                    val v = args[i] as wasm2kt.runtime.aot.V128Result
                    directJvmArgs += v.lo
                    directJvmArgs += v.hi
                } else {
                    directJvmArgs += args[i]
                }
            }
            val method = ownerClass.methods.single { it.name == target.methodName && it.parameterCount == directJvmArgs.size + 1 }
            if (target.overflowParamCount > 0) {
                val spillField = instance.javaClass.getField("spill").get(instance) as wasm2kt.runtime.aot.AotSpillFrame
                val i32s = intArrayOf(0)
                val i64s = intArrayOf(0)
                val f32s = intArrayOf(0)
                val f64s = intArrayOf(0)
                val refs = intArrayOf(0)
                val v128s = intArrayOf(0)
                for (i in directCount until target.funcType.params.size) {
                    val v = args[i]
                    when (target.funcType.params[i]) {
                        wasm2kt.tooling.ir.IrValType.I32 -> spillField.i32[i32s[0]++] = v as Int
                        wasm2kt.tooling.ir.IrValType.I64 -> spillField.i64[i64s[0]++] = v as Long
                        wasm2kt.tooling.ir.IrValType.F32 -> spillField.f32[f32s[0]++] = v as Float
                        wasm2kt.tooling.ir.IrValType.F64 -> spillField.f64[f64s[0]++] = v as Double
                        wasm2kt.tooling.ir.IrValType.V128 -> {
                            val r = v as wasm2kt.runtime.aot.V128Result
                            val base = v128s[0]++ * 2
                            spillField.v128[base] = r.lo
                            spillField.v128[base + 1] = r.hi
                        }
                        wasm2kt.tooling.ir.IrValType.FUNCREF,
                        wasm2kt.tooling.ir.IrValType.EXTERNREF,
                        wasm2kt.tooling.ir.IrValType.EXNREF,
                        wasm2kt.tooling.ir.IrValType.NULLEXNREF,
                        -> spillField.refs[refs[0]++] = v
                    }
                }
            }
            directJvmArgs += instance
            return try {
                method.invoke(null, *directJvmArgs.toTypedArray())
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
        val ir = CoreWasmParser.parse(mod, moduleIndex = 0)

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
        val compiledPrivate = AotCoreCompiler.compile(CoreWasmParser.parse(fixedPrivateMod, 0), "wasm2kt.test.memfixedpriv", "Core0")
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
        val compiledFixedMax = AotCoreCompiler.compile(CoreWasmParser.parse(fixedMaxMod, 0), "wasm2kt.test.memfixedmax", "Core0")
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
        val compiledExpGrowable = AotCoreCompiler.compile(CoreWasmParser.parse(exportedGrowableMod, 0), "wasm2kt.test.memexpgrow", "Core0")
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
        val compiledGrowable = AotCoreCompiler.compile(CoreWasmParser.parse(growableMod, 0), "wasm2kt.test.memgrow", "Core0")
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
        val compiledPureLoop = AotCoreCompiler.compile(CoreWasmParser.parse(growThenLoopMod, 0), "wasm2kt.test.hoistpure", "Core0")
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
        val compiledPureFn = AotCoreCompiler.compile(CoreWasmParser.parse(pureFnMod, 0), "wasm2kt.test.hoistfn", "Core0")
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
        val compiledFixedLoop = AotCoreCompiler.compile(CoreWasmParser.parse(fixedLoopMod, 0), "wasm2kt.test.hoistfixedloop", "Core0")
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
        val compiledNested = AotCoreCompiler.compile(CoreWasmParser.parse(cleanNestedLoopMod, 0), "wasm2kt.test.hoistnested", "Core0")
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
        val compiledGrowInLoop = AotCoreCompiler.compile(CoreWasmParser.parse(cleanMultiMemGrowLoopMod, 0), "wasm2kt.test.hoistgrow", "Core0")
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
        val compiledCallInLoop = AotCoreCompiler.compile(CoreWasmParser.parse(callInLoopMod, 0), "wasm2kt.test.hoistcall", "Core0")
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
            CoreWasmParser.parse(outlinedMod, 0),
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
        val compiled = AotCoreCompiler.compile(CoreWasmParser.parse(callerMod, 0), "wasm2kt.test.rawind", "Core0")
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
            CoreWasmParser.parse(foreignRaw, 1),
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
        val compiled = AotCoreCompiler.compile(CoreWasmParser.parse(mod, 0), "wasm2kt.test.aliasmem", "Core0")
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
            CoreWasmParser.parse(mod, 0),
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
            CoreWasmParser.parse(zeroCrossMod, 0),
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
        val compiled = AotCoreCompiler.compile(CoreWasmParser.parse(mod, 0), "wasm2kt.test.fuse", "Core0")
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

    @Test
    fun `compiles and executes v128 foundation, Phase 1 SIMD ops, recursion, globals, multi-value, and indirect calls`() {
        val V128 = 0x7B
        fun v128ConstBytes(lo: Long, hi: Long): List<Int> = buildList(18) {
            add(0xFD); add(0x0C)
            for (i in 0..7) add(((lo ushr (i * 8)) and 0xFFL).toInt())
            for (i in 0..7) add(((hi ushr (i * 8)) and 0xFFL).toInt())
        }

        // Module A: exported v128 function for cross-module call_indirect + multi-value v128 return
        val modA = wasmModule(
            1 to typeSection(
                funcType(listOf(V128, V128), listOf(V128)),
                funcType(listOf(V128), listOf(V128, I32, V128)),
            ),
            3 to funcSection(0, 1),
            7 to exportSection(
                "xorV128" to (0x00 to 0),
                "multiV128" to (0x00 to 1),
            ),
            10 to codeSection(
                // 0: (v128, v128) -> v128 : v128.xor
                codeBody(emptyList(), listOf(0x20, 0x00, 0x20, 0x01, 0xFD, 0x51)),
                // 1: (v128) -> (v128, i32, v128) : (v, v128.any_true(v), v128.not(v))
                codeBody(
                    emptyList(),
                    listOf(
                        0x20, 0x00,
                        0x20, 0x00, 0xFD, 0x53,
                        0x20, 0x00, 0xFD, 0x4D,
                    ),
                ),
            ),
        )
        val compiledA = AotCoreCompiler.compile(
            CoreWasmParser.parse(modA, 0),
            "wasm2kt.test.simd.a",
            "CoreA",
            options = AotCompileOptions(verifyClasses = true, emitRawCallDispatch = true),
        )
        val loaderA = CompiledModuleLoader(compiledA)
        val instA = loaderA.instantiate()

        // Main Module B: exercises v128 locals/tee/drop/select/globals (const/var/shared/imported),
        // recursive v128 return (v128Ret reentrancy), call_indirect (local + cross-module),
        // bitwise, splat, extract/replace lane, and all 22 SIMD memory ops (fixed & growable hoisted).
        val modB = wasmModule(
            1 to typeSection(
                funcType(listOf(V128, V128, V128, I32), listOf(V128)), // 0: bitOps + select + drop + local tee
                funcType(listOf(I32, V128), listOf(V128)),             // 1: recursiveXor(depth, acc) -> v128
                funcType(listOf(V128), listOf(V128, I32, V128)),       // 2: multi-value return & call
                funcType(listOf(I32, I64, F32, F64), listOf(V128)),    // 3: splat + replace/extract roundtrip
                funcType(listOf(I32), listOf(I32)),                    // 4: memory ops verifier
                funcType(listOf(V128, V128), listOf(V128)),            // 5: call_indirect binary v128
                funcType(listOf(I32, V128, V128), listOf(V128)),       // 6: callIndirectV128(idx, a, b)
                funcType(listOf(I32, V128), listOf(V128)),             // 7: globals roundtrip (mode, val)
                funcType(listOf(I32), listOf(V128)),                   // 8: memory load helpers by selector
                funcType(listOf(I32, V128), emptyList()),              // 9: store + store_lane
                funcType(listOf(I32), listOf(V128)),                   // 10: hoisted growable loop v128 sum
            ),
            2 to importSection(
                globalImport("env", "impConstV128", V128, false),
                globalImport("env", "impVarV128", V128, true),
            ),
            3 to funcSection(0, 1, 2, 3, 5, 6, 7, 8, 9, 10, 4),
            4 to listOf(1, 0x70, 0x00, 4), // 1 funcref table min=4
            5 to listOf(2, 0x01, 1, 1, 0x01, 1, 2), // mem0 fixed (1..1), mem1 growable (1..2)
            6 to listOf(
                2, // 2 defined globals (indices 2 and 3)
                V128, 0x01, // global 2: private mutable v128 initialized from imported const global 0
                0x23, 0x00, 0x0B,
                V128, 0x01, // global 3: exported shared mutable v128
                *v128ConstBytes(0x0123_4567_89AB_CDEFL, 0x1020_3040_5060_7080L).toTypedArray(),
                0x0B,
            ),
            7 to exportSection(
                "bitSelectOps" to (0x00 to 0),
                "recursiveXor" to (0x00 to 1),
                "multiValueCall" to (0x00 to 2),
                "splatLaneOps" to (0x00 to 3),
                "localXor" to (0x00 to 4),
                "callIndirectV128" to (0x00 to 5),
                "globalV128Ops" to (0x00 to 6),
                "memLoadKind" to (0x00 to 7),
                "memStoreOps" to (0x00 to 8),
                "hoistedLoopLoad" to (0x00 to 9),
                "growMem1" to (0x00 to 10),
                "tab" to (0x01 to 0),
                "mem0" to (0x02 to 0),
                "mem1" to (0x02 to 1),
                "sharedV128" to (0x03 to 3),
            ),
            9 to listOf(
                1, // 1 active elem segment putting func 4 at table[0]
                0x00, 0x41, 0x00, 0x0B, 1, 4,
            ),
            10 to codeSection(
                // 0: bitSelectOps(a, b, c, cond):
                // local tmp = v128.bitselect(v128.and(a, b), v128.andnot(a, b), c)
                // drop(v128.or(a, b)); return select(tmp, v128.not(tmp), cond)
                codeBody(
                    listOf(1 to V128),
                    listOf(
                        0x20, 0x00, 0x20, 0x01, 0xFD, 0x4E, // and(a, b)
                        0x20, 0x00, 0x20, 0x01, 0xFD, 0x4F, // andnot(a, b)
                        0x20, 0x02, 0xFD, 0x52,             // bitselect
                        0x22, 0x04,                         // local.tee 4
                        0x20, 0x00, 0x20, 0x01, 0xFD, 0x50, // or(a, b)
                        0x1A,                               // drop v128
                        0x20, 0x04, 0xFD, 0x4D,             // not(tmp)
                        0x20, 0x03, 0x1B,                   // select(tmp, not(tmp), cond)
                    ),
                ),
                // 1: recursiveXor(depth, acc): if depth==0 -> acc else xor(recursiveXor(depth-1, acc), splat_i32(depth))
                codeBody(
                    emptyList(),
                    listOf(
                        0x20, 0x00, 0x45,
                        0x04, V128,
                        0x20, 0x01,
                        0x05,
                        0x20, 0x00, 0x41, 0x01, 0x6B,
                        0x20, 0x01,
                        0x10, 0x01, // recursive call returns V128Result -> must unpack immediately!
                        0x20, 0x00, 0xFD, 0x11, // i32x4.splat(depth)
                        0xFD, 0x51, // v128.xor
                        0x0B,
                    ),
                ),
                // 2: multiValueCall(v): returns (v, any_true(v), not(v))
                codeBody(
                    emptyList(),
                    listOf(
                        0x20, 0x00,
                        0x20, 0x00, 0xFD, 0x53,
                        0x20, 0x00, 0xFD, 0x4D,
                    ),
                ),
                // 3: splatLaneOps(i32v, i64v, f32v, f64v): build v128 via splat + replace/extract lanes
                codeBody(
                    listOf(1 to V128),
                    listOf(
                        0x20, 0x00, 0xFD, 0x0F, // i8x16.splat(i32v)
                        0x20, 0x00, 0x41, 0x01, 0x6A, 0xFD, 0x17, 15, // i8x16.replace_lane 15
                        0x21, 0x04, // local.set 4
                        // Check extract_lane_s/u, i16x8, i32x4, i64x2, f32x4, f64x2 by folding into result lanes:
                        0x20, 0x01, 0xFD, 0x12, // i64x2.splat(i64v)
                        0x20, 0x04, 0xFD, 0x15, 15, // i8x16.extract_lane_s 15
                        0xFD, 0x1C, 0, // i32x4.replace_lane 0
                        0x20, 0x04, 0xFD, 0x16, 15, // i8x16.extract_lane_u 15
                        0xFD, 0x1C, 1, // i32x4.replace_lane 1
                        0x20, 0x02, 0xFD, 0x13, 0xFD, 0x1F, 3, // f32x4.splat -> extract_lane 3
                        0xFD, 0x20, 2, // f32x4.replace_lane 2
                        0x20, 0x03, 0xFD, 0x14, 0xFD, 0x21, 1, // f64x2.splat -> extract_lane 1
                        0xFD, 0x22, 1, // f64x2.replace_lane 1 (overwrites upper 64 bits with f64v)
                    ),
                ),
                // 4: localXor(a, b)
                codeBody(emptyList(), listOf(0x20, 0x00, 0x20, 0x01, 0xFD, 0x51)),
                // 5: callIndirectV128(tableIdx, a, b) -> call_indirect type=5 table=0
                codeBody(emptyList(), listOf(0x20, 0x01, 0x20, 0x02, 0x20, 0x00, 0x11, 5, 0)),
                // 6: globalV128Ops(mode, v): 0->read impConst, 1->set&get impVar, 2->set&get private, 3->set&get shared
                codeBody(
                    emptyList(),
                    listOf(
                        0x20, 0x00, 0x45,
                        0x04, V128,
                        0x23, 0x00, // global.get 0 (impConst)
                        0x05,
                        0x20, 0x00, 0x41, 0x01, 0x46,
                        0x04, V128,
                        0x20, 0x01, 0x24, 0x01, 0x23, 0x01, // set & get impVar
                        0x05,
                        0x20, 0x00, 0x41, 0x02, 0x46,
                        0x04, V128,
                        0x20, 0x01, 0x24, 0x02, 0x23, 0x02, // set & get private mut
                        0x05,
                        0x20, 0x01, 0x24, 0x03, 0x23, 0x03, // set & get shared mut
                        0x0B, 0x0B, 0x0B,
                    ),
                ),
                // 7: memLoadKind(kind): reads mem0 at offset 0..16 using all SIMD load variants
                codeBody(
                    emptyList(),
                    buildList {
                        // Switch on kind 0..13
                        fun branch(k: Int, loadBytes: List<Int>) {
                            addAll(listOf(0x20, 0x00, 0x41, k, 0x46, 0x04, 0x40))
                            addAll(loadBytes)
                            add(0x0F) // return
                            add(0x0B)
                        }
                        branch(0, listOf(0x41, 0x00, 0xFD, 0x00, 0, 0))             // v128.load
                        branch(1, listOf(0x41, 0x00, 0xFD, 0x01, 0, 0))             // load8x8_s
                        branch(2, listOf(0x41, 0x00, 0xFD, 0x02, 0, 0))             // load8x8_u
                        branch(3, listOf(0x41, 0x00, 0xFD, 0x03, 0, 0))             // load16x4_s
                        branch(4, listOf(0x41, 0x00, 0xFD, 0x04, 0, 0))             // load16x4_u
                        branch(5, listOf(0x41, 0x00, 0xFD, 0x05, 0, 0))             // load32x2_s
                        branch(6, listOf(0x41, 0x00, 0xFD, 0x06, 0, 0))             // load32x2_u
                        branch(7, listOf(0x41, 0x00, 0xFD, 0x07, 0, 0))             // load8_splat
                        branch(8, listOf(0x41, 0x00, 0xFD, 0x08, 0, 0))             // load16_splat
                        branch(9, listOf(0x41, 0x00, 0xFD, 0x09, 0, 0))             // load32_splat
                        branch(10, listOf(0x41, 0x00, 0xFD, 0x0A, 0, 0))            // load64_splat
                        branch(11, listOf(0x41, 0x00, 0xFD, 0x5C, 0, 0))            // load32_zero
                        branch(12, listOf(0x41, 0x00, 0xFD, 0x5D, 0, 0))            // load64_zero
                        // 13: load8/16/32/64_lane chained onto zero vector
                        branch(
                            13,
                            listOf(
                                0x41, 0x00,
                                0x41, 0x00,
                                *v128ConstBytes(0L, 0L).toTypedArray(),
                                0xFD, 0x54, 0, 0, 0, // load8_lane 0 from addr 0
                                0xFD, 0x55, 0, 2, 1, // load16_lane 1 from addr 2
                            ),
                        )
                        // default: load64_lane 1 from addr 8 on mem0
                        addAll(listOf(0x41, 0x08, *v128ConstBytes(0L, 0L).toTypedArray(), 0xFD, 0x57, 0, 0, 1))
                    },
                ),
                // 8: memStoreOps(addr, v): v128.store at addr on mem0, plus v128.store32_lane 3 at addr+16
                codeBody(
                    emptyList(),
                    listOf(
                        0x20, 0x00, 0x20, 0x01, 0xFD, 0x0B, 0, 0,       // v128.store offset=0
                        0x20, 0x00, 0x20, 0x01, 0xFD, 0x5A, 0, 16, 3,   // v128.store32_lane offset=16 lane=3
                    ),
                ),
                // 9: hoistedLoopLoad(count): loop over mem1 (growable!) XORing count v128s at 16-byte stride
                codeBody(
                    listOf(1 to I32, 1 to V128),
                    listOf(
                        *v128ConstBytes(0L, 0L).toTypedArray(),
                        0x21, 0x02, // acc = 0
                        0x03, 0x40, // loop
                        0x20, 0x01, 0x20, 0x00, 0x48, // i < count
                        0x04, 0x40,
                        0x20, 0x02,
                        0x20, 0x01, 0x41, 16, 0x6C, // i * 16
                        0xFD, 0x00, 0x40, 0x01, 0x00, // v128.load mem=1 align=0 offset=0
                        0xFD, 0x51, // xor
                        0x21, 0x02,
                        0x20, 0x01, 0x41, 0x01, 0x6A, 0x21, 0x01,
                        0x0C, 0x01, // br loop
                        0x0B, 0x0B,
                        0x20, 0x02,
                    ),
                ),
                // 10: growMem1(delta)
                codeBody(emptyList(), listOf(0x20, 0x00, 0x40, 0x01)),
            ),
        )
        val compiledB = AotCoreCompiler.compile(
            CoreWasmParser.parse(modB, 1),
            "wasm2kt.test.simd.b",
            "CoreB",
            options = AotCompileOptions(verifyClasses = true, emitRawCallDispatch = true),
        )
        val loaderB = CompiledModuleLoader(compiledB)
        val impVarGlobal = wasm2kt.runtime.aot.V128Global(0xAAAAL, 0xBBBBL)
        // Immutable v128 global takes 2 Long ctor args, followed by V128Global
        val instB = loaderB.instantiate(0x1111_2222_3333_4444L, 0x5555_6666_7777_8888L, impVarGlobal)

        // 1. Bitwise + bitselect + drop + local.tee + select
        val a = wasm2kt.runtime.aot.V128Result(0x00FF_00FF_00FF_00FFL, 0xF0F0_F0F0_F0F0_F0F0uL.toLong())
        val b = wasm2kt.runtime.aot.V128Result(0x0F0F_0F0F_0F0F_0F0FL, 0x00FF_00FF_00FF_00FFL)
        val c = wasm2kt.runtime.aot.V128Result(0xFFFF_0000_FFFF_0000uL.toLong(), 0x0000_FFFF_0000_FFFFL)
        val expLo = ((a.lo and b.lo) and c.lo) or ((a.lo and b.lo.inv()) and c.lo.inv())
        val expHi = ((a.hi and b.hi) and c.hi) or ((a.hi and b.hi.inv()) and c.hi.inv())
        val resTrue = loaderB.invoke(instB, "bitSelectOps", a, b, c, 1) as wasm2kt.runtime.aot.V128Result
        assertEquals(expLo, resTrue.lo)
        assertEquals(expHi, resTrue.hi)
        val resFalse = loaderB.invoke(instB, "bitSelectOps", a, b, c, 0) as wasm2kt.runtime.aot.V128Result
        assertEquals(expLo.inv(), resFalse.lo)
        assertEquals(expHi.inv(), resFalse.hi)

        // 2. Recursive v128 return (reentrancy safety of reusable inst.v128Ret)
        val rec = loaderB.invoke(instB, "recursiveXor", 5, wasm2kt.runtime.aot.V128Result(0x10L, 0x20L)) as wasm2kt.runtime.aot.V128Result
        val xor1to5 = 1 xor 2 xor 3 xor 4 xor 5 // == 1
        val splat1 = (xor1to5.toLong() and 0xFFFF_FFFFL) or (xor1to5.toLong() shl 32)
        assertEquals(0x10L xor splat1, rec.lo)
        assertEquals(0x20L xor splat1, rec.hi)

        // 3. Multi-value (v128, i32, v128)
        val mv = loaderB.invoke(instB, "multiValueCall", wasm2kt.runtime.aot.V128Result(0x1234L, 0L))!!
        assertEquals(0x1234L, mv.javaClass.getField("v0_lo").getLong(mv))
        assertEquals(0L, mv.javaClass.getField("v0_hi").getLong(mv))
        assertEquals(1, mv.javaClass.getField("v1").getInt(mv))
        assertEquals(0x1234L.inv(), mv.javaClass.getField("v2_lo").getLong(mv))
        assertEquals((-1L), mv.javaClass.getField("v2_hi").getLong(mv))

        // 4. Splat + extract_lane_s/u + replace_lane across i8x16, i32x4, i64x2, f32x4, f64x2
        val splatRes = loaderB.invoke(instB, "splatLaneOps", 0xFE, 0x0102_0304_0506_0708L, 1.5f, -2.25) as wasm2kt.runtime.aot.V128Result
        // lane0 (i32) = (byte)0xFF = -1; lane1 (i32) = 0xFF = 255 -> lo = (255L << 32) | 0xFFFF_FFFFL
        assertEquals((255L shl 32) or 0xFFFF_FFFFL, splatRes.lo)
        assertEquals(java.lang.Double.doubleToRawLongBits(-2.25), splatRes.hi)

        // 5. Local and cross-module call_indirect with v128 (including fresh snapshot copy on invokeIndirect)
        val tab = loaderB.exportedTable<wasm2kt.runtime.aot.FuncRef>(instB, "tab")
        tab.set(1, wasm2kt.runtime.aot.FuncRef.core(instA, 0, "(XX)X"))
        val localInd = loaderB.invoke(instB, "callIndirectV128", 0, a, b) as wasm2kt.runtime.aot.V128Result
        assertEquals(a.lo xor b.lo, localInd.lo)
        assertEquals(a.hi xor b.hi, localInd.hi)
        val foreignInd = loaderB.invoke(instB, "callIndirectV128", 1, a, b) as wasm2kt.runtime.aot.V128Result
        assertEquals(a.lo xor b.lo, foreignInd.lo)
        assertEquals(a.hi xor b.hi, foreignInd.hi)

        // Verify CoreModuleInstance.invokeIndirect returns fresh V128Result snapshots that don't alias
        val coreA = instA as wasm2kt.runtime.aot.CoreModuleInstance
        val snap1 = coreA.invokeIndirect(0, arrayOf(a, b))!![0] as wasm2kt.runtime.aot.V128Result
        val snap2 = coreA.invokeIndirect(0, arrayOf(c, b))!![0] as wasm2kt.runtime.aot.V128Result
        org.junit.jupiter.api.Assertions.assertNotSame(snap1, snap2)
        assertEquals(a.lo xor b.lo, snap1.lo)
        assertEquals(c.lo xor b.lo, snap2.lo)
        val mvSnap = coreA.invokeIndirect(1, arrayOf(a))!!
        assertEquals(a, mvSnap[0])
        assertEquals(1, mvSnap[1])
        assertEquals(wasm2kt.runtime.aot.V128Result(a.lo.inv(), a.hi.inv()), mvSnap[2])

        // 6. Globals (imported const, imported var, private mut, shared mut)
        val g0 = loaderB.invoke(instB, "globalV128Ops", 0, a) as wasm2kt.runtime.aot.V128Result
        assertEquals(0x1111_2222_3333_4444L, g0.lo)
        assertEquals(0x5555_6666_7777_8888L, g0.hi)
        val g1 = loaderB.invoke(instB, "globalV128Ops", 1, a) as wasm2kt.runtime.aot.V128Result
        assertEquals(a, g1)
        assertEquals(a.lo, impVarGlobal.lo)
        assertEquals(a.hi, impVarGlobal.hi)
        val g2 = loaderB.invoke(instB, "globalV128Ops", 2, b) as wasm2kt.runtime.aot.V128Result
        assertEquals(b, g2)
        val g3 = loaderB.invoke(instB, "globalV128Ops", 3, c) as wasm2kt.runtime.aot.V128Result
        assertEquals(c, g3)
        val sharedCell = loaderB.exportedGlobalCell(instB, "sharedV128") as wasm2kt.runtime.aot.V128Global
        assertEquals(c.lo, sharedCell.lo)
        assertEquals(c.hi, sharedCell.hi)

        // 7. SIMD memory loads, stores, lanes, atomic OOB, and hoisted growable memory loop
        val mem0 = loaderB.exportedMemory(instB, "mem0")
        val pattern = wasm2kt.runtime.aot.V128Result(0x80_7F_FF_01_FE_02_81_03uL.toLong(), 0xDEAD_BEEF_1234_5678uL.toLong())
        loaderB.invoke(instB, "memStoreOps", 0, pattern)
        assertEquals(0xDEAD_BEEFu.toInt(), mem0.loadI32(16))
        val loadedFull = loaderB.invoke(instB, "memLoadKind", 0) as wasm2kt.runtime.aot.V128Result
        assertEquals(pattern, loadedFull)
        val loaded8x8s = loaderB.invoke(instB, "memLoadKind", 1) as wasm2kt.runtime.aot.V128Result
        assertEquals(0xFFFE_0002_FF81_0003uL.toLong(), loaded8x8s.lo)
        assertEquals(0xFF80_007F_FFFF_0001uL.toLong(), loaded8x8s.hi)
        val loaded8x8u = loaderB.invoke(instB, "memLoadKind", 2) as wasm2kt.runtime.aot.V128Result
        assertEquals(0x00FE_0002_0081_0003L, loaded8x8u.lo)
        assertEquals(0x0080_007F_00FF_0001L, loaded8x8u.hi)
        val loaded16x4s = loaderB.invoke(instB, "memLoadKind", 3) as wasm2kt.runtime.aot.V128Result
        assertEquals(0xFFFF_FE02_FFFF_8103uL.toLong(), loaded16x4s.lo)
        assertEquals(0xFFFF_807F_FFFF_FF01uL.toLong(), loaded16x4s.hi)
        val loaded16x4u = loaderB.invoke(instB, "memLoadKind", 4) as wasm2kt.runtime.aot.V128Result
        assertEquals(0x0000_FE02_0000_8103L, loaded16x4u.lo)
        assertEquals(0x0000_807F_0000_FF01L, loaded16x4u.hi)
        val loaded32x2s = loaderB.invoke(instB, "memLoadKind", 5) as wasm2kt.runtime.aot.V128Result
        assertEquals(0xFFFF_FFFF_FE02_8103uL.toLong(), loaded32x2s.lo)
        assertEquals(0xFFFF_FFFF_807F_FF01uL.toLong(), loaded32x2s.hi)
        val loaded32x2u = loaderB.invoke(instB, "memLoadKind", 6) as wasm2kt.runtime.aot.V128Result
        assertEquals(0x0000_0000_FE02_8103L, loaded32x2u.lo)
        assertEquals(0x0000_0000_807F_FF01L, loaded32x2u.hi)
        val loaded8Splat = loaderB.invoke(instB, "memLoadKind", 7) as wasm2kt.runtime.aot.V128Result
        assertEquals(0x0303_0303_0303_0303L, loaded8Splat.lo)
        assertEquals(0x0303_0303_0303_0303L, loaded8Splat.hi)
        val loaded16Splat = loaderB.invoke(instB, "memLoadKind", 8) as wasm2kt.runtime.aot.V128Result
        assertEquals(0x8103_8103_8103_8103uL.toLong(), loaded16Splat.lo)
        assertEquals(0x8103_8103_8103_8103uL.toLong(), loaded16Splat.hi)
        val loaded32Splat = loaderB.invoke(instB, "memLoadKind", 9) as wasm2kt.runtime.aot.V128Result
        assertEquals(0xFE02_8103_FE02_8103uL.toLong(), loaded32Splat.lo)
        assertEquals(0xFE02_8103_FE02_8103uL.toLong(), loaded32Splat.hi)
        val loaded64Splat = loaderB.invoke(instB, "memLoadKind", 10) as wasm2kt.runtime.aot.V128Result
        assertEquals(pattern.lo, loaded64Splat.lo)
        assertEquals(pattern.lo, loaded64Splat.hi)
        val loaded32Zero = loaderB.invoke(instB, "memLoadKind", 11) as wasm2kt.runtime.aot.V128Result
        assertEquals(pattern.lo and 0xFFFF_FFFFL, loaded32Zero.lo)
        assertEquals(0L, loaded32Zero.hi)
        val loaded64Zero = loaderB.invoke(instB, "memLoadKind", 12) as wasm2kt.runtime.aot.V128Result
        assertEquals(pattern.lo, loaded64Zero.lo)
        assertEquals(0L, loaded64Zero.hi)
        val loadedLanes = loaderB.invoke(instB, "memLoadKind", 13) as wasm2kt.runtime.aot.V128Result
        assertEquals(0x0000_0000_FE02_0003L, loadedLanes.lo)
        assertEquals(0L, loadedLanes.hi)
        val loaded64Lane = loaderB.invoke(instB, "memLoadKind", 14) as wasm2kt.runtime.aot.V128Result
        assertEquals(0L, loaded64Lane.lo)
        assertEquals(pattern.hi, loaded64Lane.hi)

        // Atomic OOB store on fixed mem0 does not corrupt tail bytes
        val tail = LinearMemory.PAGE_SIZE - 8
        mem0.storeI64(tail, 0x55AA_55AA_55AA_55AAL)
        assertThrows<ComponentTrapException> { loaderB.invoke(instB, "memStoreOps", tail, pattern) }
        assertEquals(0x55AA_55AA_55AA_55AAL, mem0.loadI64(tail))

        // Hoisted growable memory loop
        val mem1 = loaderB.exportedMemory(instB, "mem1")
        wasm2kt.runtime.aot.storeV128(0, 0x11L, 0x22L, mem1)
        wasm2kt.runtime.aot.storeV128(16, 0x33L, 0x44L, mem1)
        wasm2kt.runtime.aot.storeV128(32, 0x55L, 0x66L, mem1)
        val loopRes = loaderB.invoke(instB, "hoistedLoopLoad", 3) as wasm2kt.runtime.aot.V128Result
        assertEquals(0x11L xor 0x33L xor 0x55L, loopRes.lo)
        assertEquals(0x22L xor 0x44L xor 0x66L, loopRes.hi)
    }

    @Test
    fun `handles overflow v128 parameters and IrMethodSplitter frame-backed v128 locals`() {
        val V128 = 0x7B
        // 65 v128 parameters (60 direct = 240 JVM slots, 5 overflow into AotSpillFrame.v128)
        // plus 10 extra v128 locals (> 64 total locals -> triggers LocalFrameLayout when split!)
        val paramCount = 65
        val extraLocals = 10
        val body = buildList {
            // Initialize acc (local 65) from param 0
            addAll(listOf(0x20, 0x00, 0x21, 65))
            // XOR all 65 params repeatedly enough times to force splitting under targetMethodBytes=600
            repeat(6) { round ->
                for (p in 0 until paramCount) {
                    addAll(listOf(0x20, 65, 0x20, p, 0xFD, 0x51, 0x21, 65))
                }
                // Touch an extra v128 local to keep multiple frame-backed v128 locals live across splits
                val scratchLocal = 66 + (round % (extraLocals - 1))
                addAll(listOf(0x20, 65, 0x20, 65, 0x22, scratchLocal, 0xFD, 0x51, 0x21, 65))
                // Re-accumulate param 64 (overflow param) into local 65 so result is non-zero
                addAll(listOf(0x20, 65, 0x20, 64, 0xFD, 0x51, 0x21, 65))
            }
            addAll(listOf(0x20, 65))
        }
        val mod = wasmModule(
            1 to typeSection(funcType(List(paramCount) { V128 }, listOf(V128))),
            3 to funcSection(0),
            7 to exportSection("wideV128Split" to (0x00 to 0)),
            10 to codeSection(codeBody(listOf(extraLocals to V128), body)),
        )
        val compiled = AotCoreCompiler.compile(
            CoreWasmParser.parse(mod, 0),
            "wasm2kt.test.simd.split",
            "CoreSplit",
            options = AotCompileOptions(targetMethodBytes = 600, verifyClasses = true),
        )
        assertTrue(compiled.stats.splitFunctions >= 1, "Expected wide v128 function to be split into helpers")
        assertTrue(compiled.stats.generatedSplitHelpers >= 2, "Expected multiple split helpers")

        val loader = CompiledModuleLoader(compiled)
        val inst = loader.instantiate()
        val args = Array<Any?>(paramCount) { idx ->
            wasm2kt.runtime.aot.V128Result(
                lo = (idx + 1).toLong() * 0x0101_0101L,
                hi = (idx + 100).toLong() * 0x1000_0001L,
            )
        }
        // In each round: local65 ^= all params, then local65 ^= local65 (=> 0!), then local65 ^= param64!
        // So after all 6 rounds, local65 MUST equal param64 (the 5th overflow v128 param)!
        val res = loader.invoke(inst, "wideV128Split", *args) as wasm2kt.runtime.aot.V128Result
        val expected = args[64] as wasm2kt.runtime.aot.V128Result
        assertEquals(expected.lo, res.lo)
        assertEquals(expected.hi, res.hi)

        // Also test non-frame-backed splitting (<= 64 locals -> direct-param helpers + DirectLiveOut/SpillAndExitCode with v128)
        val smallBody = buildList {
            // 4 v128 locals (params 0, 1; locals 2, 3), repeated XOR/OR/NOT steps to force splitting
            addAll(listOf(0x20, 0x00, 0x21, 0x02))
            addAll(listOf(0x20, 0x01, 0x21, 0x03))
            repeat(60) {
                addAll(listOf(0x20, 0x02, 0x20, 0x03, 0xFD, 0x51, 0x21, 0x02)) // l2 ^= l3
                addAll(listOf(0x20, 0x03, 0x20, 0x02, 0xFD, 0x51, 0x21, 0x03)) // l3 ^= l2
            }
            addAll(listOf(0x20, 0x02, 0x20, 0x03, 0xFD, 0x51))
        }
        val smallMod = wasmModule(
            1 to typeSection(funcType(listOf(V128, V128), listOf(V128))),
            3 to funcSection(0),
            7 to exportSection("directV128Split" to (0x00 to 0)),
            10 to codeSection(codeBody(listOf(2 to V128), smallBody)),
        )
        val compiledSmall = AotCoreCompiler.compile(
            CoreWasmParser.parse(smallMod, 0),
            "wasm2kt.test.simd.splitdirect",
            "CoreSplitDirect",
            options = AotCompileOptions(targetMethodBytes = 400, verifyClasses = true),
        )
        assertTrue(compiledSmall.stats.splitFunctions >= 1, "Expected direct-param v128 function to split")
        val smallLoader = CompiledModuleLoader(compiledSmall)
        val smallInst = smallLoader.instantiate()
        val p0 = wasm2kt.runtime.aot.V128Result(0x1111_2222_3333_4444L, 0x5555_6666_7777_8888L)
        val p1 = wasm2kt.runtime.aot.V128Result(0x9999_AAAA_BBBB_CCCCuL.toLong(), 0xDDDD_EEEE_FFFF_0000uL.toLong())
        var e2Lo = p0.lo; var e2Hi = p0.hi; var e3Lo = p1.lo; var e3Hi = p1.hi
        repeat(60) {
            e2Lo = e2Lo xor e3Lo; e2Hi = e2Hi xor e3Hi
            e3Lo = e3Lo xor e2Lo; e3Hi = e3Hi xor e2Hi
        }
        val smallRes = smallLoader.invoke(smallInst, "directV128Split", p0, p1) as wasm2kt.runtime.aot.V128Result
        assertEquals(e2Lo xor e3Lo, smallRes.lo)
        assertEquals(e2Hi xor e3Hi, smallRes.hi)

        // Single-live-out v128 split (exercises ReturnShape.DirectLiveOut(V128)) + excess v128 stack unwind on br
        val singleLiveOutBody = buildList {
            // block (result v128): push dummy v128, push real v128, br 0 (unwinds excess v128!)
            addAll(listOf(0x02, V128, 0x20, 0x00, 0x20, 0x00, 0x0C, 0x00, 0x0B))
            addAll(listOf(0x21, 0x00))
            // Repeatedly mutate local 0 alone so split helpers have single live-out local 0 -> DirectLiveOut(V128)
            repeat(80) {
                addAll(listOf(0x20, 0x00, 0xFD, 0x4D, 0x21, 0x00)) // v128.not
                addAll(listOf(0x20, 0x00, 0x41, 0x7F, 0xFD, 0x10, 0xFD, 0x51, 0x21, 0x00)) // xor i16x8.splat(0x7F)
            }
            // Verify i16x8.extract_lane_s/u, i16x8.replace_lane, i32x4.extract_lane, i64x2.extract_lane/replace_lane,
            // f32x4.splat/extract_lane/replace_lane (including sNaN bit preservation!)
            addAll(listOf(0x20, 0x00))
        }
        val singleMod = wasmModule(
            1 to typeSection(
                funcType(listOf(V128), listOf(V128)),
                funcType(listOf(I32, F32, I64), listOf(V128)),
            ),
            3 to funcSection(0, 1),
            7 to exportSection(
                "singleLiveOutV128" to (0x00 to 0),
                "lanesAndSnan" to (0x00 to 1),
            ),
            10 to codeSection(
                codeBody(emptyList(), singleLiveOutBody),
                // lanesAndSnan(i16v, f32v, i64v):
                // lane0_16 = extract_s(splat_i16(i16v), 5), lane1_16 = extract_u(splat_i16(i16v), 7)
                // lane1_32 = f32x4.extract_lane 2 (f32x4.splat(f32v)) -> f32x4.replace_lane 1
                // lane1_64 = i64x2.extract_lane 0 (i64x2.splat(i64v)) -> i64x2.replace_lane 1
                codeBody(
                    listOf(1 to V128),
                    listOf(
                        0x20, 0x00, 0xFD, 0x10, 0x21, 0x03, // l3 = i16x8.splat(i16v)
                        0x20, 0x03, 0x20, 0x03, 0xFD, 0x18, 5, 0xFD, 0x1A, 0, // replace_lane 0 with extract_s(5)
                        0x20, 0x03, 0xFD, 0x19, 7, 0xFD, 0x1A, 1, // replace_lane 1 with extract_u(7)
                        0x20, 0x01, 0xFD, 0x13, 0xFD, 0x1F, 2, 0xFD, 0x20, 1, // f32x4.replace_lane 1 with f32v (sNaN preserved)
                        0x20, 0x02, 0xFD, 0x12, 0xFD, 0x1D, 0, 0xFD, 0x1E, 1, // i64x2.replace_lane 1 with i64v
                    ),
                ),
            ),
        )
        val compiledSingle = AotCoreCompiler.compile(
            CoreWasmParser.parse(singleMod, 0),
            "wasm2kt.test.simd.single",
            "CoreSingle",
            options = AotCompileOptions(targetMethodBytes = 350, verifyClasses = true),
        )
        assertTrue(compiledSingle.stats.splitFunctions >= 1, "Expected single-live-out v128 function to split")
        val singleLoader = CompiledModuleLoader(compiledSingle)
        val singleInst = singleLoader.instantiate()
        // 80 is even, so (not ^ splat) applied 80 times cancels out to identity!
        val singleRes = singleLoader.invoke(singleInst, "singleLiveOutV128", p0) as wasm2kt.runtime.aot.V128Result
        assertEquals(p0, singleRes)

        val snanBits = 0x7F80_0123
        val lanesRes = singleLoader.invoke(
            singleInst,
            "lanesAndSnan",
            0x8001,
            java.lang.Float.intBitsToFloat(snanBits),
            0x1234_5678_9ABC_DEF0L,
        ) as wasm2kt.runtime.aot.V128Result
        assertEquals((snanBits.toLong() shl 32) or 0x8001_8001L, lanesRes.lo)
        assertEquals(0x1234_5678_9ABC_DEF0L, lanesRes.hi)
    }

    @Test
    fun `compiles, verifies, and executes Relaxed SIMD FMA and integer dot instructions with isolated FMA calls`() {
        val V128 = 0x7B
        val mod = wasmModule(
            1 to typeSection(
                funcType(listOf(F32, F32, F32), listOf(F32)),       // 0: f32 fma/nmadd
                funcType(listOf(F64, F64, F64), listOf(F64)),       // 1: f64 fma/nmadd
                funcType(listOf(V128, V128), listOf(V128)),         // 2: dot i16x8
                funcType(listOf(V128, V128, V128), listOf(V128)),   // 3: dot_add i32x4
                funcType(listOf(V128), listOf(V128)),               // 4: relaxed_trunc_*
            ),
            3 to funcSection(0, 0, 1, 1, 2, 3, 4, 4, 4, 4),
            7 to exportSection(
                "f32Madd" to (0x00 to 0),
                "f32Nmadd" to (0x00 to 1),
                "f64Madd" to (0x00 to 2),
                "f64Nmadd" to (0x00 to 3),
                "dotI16" to (0x00 to 4),
                "dotAddI32" to (0x00 to 5),
                "truncF32S" to (0x00 to 6),
                "truncF32U" to (0x00 to 7),
                "truncF64SZero" to (0x00 to 8),
                "truncF64UZero" to (0x00 to 9),
            ),
            10 to codeSection(
                // 0: f32x4.extract_lane 0 (f32x4.relaxed_madd(splat(a), splat(b), splat(c)))
                codeBody(
                    emptyList(),
                    listOf(
                        0x20, 0x00, 0xFD, 0x13,
                        0x20, 0x01, 0xFD, 0x13,
                        0x20, 0x02, 0xFD, 0x13,
                        0xFD, 0x85, 0x02,
                        0xFD, 0x1F, 0x00,
                    ),
                ),
                // 1: f32x4.relaxed_nmadd
                codeBody(
                    emptyList(),
                    listOf(
                        0x20, 0x00, 0xFD, 0x13,
                        0x20, 0x01, 0xFD, 0x13,
                        0x20, 0x02, 0xFD, 0x13,
                        0xFD, 0x86, 0x02,
                        0xFD, 0x1F, 0x00,
                    ),
                ),
                // 2: f64x2.relaxed_madd
                codeBody(
                    emptyList(),
                    listOf(
                        0x20, 0x00, 0xFD, 0x14,
                        0x20, 0x01, 0xFD, 0x14,
                        0x20, 0x02, 0xFD, 0x14,
                        0xFD, 0x87, 0x02,
                        0xFD, 0x21, 0x00,
                    ),
                ),
                // 3: f64x2.relaxed_nmadd
                codeBody(
                    emptyList(),
                    listOf(
                        0x20, 0x00, 0xFD, 0x14,
                        0x20, 0x01, 0xFD, 0x14,
                        0x20, 0x02, 0xFD, 0x14,
                        0xFD, 0x88, 0x02,
                        0xFD, 0x21, 0x00,
                    ),
                ),
                // 4: i16x8.relaxed_dot_i8x16_i7x16_s (0xFD 0x112 = 0xFD 0x92 0x02)
                codeBody(emptyList(), listOf(0x20, 0x00, 0x20, 0x01, 0xFD, 0x92, 0x02)),
                // 5: i32x4.relaxed_dot_i8x16_i7x16_add_s (0xFD 0x113 = 0xFD 0x93 0x02)
                codeBody(emptyList(), listOf(0x20, 0x00, 0x20, 0x01, 0x20, 0x02, 0xFD, 0x93, 0x02)),
                // 6..9: i32x4.relaxed_trunc_{f32x4_s,f32x4_u,f64x2_s_zero,f64x2_u_zero} (0xFD 0x101..0x104)
                codeBody(emptyList(), listOf(0x20, 0x00, 0xFD, 0x81, 0x02)),
                codeBody(emptyList(), listOf(0x20, 0x00, 0xFD, 0x82, 0x02)),
                codeBody(emptyList(), listOf(0x20, 0x00, 0xFD, 0x83, 0x02)),
                codeBody(emptyList(), listOf(0x20, 0x00, 0xFD, 0x84, 0x02)),
            ),
        )
        val ir = CoreWasmParser.parse(mod, 0)
        assertTrue(wasm2kt.tooling.ir.WasmIrDump.dump(ir).contains("f32x4.relaxed_madd"))
        val compiled = AotCoreCompiler.compile(
            ir,
            "wasm2kt.test.relaxed",
            "CoreRelaxed",
            options = AotCompileOptions(verifyClasses = true),
        )
        AotCoreCompiler.verifyAll(compiled)

        // Confirm only the 4 FMA functions reference WasmRelaxedSimdFmaOps; integer dot and trunc ops stay in :runtime-aot (API 26).
        val fgBytes = compiled.classes.entries.single { it.key.contains("FuncGroup_") }.value
        val cn = ClassNode()
        ClassReader(fgBytes).accept(cn, 0)
        fun ownersOf(methodName: String): Set<String> =
            cn.methods.single { it.name == methodName }.instructions.toArray()
                .filterIsInstance<org.objectweb.asm.tree.MethodInsnNode>()
                .mapTo(HashSet()) { it.owner }
        assertTrue(AotNames.RELAXED_SIMD_FMA_OPS_INTERNAL in ownersOf("func_0"))
        assertTrue(AotNames.RELAXED_SIMD_FMA_OPS_INTERNAL in ownersOf("func_1"))
        assertTrue(AotNames.RELAXED_SIMD_FMA_OPS_INTERNAL in ownersOf("func_2"))
        assertTrue(AotNames.RELAXED_SIMD_FMA_OPS_INTERNAL in ownersOf("func_3"))
        for (idx in 4..9) {
            assertFalse(AotNames.RELAXED_SIMD_FMA_OPS_INTERNAL in ownersOf("func_$idx"))
        }
        assertTrue(AotNames.SIMD_INT_OPS_INTERNAL in ownersOf("func_4"))
        assertTrue(AotNames.SIMD_INT_OPS_INTERNAL in ownersOf("func_5"))

        val loader = CompiledModuleLoader(compiled)
        val inst = loader.instantiate()

        // Single-rounding FMA check: (1 + 2^-23)^2 - (1 + 2^-22) == 2^-46 (double rounding would give 0.0f)
        val onePlusUlpF = java.lang.Float.intBitsToFloat(0x3F80_0001)
        val cF = -(1.0f + 2.0f * (onePlusUlpF - 1.0f))
        assertEquals(java.lang.Math.scalb(1.0f, -46), loader.invoke(inst, "f32Madd", onePlusUlpF, onePlusUlpF, cF))
        assertEquals(java.lang.Math.scalb(1.0f, -46), loader.invoke(inst, "f32Nmadd", -onePlusUlpF, onePlusUlpF, cF))
        // Signed zero nmadd(+0.0, +0.0, +0.0) == +0.0
        assertEquals(0, java.lang.Float.floatToRawIntBits(loader.invoke(inst, "f32Nmadd", +0.0f, +0.0f, +0.0f) as Float))

        val onePlusUlpD = java.lang.Double.longBitsToDouble(0x3FF0_0000_0000_0001L)
        val cD = -(1.0 + 2.0 * (onePlusUlpD - 1.0))
        assertEquals(java.lang.Math.scalb(1.0, -104), loader.invoke(inst, "f64Madd", onePlusUlpD, onePlusUlpD, cD))
        assertEquals(0L, java.lang.Double.doubleToRawLongBits(loader.invoke(inst, "f64Nmadd", +0.0, +0.0, +0.0) as Double))

        // Integer dot: a = [2, -3, 4, 5, ...], b = [10, 20, 30, 40, ...], c = [100, 200, 300, 400]
        val aVec = wasm2kt.runtime.aot.V128Result(0x0101_0101_0504_FD02L, 0x0202_0202_0303_0303L)
        val bVec = wasm2kt.runtime.aot.V128Result(0x0101_0101_281E_140AL, 0x0101_0101_0101_0101L)
        val cVec = wasm2kt.runtime.aot.V128Result((200L shl 32) or 100L, (400L shl 32) or 300L)
        val dot16 = loader.invoke(inst, "dotI16", aVec, bVec) as wasm2kt.runtime.aot.V128Result
        // lane0 = 2*10 + (-3)*20 = -40 (0xFFD8), lane1 = 4*30 + 5*40 = 320 (0x0140), lane2 = 2, lane3 = 2
        assertEquals((2L shl 48) or (2L shl 32) or (0x0140L shl 16) or 0xFFD8L, dot16.lo)
        val dotAdd32 = loader.invoke(inst, "dotAddI32", aVec, bVec, cVec) as wasm2kt.runtime.aot.V128Result
        // lane0 = 100 + (-40 + 320) = 380, lane1 = 200 + 4 = 204; hi: lane2 = 300 + 12 = 312, lane3 = 400 + 8 = 408
        assertEquals((204L shl 32) or 380L, dotAdd32.lo)
        assertEquals((408L shl 32) or 312L, dotAdd32.hi)

        // Runtime execution of i32x4.relaxed_trunc_* (0xFD 0x101..0x104): finite, negative, saturation, NaN, zeroed high lanes
        fun packF32(f0: Float, f1: Float): Long =
            (java.lang.Float.floatToRawIntBits(f0).toLong() and 0xFFFF_FFFFL) or
                (java.lang.Float.floatToRawIntBits(f1).toLong() shl 32)
        val f32In = wasm2kt.runtime.aot.V128Result(packF32(-12.75f, 42.9f), packF32(Float.NaN, 1e20f))
        val truncF32S = loader.invoke(inst, "truncF32S", f32In) as wasm2kt.runtime.aot.V128Result
        assertEquals((-12L and 0xFFFF_FFFFL) or (42L shl 32), truncF32S.lo)
        assertEquals((Int.MAX_VALUE.toLong() shl 32) or 0L, truncF32S.hi)
        val truncF32U = loader.invoke(inst, "truncF32U", f32In) as wasm2kt.runtime.aot.V128Result
        assertEquals(0L or (42L shl 32), truncF32U.lo)
        assertEquals((-1L shl 32) or 0L, truncF32U.hi)

        val f64In = wasm2kt.runtime.aot.V128Result(
            java.lang.Double.doubleToRawLongBits(-99.5),
            java.lang.Double.doubleToRawLongBits(3_000_000_000.0),
        )
        val truncF64S = loader.invoke(inst, "truncF64SZero", f64In) as wasm2kt.runtime.aot.V128Result
        assertEquals((-99L and 0xFFFF_FFFFL) or (Int.MAX_VALUE.toLong() shl 32), truncF64S.lo)
        assertEquals(0L, truncF64S.hi)
        val truncF64U = loader.invoke(inst, "truncF64UZero", f64In) as wasm2kt.runtime.aot.V128Result
        assertEquals(0L or ((3_000_000_000L and 0xFFFF_FFFFL) shl 32), truncF64U.lo)
        assertEquals(0L, truncF64U.hi)
    }

    @Test
    fun `executes extended constant expressions referencing module-defined immutable globals across chunks, elem, and data`() {
        val V128 = 0x7B
        val EXTERNREF = 0x6F
        fun externrefTable(min: Int): List<Int> = listOf(EXTERNREF, 0x00) + uleb(min)
        fun f64LeBytes(rawBits: Long): List<Int> =
            (0 until 8).map { i -> ((rawBits ushr (i * 8)) and 0xFFL).toInt() }
        fun v128ConstBytes(lo: Long, hi: Long): List<Int> =
            listOf(0xFD, 0x0C) +
                (0 until 8).map { ((lo ushr (it * 8)) and 0xFFL).toInt() } +
                (0 until 8).map { ((hi ushr (it * 8)) and 0xFFL).toInt() }

        val v128Lo = 0x1122334455667788L
        val v128Hi = -0x66554433221100FFL

        // Imported globals:
        //   0: const i32 (base = 7)
        //   1: const externref (hostRef)
        // Defined globals:
        //   2: const i32 = g0 + 3 = 10
        //   3: const i32 = g2 * 4 - 2 = 38
        //   4: mut i32 (exported -> sharedGlobals) = g3 + g2 = 48
        //   5: const i64 = 1_000_000_000_000L
        //   6: const i64 = g5 * 3 - 500L
        //   7: const f32 = 3.25f
        //   8: const f32 = g7
        //   9: const f64 = -12.5
        //  10: const f64 = g9
        //  11: const v128 = (v128Lo, v128Hi)
        //  12: const v128 = g11
        //  13: mut v128 (exported -> boxed V128Global) = g12
        //  14: const funcref = ref.func 0
        //  15: const funcref = g14
        //  16: const externref = g1
        //  17: const externref = g16
        //  18..97: 80 chained const i32 globals crossing the 80-global chunk boundary (initGlobals_0 -> initGlobals_1):
        //     g18 = g2 + 1 (= 11), g19 = g18 + 1 (= 12), ..., g96 = g95 + 1 (= 89)
        //     g97 = g2 + g96 (= 99) -> references g2 (chunk 0) and g96 (chunk 1)
        val definedGlobals = mutableListOf<List<Int>>(
            globalDef(I32, false, listOf(0x23, 0x00, 0x41, 0x03, 0x6A, 0x0B)),
            globalDef(I32, false, listOf(0x23, 0x02, 0x41, 0x04, 0x6C, 0x41, 0x02, 0x6B, 0x0B)),
            globalDef(I32, true, listOf(0x23, 0x03, 0x23, 0x02, 0x6A, 0x0B)),
            globalDef(I64, false, listOf(0x42) + sleb(1_000_000_000_000L) + listOf(0x0B)),
            globalDef(I64, false, listOf(0x23, 0x05, 0x42, 0x03, 0x7E, 0x42) + sleb(500L) + listOf(0x7D, 0x0B)),
            globalDef(F32, false, listOf(0x43) + f32LeBytes(java.lang.Float.floatToRawIntBits(3.25f)) + listOf(0x0B)),
            globalDef(F32, false, listOf(0x23, 0x07, 0x0B)),
            globalDef(F64, false, listOf(0x44) + f64LeBytes(java.lang.Double.doubleToRawLongBits(-12.5)) + listOf(0x0B)),
            globalDef(F64, false, listOf(0x23, 0x09, 0x0B)),
            globalDef(V128, false, v128ConstBytes(v128Lo, v128Hi) + listOf(0x0B)),
            globalDef(V128, false, listOf(0x23, 0x0B, 0x0B)),
            globalDef(V128, true, listOf(0x23, 0x0C, 0x0B)),
            globalDef(FUNCREF, false, listOf(0xD2, 0x00, 0x0B)),
            globalDef(FUNCREF, false, listOf(0x23, 0x0E, 0x0B)),
            globalDef(EXTERNREF, false, listOf(0x23, 0x01, 0x0B)),
            globalDef(EXTERNREF, false, listOf(0x23, 0x10, 0x0B)),
        )
        // g18 = g2 + 1; g19..g96 = prev + 1
        definedGlobals += globalDef(I32, false, listOf(0x23, 0x02, 0x41, 0x01, 0x6A, 0x0B))
        for (gIdx in 19..96) {
            definedGlobals += globalDef(I32, false, listOf(0x23) + uleb(gIdx - 1) + listOf(0x41, 0x01, 0x6A, 0x0B))
        }
        // g97 = g2 + g96 (= 10 + 89 = 99)
        definedGlobals += globalDef(I32, false, listOf(0x23, 0x02, 0x23) + uleb(96) + listOf(0x6A, 0x0B))

        val mod = wasmModule(
            1 to typeSection(
                funcType(emptyList(), listOf(I32)),       // 0: () -> i32
                funcType(listOf(I32), listOf(I32)),       // 1: (i32) -> i32
                funcType(emptyList(), listOf(I64)),       // 2: () -> i64
                funcType(emptyList(), listOf(F32)),       // 3: () -> f32
                funcType(emptyList(), listOf(F64)),       // 4: () -> f64
                funcType(emptyList(), listOf(V128)),      // 5: () -> v128
                funcType(listOf(I32), listOf(EXTERNREF)), // 6: (i32) -> externref
                funcType(emptyList(), emptyList()),       // 7: () -> ()
            ),
            2 to importSection(
                globalImport("env", "base", I32, mutable = false),
                globalImport("env", "hostRef", EXTERNREF, mutable = false),
            ),
            3 to funcSection(0, 1, 2, 3, 4, 5, 6, 7, 0, 0),
            4 to tableSection(funcrefTable(16), externrefTable(8)),
            5 to memorySection(0x00 to 1, 0x00 to 1),
            6 to globalSection(*definedGlobals.toTypedArray()),
            7 to exportSection(
                "callTable0" to (0x00 to 1),
                "getG6" to (0x00 to 2),
                "getG8" to (0x00 to 3),
                "getG10" to (0x00 to 4),
                "getG13" to (0x00 to 5),
                "getExtSlot" to (0x00 to 6),
                "applyPassiveElem" to (0x00 to 7),
                "getG4" to (0x00 to 8),
                "getG97" to (0x00 to 9),
                "g4" to (0x03 to 4),
                "g13" to (0x03 to 13),
                "m0" to (0x02 to 0),
                "m1" to (0x02 to 1),
            ),
            9 to elementSection(
                // elem 0: active table 0 (flags=4 exprs), offset = g2 - 8 (= 2), item = [global.get 15]
                listOf(0x04, 0x23, 0x02, 0x41, 0x08, 0x6B, 0x0B, 0x01, 0x23, 0x0F, 0x0B),
                // elem 1: active table 1 (flags=6 table=1 reftype=externref exprs), offset = g2 - 9 (= 1), item = [global.get 17]
                listOf(0x06, 0x01, 0x23, 0x02, 0x41, 0x09, 0x6B, 0x0B, EXTERNREF, 0x01, 0x23, 0x11, 0x0B),
                // elem 2: passive funcref (flags=5), item = [global.get 15]
                listOf(0x05, FUNCREF, 0x01, 0x23, 0x0F, 0x0B),
            ),
            10 to codeSection(
                // 0: targetFn() -> 777
                codeBody(emptyList(), listOf(0x41) + sleb(777L)),
                // 1: callTable0(slot) -> call_indirect type 0 table 0
                codeBody(emptyList(), listOf(0x20, 0x00, 0x11, 0x00, 0x00)),
                // 2: getG6() -> global.get 6
                codeBody(emptyList(), listOf(0x23, 0x06)),
                // 3: getG8() -> global.get 8
                codeBody(emptyList(), listOf(0x23, 0x08)),
                // 4: getG10() -> global.get 10
                codeBody(emptyList(), listOf(0x23, 0x0A)),
                // 5: getG13() -> global.get 13
                codeBody(emptyList(), listOf(0x23, 0x0D)),
                // 6: getExtSlot(slot) -> table.get 1
                codeBody(emptyList(), listOf(0x20, 0x00, 0x25, 0x01)),
                // 7: applyPassiveElem() -> table.init elem=2 table=0 (dst=5, src=0, len=1)
                codeBody(emptyList(), listOf(0x41, 0x05, 0x41, 0x00, 0x41, 0x01, 0xFC, 0x0C, 0x02, 0x00)),
                // 8: getG4() -> global.get 4
                codeBody(emptyList(), listOf(0x23, 0x04)),
                // 9: getG97() -> global.get 97
                codeBody(emptyList(), listOf(0x23) + uleb(97)),
            ),
            11 to dataSection(
                // data 0: active mem 0, offset = g3 + 2 (= 40), bytes = "hello-g3"
                activeData(0, listOf(0x23, 0x03, 0x41, 0x02, 0x6A, 0x0B), "hello-g3".encodeToByteArray()),
                // data 1: active mem 1, offset = g97 (= 99, from initGlobals_1 chunk!), bytes = "chunk1"
                activeData(1, listOf(0x23) + uleb(97) + listOf(0x0B), "chunk1".encodeToByteArray()),
            ),
        )

        val ir = CoreWasmParser.parse(mod, moduleIndex = 0)
        val compiled = AotCoreCompiler.compile(
            ir,
            "wasm2kt.test.extconst.globals",
            "CoreExtConst",
            options = AotCompileOptions(verifyClasses = true),
        )
        AotCoreCompiler.verifyAll(compiled)

        val loader = CompiledModuleLoader(compiled)
        val hostSentinel = Any()
        val inst = loader.instantiate(7, hostSentinel)

        assertEquals(48, loader.invoke(inst, "getG4"))
        assertEquals(1_000_000_000_000L * 3L - 500L, loader.invoke(inst, "getG6"))
        assertEquals(3.25f, loader.invoke(inst, "getG8"))
        assertEquals(-12.5, loader.invoke(inst, "getG10"))
        assertEquals(wasm2kt.runtime.aot.V128Result(v128Lo, v128Hi), loader.invoke(inst, "getG13"))
        assertEquals(99, loader.invoke(inst, "getG97"))

        // Active elem 0 at slot 2 and passive elem 2 applied at slot 5 both resolved through g14 -> g15
        assertEquals(777, loader.invoke(inst, "callTable0", 2))
        loader.invoke(inst, "applyPassiveElem")
        assertEquals(777, loader.invoke(inst, "callTable0", 5))

        // Active elem 1 on externref table 1 at slot 1 resolved through imported g1 -> g16 -> g17
        assertSame(hostSentinel, loader.invoke(inst, "getExtSlot", 1))

        // Active data 0 (mem 0, offset 40) and active data 1 (mem 1, offset 99 from chunk 1 global)
        val m0 = loader.exportedMemory(inst, "m0")
        val m1 = loader.exportedMemory(inst, "m1")
        assertEquals("hello-g3", m0.readBytes(40, 8).decodeToString())
        assertEquals("chunk1", m1.readBytes(99, 6).decodeToString())
    }
}
