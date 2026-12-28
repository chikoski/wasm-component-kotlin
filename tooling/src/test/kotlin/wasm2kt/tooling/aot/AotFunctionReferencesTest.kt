@file:OptIn(InternalWasm2KtApi::class)

package wasm2kt.tooling.aot

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.objectweb.asm.ClassReader
import org.objectweb.asm.tree.ClassNode
import wasm2kt.runtime.ComponentTrapException
import wasm2kt.runtime.aot.AotSpillFrame
import wasm2kt.runtime.aot.CoreModuleInstance
import wasm2kt.runtime.aot.FuncRef
import wasm2kt.runtime.aot.HostTrampoline
import wasm2kt.runtime.aot.RawCallableCoreModule
import wasm2kt.runtime.aot.WasmTable
import wasm2kt.runtime.canonical.InternalWasm2KtApi
import wasm2kt.tooling.ir.CoreWasmParser
import wasm2kt.tooling.ir.IrHeapType
import wasm2kt.tooling.ir.IrTypeCanonicalizer
import wasm2kt.tooling.ir.IrValType
import wasm2kt.tooling.ir.WasmIrDump
import java.lang.reflect.InvocationTargetException
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class AotFunctionReferencesTest {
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

    private fun funcType(params: List<List<Int>>, results: List<List<Int>>): List<Int> =
        listOf(0x60) + uleb(params.size) + params.flatten() + uleb(results.size) + results.flatten()

    private fun funcSection(vararg typeIndices: Int): List<Int> =
        uleb(typeIndices.size) + typeIndices.flatMap { uleb(it) }

    private fun exportSection(vararg exports: Triple<String, Int, Int>): List<Int> =
        uleb(exports.size) + exports.flatMap { (name, kind, idx) -> strBytes(name) + listOf(kind) + uleb(idx) }

    private fun codeSection(vararg bodies: List<Int>): List<Int> =
        uleb(bodies.size) + bodies.flatMap { uleb(it.size) + it }

    private fun codeBody(locals: List<Pair<Int, List<Int>>>, ops: List<Int>): List<Int> =
        uleb(locals.size) + locals.flatMap { (c, t) -> uleb(c) + t } + ops + listOf(0x0B)

    private fun valI32(): List<Int> = listOf(0x7F)
    private fun valFuncRef(): List<Int> = listOf(0x70)
    private fun valRefNull(typeIdx: Int): List<Int> = listOf(0x63) + sleb(typeIdx)
    private fun valRefNonNull(typeIdx: Int): List<Int> = listOf(0x64) + sleb(typeIdx)

    private fun compileModule(
        wasm: ByteArray,
        pkg: String,
        prefix: String,
        options: AotCompileOptions = AotCompileOptions(verifyClasses = true),
    ): CompiledAotModule {
        val ir = CoreWasmParser.parse(wasm, moduleIndex = 0)
        val compiled = AotCoreCompiler.compile(ir, pkg, prefix, options = options)
        AotCoreCompiler.verifyAll(compiled)
        return compiled
    }

    private fun loadCompiled(vararg modules: CompiledAotModule): ClassLoader {
        val allClasses = LinkedHashMap<String, ByteArray>()
        for (m in modules) allClasses.putAll(m.classes)
        return object : ClassLoader(AotCoreCompiler::class.java.classLoader) {
            override fun findClass(name: String): Class<*> {
                val internal = name.replace('.', '/')
                val bytes = allClasses[internal] ?: throw ClassNotFoundException(name)
                return defineClass(name, bytes, 0, bytes.size)
            }
        }
    }

    private fun invokeExport(
        compiled: CompiledAotModule,
        instance: Any,
        name: String,
        vararg args: Any?,
    ): Any? {
        val exp = compiled.exports.filterIsInstance<CompiledExport.Function>().single { it.name == name }
        val target = exp.target
        val ownerClass = instance.javaClass.classLoader.loadClass(target.ownerInternalName.replace('/', '.'))
        val directCount = target.funcType.params.size - target.overflowParamCount
        if (target.overflowParamCount > 0) {
            val spill = instance.javaClass.getField("spill").get(instance) as AotSpillFrame
            var i32 = 0
            var ref = 0
            for (i in directCount until target.funcType.params.size) {
                when (target.funcType.params[i]) {
                    IrValType.I32 -> spill.i32[i32++] = args[i] as Int
                    is IrValType.Ref -> spill.refs[ref++] = args[i]
                    else -> error("Unexpected overflow param type ${target.funcType.params[i]}")
                }
            }
        }
        val method = ownerClass.methods.single { it.name == target.methodName && it.parameterCount == directCount + 1 }
        val callArgs = arrayOfNulls<Any?>(directCount + 1)
        for (i in 0 until directCount) callArgs[i] = args[i]
        callArgs[directCount] = instance
        return try {
            method.invoke(null, *callArgs)
        } catch (e: InvocationTargetException) {
            throw e.targetException
        }
    }

    private fun runOnSmallStack(stackBytes: Long = 256L * 1024L, block: () -> Any?): Any? {
        val result = AtomicReference<Any?>()
        val failure = AtomicReference<Throwable?>()
        val t = Thread(null, {
            try {
                result.set(block())
            } catch (e: Throwable) {
                failure.set(e)
            }
        }, "fnref-small-stack", stackBytes)
        t.start()
        t.join()
        failure.get()?.let { throw it }
        return result.get()
    }

    @Test
    fun `direct self-recursive types canonicalize identically across distinct type indices`() {
        // type 0: (func (param (ref null 0)) (result i32))
        // type 1: (func (param i32) (result i32))
        // type 2: (func (param (ref null 2)) (result i32)) -> structurally equivalent to type 0
        // type 3: (func (param (ref null 0)) (result i32)) -> references type 0, NOT self-recursive by @0;
        //         Wait: in structural iso-recursive single-type groups, (ref null 0) inside type 3 has digest[0],
        //         while inside type 0 it has @0, so type 0 and type 2 match!
        val wasm = wasmModule(
            1 to typeSection(
                funcType(listOf(valRefNull(0)), listOf(valI32())),
                funcType(listOf(valI32()), listOf(valI32())),
                funcType(listOf(valRefNull(2)), listOf(valI32())),
                funcType(listOf(valRefNonNull(3)), listOf(valI32())),
            ),
            3 to funcSection(0, 2),
            7 to exportSection(Triple("run", 0x00, 0)),
            9 to listOf(1, 0x03, 0x00, 0x01, 0x01), // declarative elem declaring func 1
            10 to codeSection(
                // func 0 (type 0): if param0 is null return 42 else return 99
                codeBody(
                    emptyList(),
                    listOf(
                        0x20, 0x00, // local.get 0
                        0xD1, // ref.is_null
                        0x04, 0x7F, // if (result i32)
                        0x41, 0x2A, // i32.const 42
                        0x05, // else
                        0x41, 0x63, // i32.const 99
                        0x0B, // end
                    ),
                ),
                // func 1 (type 2): calls param0 via call_ref 2
                codeBody(emptyList(), listOf(0xD0, 0x02, 0x20, 0x00, 0x14, 0x02)),
            ),
        )
        val ir = CoreWasmParser.parse(wasm, moduleIndex = 0)
        assertEquals("(?@0;)I", ir.types[0].canonicalSignature)
        assertEquals("(?@0;)I", ir.types[2].canonicalSignature)
        assertEquals(ir.resolvedTypeDigests[0], ir.resolvedTypeDigests[2])
        assertNotEquals(ir.resolvedTypeDigests[0], ir.resolvedTypeDigests[3])
        assertTrue(
            IrTypeCanonicalizer.areEquivalent(
                IrValType.Ref(true, IrHeapType.TypeIndex(0)),
                IrValType.Ref(true, IrHeapType.TypeIndex(2)),
                ir.resolvedTypeDigests,
                ir.resolvedTypeDigests,
            ),
        )
        assertFalse(
            IrTypeCanonicalizer.isSubtypeOf(
                IrValType.Ref(true, IrHeapType.TypeIndex(0)),
                IrValType.Ref(false, IrHeapType.TypeIndex(0)),
                ir.resolvedTypeDigests,
                ir.resolvedTypeDigests,
            ),
        )
        assertTrue(
            IrTypeCanonicalizer.isSubtypeOf(
                IrValType.Ref(false, IrHeapType.TypeIndex(0)),
                IrValType.Ref(true, IrHeapType.TypeIndex(2)),
                ir.resolvedTypeDigests,
                ir.resolvedTypeDigests,
            ),
        )
        val compiled = compileModule(wasm, "wasm2kt.test.fnref.selfrec", "SelfRec")
        val loader = loadCompiled(compiled)
        val inst = loader.loadClass(compiled.instanceBinaryName).getDeclaredConstructor().newInstance()
        assertEquals(42, invokeExport(compiled, inst, "run", null))
    }

    @Test
    fun `22-level DAG type graph uses O(1) Merkle digest and avoids CONSTANT_Utf8 overflow`() {
        // type 0: () -> i32
        // type k (1..22): ((ref null (k-1)), (ref null (k-1))) -> i32
        // Naive recursive expansion would be 2^22 > 4M chars (> 65535 CONSTANT_Utf8 limit).
        val types = ArrayList<List<Int>>(23)
        types += funcType(emptyList(), listOf(valI32()))
        for (k in 1..22) {
            types += funcType(listOf(valRefNull(k - 1), valRefNull(k - 1)), listOf(valI32()))
        }
        val wasm = wasmModule(
            1 to typeSection(*types.toTypedArray()),
            3 to funcSection(22, 0),
            7 to exportSection(Triple("top", 0x00, 0)),
            10 to codeSection(
                codeBody(emptyList(), listOf(0x41, 0x07)),
                codeBody(emptyList(), listOf(0x41, 0x01)),
            ),
        )
        val ir = CoreWasmParser.parse(wasm, moduleIndex = 0)
        val sig22 = ir.types[22].canonicalSignature
        assertTrue(sig22.length < 150, "Expected O(1) Merkle signature length, got ${sig22.length}: $sig22")
        assertTrue(sig22.startsWith("(?#"))

        val compiled = compileModule(wasm, "wasm2kt.test.fnref.dag22", "Dag22")
        val loader = loadCompiled(compiled)
        val inst = loader.loadClass(compiled.instanceBinaryName).getDeclaredConstructor().newInstance()
        assertEquals(7, invokeExport(compiled, inst, "top", null, null))
    }

    @Test
    fun `multi-value Result classes share erased names and invokeRaw excludes non-null refs`() {
        // type 0: () -> i32
        // type 1: () -> (i32, (ref 0))
        // type 2: () -> (i32, funcref)
        // type 3: ((ref 0)) -> i32  (non-null param -> excluded from invokeRaw)
        // type 4: (i32) -> i32      (scalar -> included in invokeRaw)
        val wasm = wasmModule(
            1 to typeSection(
                funcType(emptyList(), listOf(valI32())),
                funcType(emptyList(), listOf(valI32(), valRefNonNull(0))),
                funcType(emptyList(), listOf(valI32(), valFuncRef())),
                funcType(listOf(valRefNonNull(0)), listOf(valI32())),
                funcType(listOf(valI32()), listOf(valI32())),
            ),
            3 to funcSection(0, 1, 2, 3, 4),
            7 to exportSection(
                Triple("mvNonNull", 0x00, 1),
                Triple("mvNullable", 0x00, 2),
                Triple("takeNonNull", 0x00, 3),
                Triple("idI32", 0x00, 4),
            ),
            9 to listOf(1, 0x03, 0x00, 0x01, 0x00), // declarative elem declaring func 0
            10 to codeSection(
                codeBody(emptyList(), listOf(0x41, 0x2A)),
                codeBody(emptyList(), listOf(0x41, 0x0A, 0xD2, 0x00)),
                codeBody(emptyList(), listOf(0x41, 0x14, 0xD2, 0x00)),
                codeBody(emptyList(), listOf(0x20, 0x00, 0x14, 0x00)),
                codeBody(emptyList(), listOf(0x20, 0x00)),
            ),
        )
        val compiled = compileModule(
            wasm,
            "wasm2kt.test.fnref.mvraw",
            "MvRaw",
            options = AotCompileOptions(verifyClasses = true, emitRawCallDispatch = true),
        )
        val resultClasses = compiled.classes.keys.filter { it.contains("\$Result_") }
        assertEquals(listOf("wasm2kt/test/fnref/mvraw/MvRawInstance\$Result_IR"), resultClasses)

        val loader = loadCompiled(compiled)
        val inst = loader.loadClass(compiled.instanceBinaryName).getDeclaredConstructor().newInstance()
        val mv1 = invokeExport(compiled, inst, "mvNonNull")!!
        val mv2 = invokeExport(compiled, inst, "mvNullable")!!
        assertEquals(mv1.javaClass, mv2.javaClass)
        assertEquals(10, mv1.javaClass.getField("v0").getInt(mv1))
        val fnRef = mv1.javaClass.getField("v1").get(mv1) as FuncRef
        assertEquals(42, invokeExport(compiled, inst, "takeNonNull", fnRef))

        val rawInst = inst as RawCallableCoreModule
        // Scalar func 4 is callable via invokeRaw.
        assertEquals(123L, rawInst.invokeRaw(4, longArrayOf(123L))!![0])
        // Non-null ref func 3 must be excluded from invokeRaw (traps).
        assertThrows<ComponentTrapException> { rawInst.invokeRaw(3, longArrayOf(0L)) }
        // Non-null ref result func 1 must also be excluded from invokeRaw.
        assertThrows<ComponentTrapException> { rawInst.invokeRaw(1, longArrayOf()) }
    }

    @Test
    fun `overflow over 240 params works with call_ref and return_call_ref`() {
        val paramCount = 246
        val i32Params = List(paramCount) { valI32() }
        // type 0: (i32 x 246) -> i32  (sums param 0 + param 245)
        // type 1: (i32 x 246, (ref null 0)) -> i32
        val targetOps = listOf(0x20) + uleb(0) + listOf(0x20) + uleb(paramCount - 1) + listOf(0x6A)
        val pushAll246 = (0 until paramCount).flatMap { listOf(0x20) + uleb(it) }
        val callRefOps = pushAll246 + listOf(0x20) + uleb(paramCount) + listOf(0x14, 0x00)
        val returnCallRefOps = pushAll246 + listOf(0x20) + uleb(paramCount) + listOf(0x15, 0x00)

        val wasm = wasmModule(
            1 to typeSection(
                funcType(i32Params, listOf(valI32())),
                funcType(i32Params + listOf(valRefNull(0)), listOf(valI32())),
                funcType(emptyList(), listOf(valRefNonNull(0))),
            ),
            3 to funcSection(0, 1, 1, 2),
            7 to exportSection(
                Triple("viaCallRef", 0x00, 1),
                Triple("viaReturnCallRef", 0x00, 2),
                Triple("getTarget", 0x00, 3),
            ),
            9 to listOf(1, 0x03, 0x00, 0x01, 0x00), // declare func 0
            10 to codeSection(
                codeBody(emptyList(), targetOps),
                codeBody(emptyList(), callRefOps),
                codeBody(emptyList(), returnCallRefOps),
                codeBody(emptyList(), listOf(0xD2, 0x00)),
            ),
        )
        val compiled = compileModule(wasm, "wasm2kt.test.fnref.overflow", "Overflow")
        val loader = loadCompiled(compiled)
        val inst = loader.loadClass(compiled.instanceBinaryName).getDeclaredConstructor().newInstance()
        val fnRef = invokeExport(compiled, inst, "getTarget") as FuncRef

        val args = arrayOfNulls<Any?>(paramCount + 1)
        for (i in 0 until paramCount) args[i] = i + 1
        args[paramCount] = fnRef
        assertEquals(1 + paramCount, invokeExport(compiled, inst, "viaCallRef", *args))
        assertEquals(1 + paramCount, invokeExport(compiled, inst, "viaReturnCallRef", *args))

        // Null ref must trap in both call_ref and return_call_ref.
        args[paramCount] = null
        assertThrows<ComponentTrapException> { invokeExport(compiled, inst, "viaCallRef", *args) }
        assertThrows<ComponentTrapException> { invokeExport(compiled, inst, "viaReturnCallRef", *args) }

        // Caller module with NO defined >240-param function and NO call_indirect — exercises
        // AotModuleClassEmitter's callRefSignatures maxSpill sizing directly across modules.
        val pushConst246 = (0 until paramCount).flatMap { listOf(0x41) + sleb(it + 10) }
        val callerOnlyWasm = wasmModule(
            1 to typeSection(
                funcType(i32Params, listOf(valI32())),
                funcType(listOf(valRefNull(0)), listOf(valI32())),
            ),
            3 to funcSection(1),
            7 to exportSection(Triple("invokeExternal", 0x00, 0)),
            10 to codeSection(
                codeBody(emptyList(), pushConst246 + listOf(0x20, 0x00, 0x14, 0x00)),
            ),
        )
        val callerCompiled = compileModule(callerOnlyWasm, "wasm2kt.test.fnref.overflowcaller", "OverflowCaller")
        val combinedLoader = loadCompiled(compiled, callerCompiled)
        val targetInst = combinedLoader.loadClass(compiled.instanceBinaryName).getDeclaredConstructor().newInstance()
        val callerInst = combinedLoader.loadClass(callerCompiled.instanceBinaryName).getDeclaredConstructor().newInstance()
        val extRef = invokeExport(compiled, targetInst, "getTarget") as FuncRef
        assertEquals(10 + (paramCount - 1 + 10), invokeExport(callerCompiled, callerInst, "invokeExternal", extRef))
    }

    @Test
    fun `IrMethodSplitter splits call_ref, return_call_ref, br_on_null, br_on_non_null, ref_as_non_null, and try_table catch liveness`() {
        // type 0: (i32) -> i32
        // type 1: (i32, (ref null 0)) -> i32
        // type 2: (i32) -> ()  (tag type)
        // Build a large function containing:
        // - local (ref 0) initialized after br_on_null check
        // - try_table catching tag 0 around a call_ref, reading a local written before call_ref in the catch handler
        // - ref.as_non_null, br_on_non_null, call_ref, return_call_ref
        // - repeated arithmetic blocks to exceed targetMethodBytes = 400 and force outlining
        val fillerOps = buildList {
            repeat(80) {
                add(0x20); add(0x02) // local.get 2 (acc)
                add(0x41); add(0x01) // i32.const 1
                add(0x6A) // i32.add
                add(0x21); add(0x02) // local.set 2
            }
        }
        // func 0 (type 0): if p0 < 0 throw tag 0 with (-p0), else return p0 + 10
        val calleeOps = listOf(
            0x20, 0x00, 0x41, 0x00, 0x48, // local.get 0 < 0
            0x04, 0x40, // if
            0x41, 0x00, 0x20, 0x00, 0x6B, // 0 - p0
            0x08, 0x00, // throw 0
            0x0B, // end
            0x20, 0x00, 0x41, 0x0A, 0x6A, // p0 + 10
        )
        // func 1 (type 1): locals: 2 = i32 (acc), 3 = (ref 0) (non-default local)
        // Exercise both br_on_non_null (taken when non-null, falls through when null) and br_on_null inside split body!
        val bigOps = buildList {
            // acc = 100
            addAll(listOf(0x41, 0xE4, 0x00, 0x21, 0x02))
            // block $hasNonNull (result (ref 0)) — tests br_on_non_null taken & fallthrough across split boundary
            addAll(listOf(0x02) + valRefNonNull(0))
            // block $onNull (result i32)
            addAll(listOf(0x02, 0x7F))
            addAll(fillerOps)
            // If p0 == 888, exercise br_on_non_null directly on p1 (non-null jumps to $hasNonNull; null falls through -> return 777)
            addAll(listOf(0x20, 0x00, 0x41) + sleb(888) + listOf(0x46))
            addAll(listOf(0x04, 0x40)) // if
            addAll(listOf(0x20, 0x01, 0xD6, 0x02)) // local.get 1; br_on_non_null 2 ($hasNonNull)
            // fallthrough when null: return 777
            addAll(listOf(0x41) + sleb(777) + listOf(0x0F))
            add(0x0B) // end if
            // if p1 is null -> branch to $onNull with acc; else non-null (ref 0) remains on stack
            addAll(listOf(0x20, 0x02, 0x20, 0x01, 0xD5, 0x00)) // local.get 2; local.get 1; br_on_null 0
            // stack: [i32(acc), (ref 0)]; store non-null local 3, drop acc
            addAll(listOf(0x21, 0x03, 0x1A))
            // filler to force splitting
            addAll(fillerOps)
            // block $caught (result i32)
            addAll(listOf(0x02, 0x7F))
            // try_table (result i32) (catch 0 $caught)
            addAll(listOf(0x1F, 0x7F, 0x01, 0x00, 0x00, 0x00))
            // Inside try_table: update acc = acc + 5, then call_ref 0 with (p0, ref.as_non_null(local.get 3))
            addAll(listOf(0x20, 0x02, 0x41, 0x05, 0x6A, 0x21, 0x02))
            addAll(fillerOps)
            addAll(listOf(0x20, 0x00, 0x20, 0x03, 0xD4, 0x14, 0x00))
            // If p0 == 999, exercise return_call_ref
            addAll(listOf(0x20, 0x00, 0x41, 0xE7, 0x07, 0x46)) // p0 == 999
            addAll(listOf(0x04, 0x40))
            addAll(listOf(0x41, 0x05, 0x20, 0x03, 0x15, 0x00)) // return_call_ref 0 (5, local 3) -> 15
            add(0x0B)
            add(0x0B) // end try_table -> result on stack
            // Normal path: add acc and return
            addAll(listOf(0x20, 0x02, 0x6A, 0x0F))
            add(0x0B) // end $caught -> caught payload i32 on stack
            // Catch path: add acc (must be live across call_ref inside try_table!) and branch out of $onNull
            addAll(listOf(0x20, 0x02, 0x6A, 0x0C, 0x00))
            add(0x0B) // end $onNull -> returns i32 directly
            add(0x0F) // return
            add(0x0B) // end $hasNonNull -> (ref 0) on stack from br_on_non_null
            // Invoke the br_on_non_null result with i32(3) via call_ref 0 -> 13!
            addAll(listOf(0x21, 0x03, 0x41, 0x03, 0x20, 0x03, 0x14, 0x00))
        }

        val wasm = wasmModule(
            1 to typeSection(
                funcType(listOf(valI32()), listOf(valI32())),
                funcType(listOf(valI32(), valRefNull(0)), listOf(valI32())),
                funcType(listOf(valI32()), emptyList()),
                funcType(emptyList(), listOf(valRefNonNull(0))),
            ),
            3 to funcSection(0, 1, 3),
            13 to listOf(1, 0x00, 0x02), // tag 0 of type 2
            7 to exportSection(
                Triple("run", 0x00, 1),
                Triple("getCallee", 0x00, 2),
            ),
            9 to listOf(1, 0x03, 0x00, 0x01, 0x00), // declare func 0
            10 to codeSection(
                codeBody(emptyList(), calleeOps),
                codeBody(listOf(1 to valI32(), 1 to valRefNonNull(0)), bigOps),
                codeBody(emptyList(), listOf(0xD2, 0x00)),
            ),
        )

        val compiled = compileModule(
            wasm,
            "wasm2kt.test.fnref.split",
            "SplitFnRef",
            options = AotCompileOptions(targetMethodBytes = 400, verifyClasses = true),
        )
        assertTrue(compiled.stats.splitFunctions >= 1, "Expected function 1 to be split")
        val loader = loadCompiled(compiled)
        val inst = loader.loadClass(compiled.instanceBinaryName).getDeclaredConstructor().newInstance()
        val calleeRef = invokeExport(compiled, inst, "getCallee") as FuncRef

        // Null ref hits br_on_null after first filler -> returns acc = 100 + 80 = 180
        assertEquals(180, invokeExport(compiled, inst, "run", 7, null))
        // p0 == 888 with non-null ref hits br_on_non_null -> jumps to $hasNonNull and calls callee(3) = 13
        assertEquals(13, invokeExport(compiled, inst, "run", 888, calleeRef))
        // p0 == 888 with null ref falls through br_on_non_null -> returns 777
        assertEquals(777, invokeExport(compiled, inst, "run", 888, null))
        // Normal path: acc = 100 + 80 + 80 + 5 + 80 = 345, callee(7) = 17 -> 362
        assertEquals(362, invokeExport(compiled, inst, "run", 7, calleeRef))
        // Throw path inside try_table: callee(-3) throws 3, catch adds acc (345) -> 348!
        assertEquals(348, invokeExport(compiled, inst, "run", -3, calleeRef))
        // return_call_ref path: p0 == 999 -> return_call_ref(5, calleeRef) -> 15
        assertEquals(15, invokeExport(compiled, inst, "run", 999, calleeRef))

        // Verify WasmIrDump formats all new ops cleanly.
        val ir = CoreWasmParser.parse(wasm, moduleIndex = 0)
        val dump = WasmIrDump.dump(ir)
        assertTrue("br_on_null" in dump)
        assertTrue("br_on_non_null" in dump)
        assertTrue("ref.as_non_null" in dump)
        assertTrue("call_ref type=0" in dump)
        assertTrue("return_call_ref type=0" in dump)
    }

    @Test
    fun `cross-module return_call_ref runs in O(1) stack and unused callRef methods are omitted`() {
        // Module A: exports typed table (ref 0) initialized with func $evenA,
        // and func $evenA(n: i32, peer: (ref null 0)) -> i32 = if n == 0 return 44 else return_call_ref(n-1, self, peer)
        // Also tests typed table initializer (0x40 0x00) and call_ref-only vs call_indirect-only dispatch emission!
        val modAWasm = wasmModule(
            1 to typeSection(
                // type 0: (i32, (ref null 0)) -> i32  (self-recursive!)
                funcType(listOf(valI32(), valRefNull(0)), listOf(valI32())),
                // type 1: (i32) -> i32  (for host ref call_ref test)
                funcType(listOf(valI32()), listOf(valI32())),
                // type 2: (i32, (ref null 1)) -> i32
                funcType(listOf(valI32(), valRefNull(1)), listOf(valI32())),
            ),
            3 to funcSection(0, 2),
            // Table 0: (ref 0) 1..1 initialized with (ref.func 0) using typed table initializer 0x40 0x00
            4 to (listOf(1, 0x40, 0x00) + valRefNonNull(0) + listOf(0x01, 0x01, 0x01, 0xD2, 0x00, 0x0B)),
            7 to exportSection(
                Triple("even", 0x00, 0),
                Triple("callHost", 0x00, 1),
                Triple("tbl", 0x01, 0),
            ),
            10 to codeSection(
                // func 0 ($even): if p0 == 0 -> 44 else return_call_ref 0 (p0 - 1, ref.func 0, p1)
                codeBody(
                    emptyList(),
                    listOf(
                        0x20, 0x00, 0x45, // i32.eqz(p0)
                        0x04, 0x7F, // if (result i32)
                        0x41, 0x2C, // 44
                        0x05, // else
                        0x20, 0x00, 0x41, 0x01, 0x6B, // p0 - 1
                        0xD2, 0x00, // ref.func 0
                        0x20, 0x01, // local.get 1 (peer)
                        0x15, 0x00, // return_call_ref 0
                        0x0B,
                    ),
                ),
                // func 1 ($callHost): call_ref 1 (p0, p1)
                codeBody(emptyList(), listOf(0x20, 0x00, 0x20, 0x01, 0x14, 0x01)),
            ),
        )

        // Module B: different type order (type 0 is dummy () -> (), type 1 is self-recursive (i32, (ref null 1)) -> i32)
        val modBWasm = wasmModule(
            1 to typeSection(
                funcType(emptyList(), emptyList()),
                funcType(listOf(valI32(), valRefNull(1)), listOf(valI32())),
            ),
            3 to funcSection(1),
            7 to exportSection(Triple("odd", 0x00, 0)),
            9 to listOf(1, 0x03, 0x00, 0x01, 0x00), // declare func 0
            10 to codeSection(
                // func 0 ($odd): if p0 == 0 -> 99 else return_call_ref 1 (p0 - 1, ref.func 0, p1)
                codeBody(
                    emptyList(),
                    listOf(
                        0x20, 0x00, 0x45,
                        0x04, 0x7F,
                        0x41, 0xE3, 0x00, // 99
                        0x05,
                        0x20, 0x00, 0x41, 0x01, 0x6B,
                        0xD2, 0x00,
                        0x20, 0x01,
                        0x15, 0x01,
                        0x0B,
                    ),
                ),
            ),
        )

        val compA = compileModule(modAWasm, "wasm2kt.test.fnref.cross", "ModA")
        val compB = compileModule(modBWasm, "wasm2kt.test.fnref.cross", "ModB")

        // ModB only uses return_call_ref (no call_ref, no call_indirect) -> zero Dispatch_* classes!
        assertTrue(compB.classes.keys.none { it.contains("Dispatch_") }, "Expected zero Dispatch_* classes for return_call_ref-only module")
        // ModA uses call_ref for type 1 ONLY (not type 0, which only uses return_call_ref) -> only callRef_0!
        val dispatchMethodsA = compA.classes.filterKeys { it.contains("Dispatch_") }.values.flatMap { bytes ->
            val cn = ClassNode()
            ClassReader(bytes).accept(cn, 0)
            cn.methods.map { it.name }
        }
        assertEquals(listOf("callRef_0"), dispatchMethodsA)

        val loader = loadCompiled(compA, compB)
        val instA = loader.loadClass(compA.instanceBinaryName).getDeclaredConstructor().newInstance()
        val instB = loader.loadClass(compB.instanceBinaryName).getDeclaredConstructor().newInstance()

        // Verify typed table initializer populated slot 0 with non-null FuncRef for ModA.func_0.
        @Suppress("UNCHECKED_CAST")
        val tbl = instA.javaClass.getField("tab_0").get(instA) as WasmTable<Any>
        val evenRef = tbl.get(0) as? FuncRef
        assertNotNull(evenRef)

        val irB = CoreWasmParser.parse(modBWasm, moduleIndex = 1)
        val oddRef = FuncRef.core(instB as CoreModuleInstance, 0, irB.types[1].canonicalSignature)

        // 60,000 cross-module return_call_ref hops on a 256 KiB stack thread!
        assertEquals(44, runOnSmallStack { invokeExport(compA, instA, "even", 60_000, oddRef) })
        assertEquals(99, runOnSmallStack { invokeExport(compA, instA, "even", 60_001, oddRef) })
        assertEquals(99, runOnSmallStack { invokeExport(compB, instB, "odd", 60_000, evenRef) })
        assertEquals(44, runOnSmallStack { invokeExport(compB, instB, "odd", 60_001, evenRef) })

        // Host FuncRef invoked via call_ref.
        val hostRef = FuncRef.host("(I)I", HostTrampoline { args -> longArrayOf(args[0] * 3L) })
        assertEquals(21, invokeExport(compA, instA, "callHost", 7, hostRef))

        // Verify a call_indirect-only module emits zero callRef_* methods.
        val callIndirectOnly = wasmModule(
            1 to typeSection(funcType(emptyList(), listOf(valI32()))),
            3 to funcSection(0),
            4 to listOf(1, 0x70, 0x00, 0x01),
            10 to codeSection(codeBody(emptyList(), listOf(0x41, 0x00, 0x11, 0x00, 0x00))),
        )
        val compIndOnly = compileModule(callIndirectOnly, "wasm2kt.test.fnref.indonly", "IndOnly")
        val indDispatchMethods = compIndOnly.classes.filterKeys { it.contains("Dispatch_") }.values.flatMap { bytes ->
            val cn = ClassNode()
            ClassReader(bytes).accept(cn, 0)
            cn.methods.map { it.name }
        }
        assertTrue(indDispatchMethods.none { it.startsWith("callRef_") })
        assertNull(compIndOnly.classes.keys.firstOrNull { it.contains("Result_") })

        // Verify a module using BOTH call_indirect and call_ref on the same signature shares dispatch
        // via callIndirect_0 -> callRef_0 delegation.
        val sharedDispatchWasm = wasmModule(
            1 to typeSection(funcType(listOf(valI32()), listOf(valI32()))),
            3 to funcSection(0, 0, 0),
            4 to (listOf(1, 0x40, 0x00) + valRefNonNull(0) + listOf(0x01, 0x01, 0x01, 0xD2, 0x00, 0x0B)),
            7 to exportSection(
                Triple("viaIndirect", 0x00, 1),
                Triple("viaRef", 0x00, 2),
            ),
            10 to codeSection(
                codeBody(emptyList(), listOf(0x20, 0x00, 0x41, 0x01, 0x6A)), // p0 + 1
                codeBody(emptyList(), listOf(0x20, 0x00, 0x41, 0x00, 0x11, 0x00, 0x00)), // call_indirect 0 (p0, 0)
                codeBody(emptyList(), listOf(0x20, 0x00, 0xD2, 0x00, 0x14, 0x00)), // call_ref 0 (p0, ref.func 0)
            ),
        )
        val compShared = compileModule(sharedDispatchWasm, "wasm2kt.test.fnref.shared", "SharedDisp")
        val sharedMethods = compShared.classes.filterKeys { it.contains("Dispatch_") }.values.flatMap { bytes ->
            val cn = ClassNode()
            ClassReader(bytes).accept(cn, 0)
            cn.methods.map { it.name }
        }
        assertEquals(setOf("callRef_0", "callIndirect_0"), sharedMethods.toSet())
        val sharedLoader = loadCompiled(compShared)
        val sharedInst = sharedLoader.loadClass(compShared.instanceBinaryName).getDeclaredConstructor().newInstance()
        assertEquals(42, invokeExport(compShared, sharedInst, "viaIndirect", 41))
        assertEquals(42, invokeExport(compShared, sharedInst, "viaRef", 41))
    }
}
