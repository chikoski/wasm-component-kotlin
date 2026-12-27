@file:OptIn(InternalWasm2KtApi::class)

package wasm2kt.tooling.aot

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.objectweb.asm.ClassReader
import org.objectweb.asm.tree.ClassNode
import org.objectweb.asm.tree.MethodInsnNode
import wasm2kt.runtime.aot.CoreModuleInstance
import wasm2kt.runtime.aot.FuncRef
import wasm2kt.runtime.aot.TailCallableCoreModule
import wasm2kt.runtime.aot.V128Result
import wasm2kt.runtime.aot.WasmException
import wasm2kt.runtime.canonical.InternalWasm2KtApi
import wasm2kt.tooling.ir.CoreWasmParser
import wasm2kt.tooling.ir.UnsupportedWasmFeatureException
import wasm2kt.tooling.ir.WasmIrDump
import java.lang.reflect.InvocationTargetException
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertSame
import kotlin.test.assertTrue

class AotTailCallTest {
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

    private fun importFunc(module: String, name: String, typeIdx: Int): List<Int> =
        strBytes(module) + strBytes(name) + listOf(0x00) + uleb(typeIdx)

    private fun importSection(vararg entries: List<Int>): List<Int> =
        uleb(entries.size) + entries.flatMap { it }

    private fun funcSection(vararg typeIndices: Int): List<Int> =
        uleb(typeIndices.size) + typeIndices.flatMap { uleb(it) }

    private fun tableSection(min: Int): List<Int> =
        listOf(1, 0x70, 0x00) + uleb(min)

    private fun elemActiveFunc(offset: Int, vararg funcIndices: Int): List<Int> =
        listOf(1, 0x00, 0x41) + sleb(offset) + listOf(0x0B) + uleb(funcIndices.size) + funcIndices.flatMap { uleb(it) }

    private fun tagSection(vararg typeIndices: Int): List<Int> =
        uleb(typeIndices.size) + typeIndices.flatMap { listOf(0x00) + uleb(it) }

    private fun exportSection(vararg exports: Triple<String, Int, Int>): List<Int> =
        uleb(exports.size) + exports.flatMap { (name, kind, idx) -> strBytes(name) + listOf(kind) + uleb(idx) }

    private fun codeSection(vararg bodies: List<Int>): List<Int> =
        uleb(bodies.size) + bodies.flatMap { uleb(it.size) + it }

