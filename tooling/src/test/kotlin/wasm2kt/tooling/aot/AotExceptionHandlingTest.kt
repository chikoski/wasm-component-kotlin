@file:OptIn(InternalWasm2KtApi::class)

package wasm2kt.tooling.aot

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import wasm2kt.runtime.aot.WasmException
import wasm2kt.runtime.canonical.InternalWasm2KtApi
import wasm2kt.tooling.ir.CoreWasmParser
import wasm2kt.tooling.ir.IrValType
import wasm2kt.tooling.ir.UnsupportedWasmFeatureException
import wasm2kt.tooling.ir.WasmIrDump
import java.lang.reflect.InvocationTargetException
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class AotExceptionHandlingTest {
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

    private fun strBytes(s: String): List<Int> {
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

    private fun typeSection(vararg entries: List<Int>): List<Int> =
        uleb(entries.size) + entries.flatMap { it }

    private fun funcType(params: List<Int>, results: List<Int>): List<Int> =
        listOf(0x60) + uleb(params.size) + params + uleb(results.size) + results

    private fun funcSection(vararg typeIndices: Int): List<Int> =
        uleb(typeIndices.size) + typeIndices.flatMap { uleb(it) }

    private fun tagSection(vararg typeIndices: Int): List<Int> =
        uleb(typeIndices.size) + typeIndices.flatMap { listOf(0x00) + uleb(it) }

    private fun exportSection(vararg exports: Triple<String, Int, Int>): List<Int> =
        uleb(exports.size) + exports.flatMap { (name, kind, idx) -> strBytes(name) + listOf(kind) + uleb(idx) }

    private fun codeSection(vararg bodies: List<Int>): List<Int> =
        uleb(bodies.size) + bodies.flatMap { uleb(it.size) + it }

    private fun codeBody(locals: List<Pair<Int, Int>>, ops: List<Int>): List<Int> =
        uleb(locals.size) + locals.flatMap { (c, t) -> uleb(c) + listOf(t) } + ops + listOf(0x0B)

    private fun compileAndLoad(
        wasm: ByteArray,
        pkg: String,
        prefix: String,
        options: AotCompileOptions = AotCompileOptions(verifyClasses = true),
    ): Pair<CompiledAotModule, Any> {
        val ir = CoreWasmParser.parse(wasm, moduleIndex = 0)
        val compiled = AotCoreCompiler.compile(ir, pkg, prefix, options = options)
        AotCoreCompiler.verifyAll(compiled)
        val loader = object : ClassLoader(AotCoreCompiler::class.java.classLoader) {
            override fun findClass(name: String): Class<*> {
                val bytes = compiled.classes[name.replace('.', '/')] ?: throw ClassNotFoundException(name)
                return defineClass(name, bytes, 0, bytes.size)
            }
        }
        val instCls = loader.loadClass(compiled.instanceBinaryName)
        val inst = try {
            instCls.constructors.single().newInstance()
        } catch (e: InvocationTargetException) {
            throw e.targetException
        }
        return compiled to inst
    }

    private fun invokeExport(compiled: CompiledAotModule, instance: Any, name: String, vararg args: Any?): Any? {
        val exp = compiled.exports.filterIsInstance<CompiledExport.Function>().single { it.name == name }
        val owner = instance.javaClass.classLoader.loadClass(exp.target.ownerInternalName.replace('/', '.'))
        val method = owner.methods.single { it.name == exp.target.methodName && it.parameterCount == args.size + 1 }
        return try {
            method.invoke(null, *args, instance)
        } catch (e: InvocationTargetException) {
            throw e.targetException
        }
    }

    @Test
    fun `IrMethodSplitter preserves local mutations before throw and supports try_table external exits`() {
        // Build a large function with only 4 locals (<= 64) containing:
        // 1. An outer block $outer (result i32)
        // 2. An outer try_table (catch $e_i32 $outer)
        //    - An inner block containing enough arithmetic to force IrMethodSplitter outlining
        //      under targetMethodBytes=200, which sets local 1 = 100 and then throws $e_i32(23).
        //    - A second large block containing an inner try_table whose catch targets $outer
        //      (exercising ExternalExitSpec from an outlined helper).
        // When param 0 == 0: path 1 executes (outlined helper writes local 1 = 100 then throws 23 -> outer catch returns local 1 + 23 = 123).
        // When param 0 == 1: path 2 executes (outlined helper's inner try_table catches $e_i32 and branches to $outer with payload 55 -> returns local 1 + 55 = 255).
        val paddingOps = ArrayList<Int>()
        repeat(25) {
            // local.set 2 (i32.add (local.get 2) (i32.const 1))
            paddingOps += listOf(0x20, 0x02, 0x41, 0x01, 0x6A, 0x21, 0x02)
        }

        val fnOps = buildList {
            // block $outer (result i32)
            addAll(listOf(0x02, 0x7F))
            //   try_table (blocktype void) (catch tag=0 label=0 [$outer])
            addAll(listOf(0x1F, 0x40, 0x01, 0x00, 0x00, 0x00))
            //     if (i32.eqz (local.get 0))
            addAll(listOf(0x20, 0x00, 0x45, 0x04, 0x40))
            //       then: heavy block -> local 1 = 100 -> throw $e_i32(23)
            addAll(paddingOps)
            addAll(listOf(0x41) + sleb(100) + listOf(0x21, 0x01))
            addAll(listOf(0x41) + sleb(23) + listOf(0x08, 0x00))
            //     else: heavy block -> local 1 = 200 -> inner try_table catching $e_i32 to $outer (depth 2: if=0, outer try_table=1, $outer=2)
            add(0x05)
            addAll(paddingOps)
            addAll(listOf(0x41) + sleb(200) + listOf(0x21, 0x01))
            //       inner try_table (blocktype void) (catch tag=0 label=2 [$outer])
            addAll(listOf(0x1F, 0x40, 0x01, 0x00, 0x00, 0x02))
            addAll(paddingOps)
            addAll(listOf(0x41) + sleb(55) + listOf(0x08, 0x00))
            add(0x0B) // end inner try_table
            add(0x0B) // end if
            add(0x0B) // end outer try_table
            addAll(listOf(0x41, 0x00)) // fallback 0
            add(0x0B) // end $outer
            // return caught_val + local 1
            addAll(listOf(0x20, 0x01, 0x6A))
        }

        val wasm = wasmModule(
            1 to typeSection(
                funcType(listOf(0x7F), emptyList()), // 0: tag (param i32)
                funcType(listOf(0x7F), listOf(0x7F)), // 1: func (param i32) (result i32)
            ),
            3 to funcSection(1),
            13 to tagSection(0),
            7 to exportSection(Triple("run", 0x00, 0)),
            10 to codeSection(codeBody(listOf(2 to 0x7F), fnOps)),
        )

        val (compiled, inst) = compileAndLoad(
            wasm,
            "wasm2kt.test.ehsplit",
            "EhSplit",
            AotCompileOptions(targetMethodBytes = 150, verifyClasses = true),
        )
        // Confirm IrMethodSplitter actually outlined helper methods.
        val fnClass = inst.javaClass.classLoader.loadClass(
            compiled.exports.filterIsInstance<CompiledExport.Function>().single().target.ownerInternalName.replace('/', '.'),
        )
        assertTrue(
            fnClass.declaredMethods.any { it.name.contains("_part") || it.name.contains("_helper") || it.name.contains('$') },
            "Expected outlined helper methods under targetMethodBytes=150, got: ${fnClass.declaredMethods.map { it.name }}",
        )

        assertEquals(123, invokeExport(compiled, inst, "run", 0))
        assertEquals(255, invokeExport(compiled, inst, "run", 1))
    }

    @Test
    fun `empty-body try_table with emitLineNumbers verifies cleanly under ASM`() {
        val wasm = wasmModule(
            1 to typeSection(funcType(emptyList(), listOf(0x7F))),
            3 to funcSection(0),
            7 to exportSection(Triple("empty", 0x00, 0)),
            10 to codeSection(
                codeBody(
                    emptyList(),
                    listOf(
                        0x02, 0x40, // block void
                        0x1F, 0x40, 0x01, 0x02, 0x00, // try_table (catch_all 0)
                        0x0B, // end try_table (completely empty body)
                        0x0B, // end block
                        0x41, 0x2A, // i32.const 42
                    ),
                ),
            ),
        )
        val (compiled, inst) = compileAndLoad(
            wasm,
            "wasm2kt.test.ehempty",
            "EhEmpty",
            AotCompileOptions(verifyClasses = true, emitLineNumbers = true),
        )
        assertEquals(42, invokeExport(compiled, inst, "empty"))
    }

    @Test
    fun `uncaught WasmException thrown from start function propagates WasmException`() {
        val wasm = wasmModule(
            1 to typeSection(funcType(emptyList(), emptyList())),
            3 to funcSection(0),
            13 to tagSection(0),
            8 to uleb(0), // start section: func 0
            10 to codeSection(codeBody(emptyList(), listOf(0x08, 0x00))), // throw 0
        )
        assertThrows<WasmException> {
            compileAndLoad(wasm, "wasm2kt.test.ehstart", "EhStart")
        }
    }

    @Test
    fun `name custom section subId 11 attaches debug names to defined tags`() {
        val subPayload = uleb(1) + uleb(0) + strBytes("my_error_tag")
        val nameSectionBody = strBytes("name") + listOf(11) + uleb(subPayload.size) + subPayload
        val wasm = wasmModule(
            1 to typeSection(funcType(listOf(0x7F), emptyList())),
            13 to tagSection(0),
            0 to nameSectionBody,
        )
        val ir = CoreWasmParser.parse(wasm, moduleIndex = 0)
        assertEquals("my_error_tag", ir.definedTags.single().debugName)
        val dump = WasmIrDump.dump(ir)
        assertTrue("tag[0] type=0 (i32)->()" in dump, dump)
    }

    @Test
    fun `all legacy exception-handling opcodes remain rejected with UnsupportedWasmFeatureException`() {
        val legacyOpcodes = listOf(
            0x06 to "TRY",
            0x07 to "CATCH",
            0x09 to "RETHROW",
            0x18 to "DELEGATE",
            0x19 to "CATCH_ALL",
        )
        for ((opcode, expectedName) in legacyOpcodes) {
            val wasm = wasmModule(
                1 to typeSection(funcType(emptyList(), emptyList())),
                3 to funcSection(0),
                10 to codeSection(codeBody(emptyList(), listOf(opcode))),
            )
            val err = assertThrows<UnsupportedWasmFeatureException>("opcode 0x${opcode.toString(16)}") {
                CoreWasmParser.parse(wasm, moduleIndex = 0)
            }
            assertEquals("exception-handling", err.feature)
            assertEquals(expectedName, err.instructionName)
        }
    }

    @Test
    fun `malformed tag section attributes and invalid try_table catch clauses fail validation`() {
        // Non-zero tag attribute (0x01)
        val badAttr = wasmModule(
            1 to typeSection(funcType(emptyList(), emptyList())),
            13 to listOf(1, 0x01, 0x00),
        )
        assertThrows<IllegalArgumentException> { CoreWasmParser.parse(badAttr) }

        // Out-of-range tag typeIndex
        val badTypeIdx = wasmModule(
            1 to typeSection(funcType(emptyList(), emptyList())),
            13 to listOf(1, 0x00, 0x05),
        )
        assertThrows<IllegalArgumentException> { CoreWasmParser.parse(badTypeIdx) }

        // Invalid try_table catch kind 0x04
        val badCatchKind = wasmModule(
            1 to typeSection(funcType(emptyList(), emptyList())),
            3 to funcSection(0),
            10 to codeSection(codeBody(emptyList(), listOf(0x1F, 0x40, 0x01, 0x04, 0x00, 0x0B))),
        )
        assertThrows<IllegalArgumentException> { CoreWasmParser.parse(badCatchKind) }

        // Valid nullexnref <: exnref in IrValType.isAssignableTo
        assertTrue(IrValType.NULLEXNREF.isAssignableTo(IrValType.EXNREF))
        assertTrue(!IrValType.EXNREF.isAssignableTo(IrValType.NULLEXNREF))
    }

    @Test
    fun `dead catch clauses after catch_all verify cleanly with trailing if and outlined helpers`() {
        // Case 1 (non-split): (catch_all $alive) followed by unreachable (catch $e $dead),
        // with a structured `if` after `$dead`.
        val nonSplitOps = listOf(
            0x02, 0x40, // block $dead (void)
            0x02, 0x40, // block $alive (void)
            0x1F, 0x40, 0x02, // try_table (void), 2 catches:
            0x02, 0x00, //   catch_all 0 ($alive)
            0x00, 0x00, 0x01, // catch tag=0 label=1 ($dead) — unreachable after catch_all
            0x08, 0x00, //   throw 0
            0x0B, // end try_table
            0x0B, // end $alive
            0x41, 0x07, 0x0F, // return 7
            0x0B, // end $dead (unreachable!)
            0x41, 0x01, 0x04, 0x7F, 0x41, 0x02, 0x05, 0x41, 0x03, 0x0B, // dead if (result i32)
        )

        // Case 2 (split): outlined helper containing (catch_all $alive) followed by unreachable
        // (catch $e_i32 $dead) targeting an outer value-bearing block.
        val paddingOps = ArrayList<Int>()
        repeat(25) {
            paddingOps += listOf(0x20, 0x00, 0x41, 0x01, 0x6A, 0x21, 0x00)
        }
        val splitOps = buildList {
            addAll(listOf(0x02, 0x7F)) // block $dead (result i32)
            addAll(listOf(0x02, 0x40)) // block $alive (void)
            addAll(paddingOps)
            // try_table (void) (catch_all $alive=0) (catch $e_i32=1 $dead=1)
            addAll(listOf(0x1F, 0x40, 0x02, 0x02, 0x00, 0x00, 0x01, 0x01))
            addAll(paddingOps)
            addAll(listOf(0x08, 0x00)) // throw $e0
            add(0x0B) // end try_table
            add(0x0B) // end $alive
            addAll(listOf(0x41, 0x09, 0x0F)) // return 9
            add(0x0B) // end $dead (unreachable, would have created dead ExternalExitSpec if not pruned!)
            addAll(listOf(0x41, 0x01, 0x6A)) // dead i32.add
        }

        val wasm = wasmModule(
            1 to typeSection(
                funcType(emptyList(), emptyList()), // 0: tag $e0 ()
                funcType(listOf(0x7F), emptyList()), // 1: tag $e_i32 (i32)
                funcType(emptyList(), listOf(0x7F)), // 2: () -> i32
            ),
            3 to funcSection(2, 2),
            13 to tagSection(0, 1),
            7 to exportSection(Triple("non_split", 0x00, 0), Triple("split", 0x00, 1)),
            10 to codeSection(
                codeBody(emptyList(), nonSplitOps),
                codeBody(listOf(1 to 0x7F), splitOps),
            ),
        )

        val (compiled, inst) = compileAndLoad(
            wasm,
            "wasm2kt.test.ehdeadcatch",
            "EhDeadCatch",
            AotCompileOptions(targetMethodBytes = 150, verifyClasses = true),
        )
        assertEquals(7, invokeExport(compiled, inst, "non_split"))
        assertEquals(9, invokeExport(compiled, inst, "split"))
    }

    @Test
    fun `catch targeting function body root works for single-value, multi-value with prefix, and outlined helper`() {
        // fn0: (func (result i32) (try_table (catch $e_i32 0) (throw $e_i32 42)) (i32.const 0))
        val fn0Ops = listOf(
            0x1F, 0x40, 0x01, 0x00, 0x00, 0x00, // try_table (void) (catch tag=0 label=0 [func root])
            0x41, 0x2A, 0x08, 0x00, // throw 0 (42)
            0x0B, // end try_table
            0x41, 0x00, // fallback 0
        )

        // fn1: (func (result i32 exnref) (i32.const 99) (try_table (catch_ref $e_i32 0) (throw $e_i32 77)) (drop) (unreachable))
        val fn1Ops = listOf(
            0x41) + sleb(99) + listOf( // non-empty operand stack prefix before try_table
            0x1F, 0x40, 0x01, 0x01, 0x00, 0x00, // try_table (void) (catch_ref tag=0 label=0 [func root])
            0x41) + sleb(77) + listOf(0x08, 0x00, // throw 0 (77)
            0x0B, // end try_table
            0x1A, 0x00, // drop; unreachable
        )

        // fn2: large function forcing IrMethodSplitter outlining where an outlined helper's
        // try_table catches directly to function body root (blockId == 0).
        val paddingOps = ArrayList<Int>()
        repeat(25) {
            paddingOps += listOf(0x20, 0x00, 0x41, 0x01, 0x6A, 0x21, 0x00)
        }
        val fn2Ops = buildList {
            addAll(paddingOps)
            addAll(listOf(0x1F, 0x40, 0x01, 0x00, 0x00, 0x00)) // try_table (catch $e_i32 0 [func root])
            addAll(paddingOps)
            addAll(listOf(0x41) + sleb(55) + listOf(0x08, 0x00)) // throw $e_i32 (55)
            add(0x0B)
            addAll(listOf(0x41, 0x00))
        }

        val wasm = wasmModule(
            1 to typeSection(
                funcType(listOf(0x7F), emptyList()), // 0: tag $e_i32 (param i32)
                funcType(emptyList(), listOf(0x7F)), // 1: () -> i32
                funcType(emptyList(), listOf(0x7F, 0x69)), // 2: () -> (i32, exnref)
            ),
            3 to funcSection(1, 2, 1),
            13 to tagSection(0),
            7 to exportSection(
                Triple("root_single", 0x00, 0),
                Triple("root_multi_prefix", 0x00, 1),
                Triple("root_outlined", 0x00, 2),
            ),
            10 to codeSection(
                codeBody(emptyList(), fn0Ops),
                codeBody(emptyList(), fn1Ops),
                codeBody(listOf(1 to 0x7F), fn2Ops),
            ),
        )

        val (compiled, inst) = compileAndLoad(
            wasm,
            "wasm2kt.test.ehroot",
            "EhRoot",
            AotCompileOptions(targetMethodBytes = 150, verifyClasses = true),
        )
        assertEquals(42, invokeExport(compiled, inst, "root_single"))
        val multi = invokeExport(compiled, inst, "root_multi_prefix")!!
        assertEquals(77, multi.javaClass.getField("v0").getInt(multi))
        assertTrue(multi.javaClass.getField("v1").get(multi) is WasmException)
        assertEquals(55, invokeExport(compiled, inst, "root_outlined"))
    }
}