    private fun codeBody(locals: List<Pair<Int, Int>>, ops: List<Int>): List<Int> =
        uleb(locals.size) + locals.flatMap { (c, t) -> uleb(c) + listOf(t) } + ops + listOf(0x0B)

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
                val bytes = allClasses[name.replace('.', '/')] ?: throw ClassNotFoundException(name)
                return defineClass(name, bytes, 0, bytes.size)
            }
        }
    }

    private fun compileAndLoad(
        wasm: ByteArray,
        pkg: String,
        prefix: String,
        options: AotCompileOptions = AotCompileOptions(verifyClasses = true),
    ): Pair<CompiledAotModule, Any> {
        val compiled = compileModule(wasm, pkg, prefix, options)
        val loader = loadCompiled(compiled)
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

    private fun <T> runOnSmallStack(stackBytes: Long = 256L * 1024L, block: () -> T): T {
        val result = AtomicReference<T>()
        val error = AtomicReference<Throwable>()
        val thread = Thread(null, {
            try {
                result.set(block())
            } catch (t: Throwable) {
                error.set(t)
            }
        }, "tail-call-small-stack", stackBytes)
        thread.start()
        thread.join(30_000L)
        assertFalse(thread.isAlive, "Small-stack tail call thread timed out")
        error.get()?.let { throw it }
        return result.get()
    }

    @Test
    fun `pure self-recursion module omits trampoline classes and runs 1M depth on 256 KiB stack`() {
        // (func $count (export "count") (param i64) (result i64)
        //   (if (result i64) (i64.eqz (local.get 0)) (then (i64.const 7))
        //     (else (return_call $count (i64.sub (local.get 0) (i64.const 1))))))
        val wasm = wasmModule(
            1 to typeSection(funcType(listOf(0x7E), listOf(0x7E))),
            3 to funcSection(0),
            7 to exportSection(Triple("count", 0x00, 0)),
            10 to codeSection(
                codeBody(
                    emptyList(),
                    listOf(
                        0x20, 0x00, 0x50,
                        0x04, 0x7E,
                        0x42, 0x07,
                        0x05,
                        0x20, 0x00, 0x42, 0x01, 0x7D,
                        0x12, 0x00,
                        0x0B,
                    ),
                ),
            ),
        )
        val (compiled, inst) = compileAndLoad(wasm, "wasm2kt.test.tail.self", "Self")
        assertFalse(inst is TailCallableCoreModule, "Pure self-recursion module must not implement TailCallableCoreModule")
        for ((name, bytes) in compiled.classes) {
            val text = String(bytes, Charsets.ISO_8859_1)
            assertFalse("TailCallFrame" in text, "Class $name should not reference TailCallFrame")
            assertFalse("TailCallTrampoline" in text, "Class $name should not reference TailCallTrampoline")
            assertFalse("TailCallableCoreModule" in text, "Class $name should not reference TailCallableCoreModule")
        }

        val res = runOnSmallStack {
            invokeExport(compiled, inst, "count", 1_000_000L)
        }
        assertEquals(7L, res)
    }

    @Test
    fun `deep mutual direct, indirect, and 3-way cycle tail recursion run on 256 KiB stack`() {
        // func 0: even(i32)->i32 => if (n==0) 44 else return_call odd(n-1)
        // func 1: odd(i32)->i32  => if (n==0) 99 else return_call even(n-1)
        // func 2: indEven(i32)->i32 => if (n==0) 11 else return_call_indirect 0 (n-1, 3)
        // func 3: indOdd(i32)->i32  => if (n==0) 22 else return_call_indirect 0 (n-1, 2)
        val wasm = wasmModule(
            1 to typeSection(funcType(listOf(0x7F), listOf(0x7F))),
            3 to funcSection(0, 0, 0, 0),
            4 to tableSection(4),
            7 to exportSection(
                Triple("even", 0x00, 0),
                Triple("indEven", 0x00, 2),
            ),
            9 to elemActiveFunc(0, 0, 1, 2, 3),
            10 to codeSection(
                codeBody(emptyList(), listOf(0x20, 0x00, 0x45, 0x04, 0x7F, 0x41, 44, 0x05, 0x20, 0x00, 0x41, 1, 0x6B, 0x12, 0x01, 0x0B)),
                codeBody(emptyList(), listOf(0x20, 0x00, 0x45, 0x04, 0x7F, 0x41) + sleb(99) + listOf(0x05, 0x20, 0x00, 0x41, 1, 0x6B, 0x12, 0x00, 0x0B)),
                codeBody(emptyList(), listOf(0x20, 0x00, 0x45, 0x04, 0x7F, 0x41, 11, 0x05, 0x20, 0x00, 0x41, 1, 0x6B, 0x41, 3, 0x13, 0x00, 0x00, 0x0B)),
                codeBody(emptyList(), listOf(0x20, 0x00, 0x45, 0x04, 0x7F, 0x41, 22, 0x05, 0x20, 0x00, 0x41, 1, 0x6B, 0x41, 2, 0x13, 0x00, 0x00, 0x0B)),
            ),
        )
        val (compiled, inst) = compileAndLoad(wasm, "wasm2kt.test.tail.mutual", "Mutual")
        assertTrue(inst is TailCallableCoreModule)

        runOnSmallStack {
            assertEquals(44, invokeExport(compiled, inst, "even", 1_000_000))
            assertEquals(99, invokeExport(compiled, inst, "even", 1_000_001))
            assertEquals(11, invokeExport(compiled, inst, "indEven", 300_000))
            assertEquals(22, invokeExport(compiled, inst, "indEven", 300_001))
        }
    }

    @Test
    fun `cross-module re-exported mutual recursion stays in constant stack space on 256 KiB stack`() {
        // Module C: imports "b"."odd"(i32)->i32 (idx 0), defines "even"(i32)->i32 (idx 1) which return_calls 0
        // Module A: imports "c"."even"(i32)->i32 (idx 0), defines dummy tail call (idx 1) so A is TailCallableCoreModule,
        //           and re-exports idx 0 as "even" WITHOUT unwrapping in importedFuncRefs (matching AotPlanSupport)!
        // Module B: imports "a"."even"(i32)->i32 (idx 0), defines "odd"(i32)->i32 (idx 1) which return_calls 0
        // Cycle: B.odd -> (importedFuncRefs -> A idx 0) -> A.invokeTailStep(0) forwards to C idx 1 -> C.even -> B idx 1!
        val modCWasm = wasmModule(
            1 to typeSection(funcType(listOf(0x7F), listOf(0x7F))),
            2 to importSection(importFunc("b", "odd", 0)),
            3 to funcSection(0),
            7 to exportSection(Triple("even", 0x00, 1)),
            10 to codeSection(
                codeBody(emptyList(), listOf(0x20, 0x00, 0x45, 0x04, 0x7F, 0x41, 44, 0x05, 0x20, 0x00, 0x41, 1, 0x6B, 0x12, 0x00, 0x0B)),
            ),
        )
        val modAWasm = wasmModule(
            1 to typeSection(funcType(listOf(0x7F), listOf(0x7F))),
            2 to importSection(importFunc("c", "even", 0)),
            3 to funcSection(0),
            7 to exportSection(Triple("even", 0x00, 0)),
            10 to codeSection(
                codeBody(emptyList(), listOf(0x20, 0x00, 0x12, 0x00)),
            ),
        )
        val modBWasm = wasmModule(
            1 to typeSection(funcType(listOf(0x7F), listOf(0x7F))),
            2 to importSection(importFunc("a", "even", 0)),
            3 to funcSection(0),
            7 to exportSection(Triple("odd", 0x00, 1)),
            10 to codeSection(
                codeBody(emptyList(), listOf(0x20, 0x00, 0x45, 0x04, 0x7F, 0x41) + sleb(99) + listOf(0x05, 0x20, 0x00, 0x41, 1, 0x6B, 0x12, 0x00, 0x0B)),
            ),
        )

        val compC = compileModule(modCWasm, "wasm2kt.test.tail.reexp", "ModC")
        val compA = compileModule(modAWasm, "wasm2kt.test.tail.reexp", "ModA")
        val compB = compileModule(modBWasm, "wasm2kt.test.tail.reexp", "ModB")
        val loader = loadCompiled(compC, compA, compB)

        val clsC = loader.loadClass(compC.instanceBinaryName)
        val clsA = loader.loadClass(compA.instanceBinaryName)
        val clsB = loader.loadClass(compB.instanceBinaryName)
        val impIfaceC = loader.loadClass(compC.importsInterfaceInternalName!!.replace('/', '.'))
        val impIfaceA = loader.loadClass(compA.importsInterfaceInternalName!!.replace('/', '.'))
        val impIfaceB = loader.loadClass(compB.importsInterfaceInternalName!!.replace('/', '.'))

        // Instantiate with mutable importedFuncRefs patched after cyclic linking,
        // and deliberately keep A's re-export pointing to (instA, 0) like AotPlanSupport does.
        val dummyImpC = java.lang.reflect.Proxy.newProxyInstance(loader, arrayOf(impIfaceC)) { _, _, _ ->
            error("Should forward via trampoline, not direct import bridge")
        }
        val dummyImpA = java.lang.reflect.Proxy.newProxyInstance(loader, arrayOf(impIfaceA)) { _, _, _ ->
            error("Should forward via trampoline, not direct import bridge")
        }
        val dummyImpB = java.lang.reflect.Proxy.newProxyInstance(loader, arrayOf(impIfaceB)) { _, _, _ ->
            error("Should forward via trampoline, not direct import bridge")
        }

        val ctorC = clsC.getConstructor(impIfaceC, Array<FuncRef>::class.java)
        val ctorA = clsA.getConstructor(impIfaceA, Array<FuncRef>::class.java)
        val ctorB = clsB.getConstructor(impIfaceB, Array<FuncRef>::class.java)

        val instC = ctorC.newInstance(dummyImpC, null) as CoreModuleInstance
        val instA = ctorA.newInstance(dummyImpA, arrayOf<FuncRef>(FuncRef.core(instC, 1, "(I)I"))) as CoreModuleInstance
        val instB = ctorB.newInstance(dummyImpB, arrayOf<FuncRef>(FuncRef.core(instA, 0, "(I)I"))) as CoreModuleInstance
        // Complete cycle C -> B
        clsC.getField("importedFuncRefs").set(instC, arrayOf<FuncRef>(FuncRef.core(instB, 1, "(I)I")))

        runOnSmallStack {
            assertEquals(99, invokeExport(compB, instB, "odd", 200_000))
            assertEquals(44, invokeExport(compB, instB, "odd", 200_001))
        }
    }

    @Test
    fun `try_table does not catch exception thrown by return_call callee or self-loop next iteration, while outer call catches it`() {
        // tag 0: () -> ()
        // func 0 ($throw0): () -> () = throw 0
        // func 1 ($tailInTry): () -> () = block { try_table (catch 0 0) { return_call 0 } }
        // func 2 ($outerCatch): () -> i32 = block $h { try_table (catch 0 $h) { call 1; return 1 } }; 2
        // func 3 ($selfTryLoop): (i32) -> i32 =
        //   if (p0 == 0) { throw 0 }
        //   else { block $h { try_table (catch 0 $h) { return_call 3 (0) } }; return 77 }
        val wasm = wasmModule(
            1 to typeSection(
                funcType(emptyList(), emptyList()),
                funcType(emptyList(), listOf(0x7F)),
                funcType(listOf(0x7F), listOf(0x7F)),
            ),
            3 to funcSection(0, 0, 1, 2),
            13 to tagSection(0),
            7 to exportSection(
                Triple("tailInTry", 0x00, 1),
                Triple("outerCatch", 0x00, 2),
                Triple("selfTryLoop", 0x00, 3),
            ),
            10 to codeSection(
                codeBody(emptyList(), listOf(0x08, 0x00)),
                codeBody(emptyList(), listOf(0x02, 0x40, 0x1F, 0x40, 0x01, 0x00, 0x00, 0x00, 0x12, 0x00, 0x0B, 0x0B)),
                codeBody(emptyList(), listOf(0x02, 0x40, 0x1F, 0x40, 0x01, 0x00, 0x00, 0x00, 0x10, 0x01, 0x41, 0x01, 0x0F, 0x0B, 0x0B, 0x41, 0x02)),
                codeBody(
                    emptyList(),
                    listOf(
                        0x20, 0x00, 0x45,
                        0x04, 0x40,
                        0x08, 0x00,
                        0x05,
                        0x02, 0x40,
                        0x1F, 0x40, 0x01, 0x00, 0x00, 0x00,
                        0x41, 0x00,
                        0x12, 0x03,
                        0x0B,
                        0x0B,
                        0x0B,
                        0x41) + sleb(77),
                ),
            ),
        )
        val (compiled, inst) = compileAndLoad(wasm, "wasm2kt.test.tail.trytable", "TryTail")
        assertThrows<WasmException> { invokeExport(compiled, inst, "tailInTry") }
        assertEquals(2, invokeExport(compiled, inst, "outerCatch"))
        assertThrows<WasmException> { invokeExport(compiled, inst, "selfTryLoop", 1) }
    }

    @Test
    fun `overflow parameters over 240 JVM slots including v128 and externref work for self and mutual tail recursion`() {
        // 250 params: p0 is countdown (i32), p1..p246 are i32, p247 is v128 (overflow), p248 is externref (overflow), p249 is acc (i32).
        // Returns (i32, v128, externref).
        val nParams = 250
        val paramTypes = List(nParams) { idx ->
            when (idx) {
                247 -> 0x7B // v128 in overflow slice
                248 -> 0x6F // externref in overflow slice
                else -> 0x7F
            }
        }
        fun buildArgs(delta: Int): List<Int> {
            val ops = ArrayList<Int>()
            // p0 - 1
            ops += listOf(0x20, 0x00, 0x41, 0x01, 0x6B)
            // p1 .. p248 unchanged (including v128 at 247 and externref at 248)
            for (i in 1 until nParams - 1) {
                ops += listOf(0x20) + uleb(i)
            }
            // p249 + delta
            ops += listOf(0x20) + uleb(nParams - 1) + listOf(0x41) + sleb(delta) + listOf(0x6A)
            return ops
        }
        // type 2: () -> (i32, v128, externref) for the if block result
        fun buildFn(targetIdx: Int, delta: Int): List<Int> = codeBody(
            emptyList(),
            listOf(0x20, 0x00, 0x45, 0x04, 0x02) + // if (type 2)
                listOf(0x20) + uleb(249) + listOf(0x20) + uleb(247) + listOf(0x20) + uleb(248) +
                listOf(0x05) + buildArgs(delta) + listOf(0x12) + uleb(targetIdx) + listOf(0x0B),
        )

        // Small wrapper entry(count: i32, vec: v128, tag: externref) -> (i32, v128, externref)
        fun buildCaller(targetIdx: Int): List<Int> {
            val ops = ArrayList<Int>()
            ops += listOf(0x20, 0x00) // count
            for (i in 1 until 247) ops += listOf(0x41, 0x00)
            ops += listOf(0x20, 0x01) // vec -> p247
            ops += listOf(0x20, 0x02) // tag -> p248
            ops += listOf(0x41, 0x00) // acc -> p249
            ops += listOf(0x10) + uleb(targetIdx)
            return codeBody(emptyList(), ops)
        }

        val wasm = wasmModule(
            1 to typeSection(
                funcType(paramTypes, listOf(0x7F, 0x7B, 0x6F)),
                funcType(listOf(0x7F, 0x7B, 0x6F), listOf(0x7F, 0x7B, 0x6F)),
                funcType(emptyList(), listOf(0x7F, 0x7B, 0x6F)),
            ),
            3 to funcSection(0, 0, 0, 1, 1),
            7 to exportSection(
                Triple("runSelf", 0x00, 3),
                Triple("runMutual", 0x00, 4),
            ),
            10 to codeSection(
                buildFn(0, 1),
                buildFn(2, 2),
                buildFn(1, 3),
                buildCaller(0),
                buildCaller(1),
            ),
        )
        val (compiled, inst) = compileAndLoad(wasm, "wasm2kt.test.tail.overflow", "Overflow")
        val marker = Any()
        fun invokeOverflow(name: String, count: Int): Any {
            val exp = compiled.exports.filterIsInstance<CompiledExport.Function>().single { it.name == name }
            val owner = inst.javaClass.classLoader.loadClass(exp.target.ownerInternalName.replace('/', '.'))
            val method = owner.methods.single { it.name == exp.target.methodName }
            return method.invoke(null, count, 0x1122334455667788L, -0x123456789ABCDEF0L, marker, inst)!!
        }

        val selfRes = invokeOverflow("runSelf", 100)
        assertEquals(100, selfRes.javaClass.getField("v0").getInt(selfRes))
        assertEquals(0x1122334455667788L, selfRes.javaClass.getField("v1_lo").getLong(selfRes))
        assertEquals(-0x123456789ABCDEF0L, selfRes.javaClass.getField("v1_hi").getLong(selfRes))
        assertSame(marker, selfRes.javaClass.getField("v2").get(selfRes))

        // 100 steps alternating +2 and +3 => 50 * 5 = 250
        val mutRes = invokeOverflow("runMutual", 100)
        assertEquals(250, mutRes.javaClass.getField("v0").getInt(mutRes))
        assertEquals(0x1122334455667788L, mutRes.javaClass.getField("v1_lo").getLong(mutRes))
        assertEquals(-0x123456789ABCDEF0L, mutRes.javaClass.getField("v1_hi").getLong(mutRes))
        assertSame(marker, mutRes.javaClass.getField("v2").get(mutRes))
    }

    @Test
    fun `forced IrMethodSplitter handles helper tail calls, nested prefix pop, non-frame ref liveOut, and frame-backed local zero reset`() {
        // 1) Non-frame mode (<= 64 locals, no try_table):
        //    helper has an externref liveOut AND a tail-call exit (so emitOutlinedCallNode must check exitCode == -1
        //    BEFORE loading liveOutSlots from spill!). Also nested stack prefix above helperEntryHeight.
        // 2) Frame-backed mode (> 64 locals) with root self-recursion:
        //    non-param locals (6 i32s -> Arrays.fill path, 1 externref, 1 v128 -> 2-long stride) are mutated inside
        //    the outlined helper so they enter crossBoundary (frameLayout-backed), while self return_call stays in root.
        // 3) Pure self-recursive function whose self return_call gets outlined into a helper (Category 1 -> Category 2 promotion).
        // 4) Tail-only helper fast exit (!normalExitReachable, externalExits = [TAIL_CALL_BLOCK_ID]) with parent stack prefix.
        val paddingOps = ArrayList<Int>()
        repeat(80) {
            paddingOps += listOf(0x20, 0x02, 0x41, 0x01, 0x6A, 0x21, 0x02) // local 2 (i32) += 1
        }
        // func 0 ($leaf): (i32, externref) -> (i32, externref)
        val leafBody = codeBody(emptyList(), listOf(0x20, 0x00, 0x20, 0x01))

        // func 1 ($splitTail): (param p0: i32, p1: externref) (result i32 externref) (local l2: i32, l3: externref)
        val splitOps = ArrayList<Int>()
        splitOps += listOf(0x20, 0x01, 0x21, 0x03) // l3 = p1
        splitOps += listOf(0x41) + sleb(99) // stack prefix below nested block
        splitOps += listOf(0x02, 0x40) // block
        splitOps += paddingOps
        splitOps += listOf(0x20, 0x00, 0x45, 0x04, 0x40) // if p0 == 0
        splitOps += listOf(0x20, 0x01, 0x21, 0x03) // write ref local l3
        splitOps += listOf(0x41, 42, 0x20, 0x03, 0x12, 0x00) // return_call $leaf(42, l3)
        splitOps += listOf(0x0B) // end if
        splitOps += paddingOps
        splitOps += listOf(0x0B) // end block
        splitOps += listOf(0x1A) // drop 99
        splitOps += listOf(0x20, 0x00, 0x20, 0x03) // return (p0, l3)

        // func 2 ($frameSelfReset): (param p0: i32, p1: externref) (result i32)
        //   locals: 66 i32 (indices 2..67), 2 externref (68, 69), 2 v128 (70, 71) => 72 locals total (> 64 => frame-backed)
        //   if p0 == 0: return (l62 + l63 + l64 + l65 + l66 + l67) + (if ref.is_null(l69) 0 else 1000) + i32x4.extract_lane 0 (l71)
        //   block (outlined into helper!): write l62..l67 = 777, l69 = p1, l71 = v128.const(1..16), plus padding
        //   root tail: return_call $frameSelfReset(p0 - 1, p1)
        val frameOps = ArrayList<Int>()
        frameOps += listOf(0x20, 0x00, 0x45, 0x04, 0x40) // if p0 == 0
        frameOps += listOf(0x20) + uleb(62)
        for (idx in 63..67) {
            frameOps += listOf(0x20) + uleb(idx) + listOf(0x6A)
        }
        frameOps += listOf(0x20) + uleb(69) + listOf(0xD1, 0x04, 0x7F, 0x41, 0x00, 0x05, 0x41) + sleb(1000) + listOf(0x0B, 0x6A)
        frameOps += listOf(0x20) + uleb(71) + listOf(0xFD, 0x1B, 0x00, 0x6A) // i32x4.extract_lane 0
        frameOps += listOf(0x0F) // return
        frameOps += listOf(0x0B) // end if
        // Outlined block mutating 6 i32 locals + externref l69 + v128 l71 so all enter crossBoundary
        frameOps += listOf(0x02, 0x40)
        for (idx in 62..67) {
            frameOps += listOf(0x41) + sleb(777) + listOf(0x21) + uleb(idx)
        }
        frameOps += listOf(0x20, 0x01, 0x21) + uleb(69)
        frameOps += listOf(0xFD, 0x0C) + List(16) { it + 1 } + listOf(0x21) + uleb(71)
        repeat(55) {
            frameOps += listOf(0x20, 0x02, 0x41, 0x01, 0x6A, 0x21, 0x02)
        }
        frameOps += listOf(0x0B) // end outlined block
        // Second padded block so the total function exceeds targetMethodBytes while root remains well under it
        frameOps += listOf(0x02, 0x40)
        repeat(55) {
            frameOps += listOf(0x20, 0x02, 0x41, 0x01, 0x6A, 0x21, 0x02)
        }
        frameOps += listOf(0x0B)
        // Read l62..l67, l69, l71 after the outlined block so all 8 are liveOut across the helper boundary
        // and therefore placed in LocalFrameLayout (hitting both Arrays.fill > 4 i32s and v128 2-long stride).
        for (idx in 62..67) {
            frameOps += listOf(0x20) + uleb(idx) + listOf(0x1A)
        }
        frameOps += listOf(0x20) + uleb(69) + listOf(0x1A)
        frameOps += listOf(0x20) + uleb(71) + listOf(0x1A)
        // Self return_call remains in root (outside outlined block)!
        frameOps += listOf(0x20, 0x00, 0x41, 0x01, 0x6B, 0x20, 0x01, 0x12, 0x02)

        // func 3 ($outlinedSelf): pure self-recursion whose return_call is inside a large outlined block
        //   (triggers Category 1 -> Category 2 promotion via helper.hasTailCall)
        val outlinedSelfOps = ArrayList<Int>()
        outlinedSelfOps += listOf(0x20, 0x00, 0x45, 0x04, 0x40, 0x20, 0x01, 0x0F, 0x0B) // if p0==0 return p1
        outlinedSelfOps += listOf(0x02, 0x40) // large block containing the self return_call
        repeat(120) {
            outlinedSelfOps += listOf(0x20, 0x02, 0x41, 0x01, 0x6A, 0x21, 0x02)
        }
        outlinedSelfOps += listOf(0x20, 0x00, 0x41, 0x01, 0x6B, 0x20, 0x01, 0x41, 0x01, 0x6A, 0x12, 0x03)
        outlinedSelfOps += listOf(0x0B)
        outlinedSelfOps += listOf(0x41, 0x00) // unreachable fallback

        // func 4 ($tailOnlyHelper): outer padded block pushes a parent operand stack prefix (i32 123, i64 456)
        //   before entering an inner padded block whose ONLY exit is a tail call (exercising nested helper
        //   parent-prefix pop + tail-only fast exit).
        val tailOnlyOps = ArrayList<Int>()
        tailOnlyOps += listOf(0x02, 0x40) // outer block (outlined into outer helper)
        repeat(60) {
            tailOnlyOps += listOf(0x20, 0x02, 0x41, 0x01, 0x6A, 0x21, 0x02)
        }
        tailOnlyOps += listOf(0x41) + sleb(123) + listOf(0x42) + sleb(456) // operand stack prefix inside outer helper
        tailOnlyOps += listOf(0x02, 0x40) // inner block (outlined into tail-only inner helper)
        repeat(120) {
            tailOnlyOps += listOf(0x20, 0x02, 0x41, 0x01, 0x6A, 0x21, 0x02)
        }
        tailOnlyOps += listOf(0x20, 0x00, 0x41, 0x07, 0x6A, 0x20, 0x01, 0x12, 0x00) // return_call $leaf(p0+7, p1)
        tailOnlyOps += listOf(0x0B) // end inner block
        tailOnlyOps += listOf(0x1A, 0x1A) // drop prefix
        tailOnlyOps += listOf(0x0B) // end outer block
        tailOnlyOps += listOf(0x20, 0x00, 0x20, 0x01)

        val wasm = wasmModule(
            1 to typeSection(
                funcType(listOf(0x7F, 0x6F), listOf(0x7F, 0x6F)), // type 0
                funcType(listOf(0x7F, 0x6F), listOf(0x7F)), // type 1
                funcType(listOf(0x7F, 0x7F), listOf(0x7F)), // type 2
            ),
            3 to funcSection(0, 0, 1, 2, 0),
            7 to exportSection(
                Triple("splitTail", 0x00, 1),
                Triple("frameSelfReset", 0x00, 2),
                Triple("outlinedSelf", 0x00, 3),
                Triple("tailOnlyHelper", 0x00, 4),
            ),
            10 to codeSection(
                leafBody,
                codeBody(listOf(1 to 0x7F, 1 to 0x6F), splitOps),
                codeBody(listOf(66 to 0x7F, 2 to 0x6F, 2 to 0x7B), frameOps),
                codeBody(listOf(1 to 0x7F), outlinedSelfOps),
                codeBody(listOf(1 to 0x7F), tailOnlyOps),
            ),
        )
        val options = AotCompileOptions(targetMethodBytes = 700, verifyClasses = true)
        val (compiled, inst) = compileAndLoad(wasm, "wasm2kt.test.tail.split", "SplitTail", options)
        assertTrue(compiled.stats.splitFunctions >= 4, "Expected all 4 padded functions to split, got ${compiled.stats.splitFunctions}")

        // Inspect emitted methods via ASM to confirm every targeted splitter + emitter path actually fired
        val emittedMethods = HashMap<String, org.objectweb.asm.tree.MethodNode>()
        for ((_, bytes) in compiled.classes) {
            val cn = ClassNode()
            ClassReader(bytes).accept(cn, 0)
            for (mn in cn.methods) emittedMethods[mn.name] = mn
        }
        // func 2 (frameSelfReset): must stay Category 1 (no func_2$tail), have split helper(s),
        // and call Arrays.fill inside func_2 for frame-backed non-param zero reset (> 4 i32 locals).
        assertFalse("func_2\$tail" in emittedMethods, "frameSelfReset must stay Category 1 (root self-loop)")
        assertTrue(emittedMethods.keys.any { it.startsWith("func_2\$s") }, "frameSelfReset must outline a helper")
        val func2Method = emittedMethods["func_2"]!!
        val callsArraysFill = func2Method.instructions.toArray().any {
            it is MethodInsnNode && it.owner == "java/util/Arrays" && it.name == "fill"
        }
        assertTrue(callsArraysFill, "frameSelfReset must exercise Arrays.fill in emitFrameNonParamZeroInit")

        // func 3 (outlinedSelf): self return_call inside outlined helper must promote to Category 2 trampoline
        assertTrue("func_3\$tail" in emittedMethods, "outlinedSelf must promote to Category 2 (func_3\$tail)")
        assertTrue(
            emittedMethods.entries.any { (name, mn) -> name.startsWith("func_3\$s") && "TailCallFrame" in mn.desc },
            "outlinedSelf helper must accept TailCallFrame",
        )

        // func 4 (tailOnlyHelper): nested helpers (outer + inner tail-only) both take TailCallFrame,
        // return exit code I (-1), and the outer helper pops its parent i64 operand stack prefix (POP2).
        assertTrue("func_4\$tail" in emittedMethods, "tailOnlyHelper must emit func_4\$tail")
        val func4Helpers = emittedMethods.entries.filter { (name, _) -> name.startsWith("func_4\$s") }
        assertTrue(func4Helpers.size >= 2, "tailOnlyHelper must emit nested outer + inner helpers, got ${func4Helpers.map { it.key }}")
        assertTrue(
            func4Helpers.all { (_, mn) -> "TailCallFrame" in mn.desc && mn.desc.endsWith(")I") },
            "tailOnlyHelper helpers must take TailCallFrame and return exit code I",
        )
        assertTrue(
            func4Helpers.any { (_, mn) -> mn.instructions.toArray().any { it.opcode == org.objectweb.asm.Opcodes.POP2 } },
            "outer helper in tailOnlyHelper must pop parent i64 stack prefix (POP2) before branching to tailExitLabel",
        )

        val marker = Any()
        val tailTuple = invokeExport(compiled, inst, "splitTail", 0, marker)!!
        assertEquals(42, tailTuple.javaClass.getField("v0").getInt(tailTuple))
        assertSame(marker, tailTuple.javaClass.getField("v1").get(tailTuple))

        val normalTuple = invokeExport(compiled, inst, "splitTail", 5, marker)!!
        assertEquals(5, normalTuple.javaClass.getField("v0").getInt(normalTuple))
        assertSame(marker, normalTuple.javaClass.getField("v1").get(normalTuple))

        // If frame-backed i32 (Arrays.fill), externref, or v128 locals were not zero-reset on self-tail-call,
        // this would return non-zero instead of 0.
        assertEquals(0, invokeExport(compiled, inst, "frameSelfReset", 3, marker))

        // Promoted helper self-recursion must still run in O(1) stack on a 256 KiB thread.
        assertEquals(50_005, runOnSmallStack { invokeExport(compiled, inst, "outlinedSelf", 50_000, 5) })

        val tailOnlyTuple = invokeExport(compiled, inst, "tailOnlyHelper", 35, marker)!!
        assertEquals(42, tailOnlyTuple.javaClass.getField("v0").getInt(tailOnlyTuple))
        assertSame(marker, tailOnlyTuple.javaClass.getField("v1").get(tailOnlyTuple))
    }

    @Test
    fun `return_call_ref 0x15 is rejected with function-references feature and WasmIrDump formats tail calls`() {
        val returnCallRefWasm = wasmModule(
            1 to typeSection(funcType(emptyList(), emptyList())),
            3 to funcSection(0),
            10 to codeSection(codeBody(emptyList(), listOf(0x15, 0x00))),
        )
        val ex = assertThrows<UnsupportedWasmFeatureException> {
            CoreWasmParser.parse(returnCallRefWasm, moduleIndex = 0)
        }
        assertEquals("function-references", ex.feature)
        assertEquals("RETURN_CALL_REF", ex.instructionName)

        val validTailWasm = wasmModule(
            1 to typeSection(funcType(emptyList(), emptyList())),
            3 to funcSection(0, 0),
            4 to tableSection(1),
            10 to codeSection(
                codeBody(emptyList(), listOf(0x12, 0x01)),
                codeBody(emptyList(), listOf(0x41, 0x00, 0x13, 0x00, 0x00)),
            ),
        )
        val ir = CoreWasmParser.parse(validTailWasm, moduleIndex = 0)
        val dump = WasmIrDump.dump(ir)
        assertTrue("return_call 1" in dump)
        assertTrue("return_call_indirect type=0 table=0" in dump)
    }

    @Test
    fun `tail call preserves v128, multi-value with refs, and excess stack items`() {
        // func 0 ($leaf): (v128, externref) -> (v128, externref)
        // func 1 ($caller): (v128, externref) -> (v128, externref) =
        //   push extra i64(123) and f64(4.5), then return_call $leaf(p0, p1)
        val wasm = wasmModule(
            1 to typeSection(funcType(listOf(0x7B, 0x6F), listOf(0x7B, 0x6F))),
            3 to funcSection(0, 0),
            7 to exportSection(Triple("run", 0x00, 1)),
            10 to codeSection(
                codeBody(emptyList(), listOf(0x20, 0x00, 0x20, 0x01)),
                codeBody(
                    emptyList(),
                    listOf(
                        0x42, 0x7B, // excess i64
                        0x44, 0, 0, 0, 0, 0, 0, 0, 0, // excess f64
                        0x20, 0x00,
                        0x20, 0x01,
                        0x12, 0x00,
                    ),
                ),
            ),
        )
        val (compiled, inst) = compileAndLoad(wasm, "wasm2kt.test.tail.v128mv", "V128Mv")
        val marker = Any()
        val exp = compiled.exports.filterIsInstance<CompiledExport.Function>().single { it.name == "run" }
        val owner = inst.javaClass.classLoader.loadClass(exp.target.ownerInternalName.replace('/', '.'))
        val method = owner.methods.single { it.name == exp.target.methodName }
        val tuple = method.invoke(null, 0x1122334455667788L, -0x5544332211001122L, marker, inst)!!
        assertEquals(0x1122334455667788L, tuple.javaClass.getField("v0_lo").getLong(tuple))
        assertEquals(-0x5544332211001122L, tuple.javaClass.getField("v0_hi").getLong(tuple))
        assertSame(marker, tuple.javaClass.getField("v1").get(tuple))
    }

    @Test
    fun `single-value v128 tail calls return V128Result through both leaf and trampoline callees`() {
        // func 0 ($leafV128): (i32, v128) -> v128  (Category 0 leaf: returns p1)
        // func 1 ($callerLeaf): (i32, v128) -> v128  (return_call $leafV128)
        // func 2 ($mutA): (i32, v128) -> v128  (if p0 == 0 return p1 else return_call $mutB(p0 - 1, p1))
        // func 3 ($mutB): (i32, v128) -> v128  (if p0 == 0 return p1 else return_call $mutA(p0 - 1, p1))
        val leafBody = codeBody(emptyList(), listOf(0x20, 0x01))
        val callerLeafBody = codeBody(emptyList(), listOf(0x20, 0x00, 0x20, 0x01, 0x12, 0x00))
        fun mutBody(other: Int) = codeBody(
            emptyList(),
            listOf(
                0x20, 0x00, 0x45,
                0x04, 0x7B,
                0x20, 0x01,
                0x05,
                0x20, 0x00, 0x41, 0x01, 0x6B,
                0x20, 0x01,
                0x12, other,
                0x0B,
            ),
        )
        val wasm = wasmModule(
            1 to typeSection(funcType(listOf(0x7F, 0x7B), listOf(0x7B))),
            3 to funcSection(0, 0, 0, 0),
            7 to exportSection(
                Triple("viaLeaf", 0x00, 1),
                Triple("viaTrampoline", 0x00, 2),
            ),
            10 to codeSection(leafBody, callerLeafBody, mutBody(3), mutBody(2)),
        )
        val (compiled, inst) = compileAndLoad(wasm, "wasm2kt.test.tail.v128single", "V128Single")
        fun invokeV128(name: String, n: Int, lo: Long, hi: Long): V128Result {
            val exp = compiled.exports.filterIsInstance<CompiledExport.Function>().single { it.name == name }
            val owner = inst.javaClass.classLoader.loadClass(exp.target.ownerInternalName.replace('/', '.'))
            val method = owner.methods.single { it.name == exp.target.methodName }
            return method.invoke(null, n, lo, hi, inst) as V128Result
        }

        val leafRes = invokeV128("viaLeaf", 0, 0x0123456789ABCDEFL, -0x0FEDCBA987654321L)
        assertEquals(0x0123456789ABCDEFL, leafRes.lo)
        assertEquals(-0x0FEDCBA987654321L, leafRes.hi)

        val trampRes = invokeV128("viaTrampoline", 10_000, -0x1111222233334444L, 0x5555666677778888L)
        assertEquals(-0x1111222233334444L, trampRes.lo)
        assertEquals(0x5555666677778888L, trampRes.hi)
    }
}
