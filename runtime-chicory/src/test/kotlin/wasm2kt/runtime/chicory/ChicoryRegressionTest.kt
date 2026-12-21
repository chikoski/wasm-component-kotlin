@file:OptIn(InternalWasm2KtApi::class)

package wasm2kt.runtime.chicory

import com.dylibso.chicory.wasm.Parser
import com.dylibso.chicory.wasm.types.FunctionType
import com.dylibso.chicory.wasm.types.ValType
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import wasm2kt.runtime.ComponentTrapException
import wasm2kt.runtime.HostFunction
import wasm2kt.runtime.WitHostImportDispatcher
import wasm2kt.runtime.WitWriter
import wasm2kt.runtime.canonical.AsyncTrampolineSpec
import wasm2kt.runtime.canonical.FuncType
import wasm2kt.runtime.canonical.GuestThread
import wasm2kt.runtime.canonical.InternalWasm2KtApi
import wasm2kt.runtime.canonical.StackSwitching
import wasm2kt.runtime.canonical.StringEncoding
import wasm2kt.runtime.canonical.Task
import wasm2kt.runtime.canonical.WitType
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class ChicoryRegressionTest {
    private fun buildMinimalWasm(): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        fun section(id: Int, body: ByteArray) {
            out.write(id)
            out.write(body.size)
            out.write(body)
        }
        fun str(s: String): ByteArray {
            val b = s.encodeToByteArray()
            return byteArrayOf(b.size.toByte()) + b
        }
        // magic + version
        out.write(byteArrayOf(0x00, 0x61, 0x73, 0x6d, 0x01, 0x00, 0x00, 0x00))
        // Type section (id=1):
        // 0: (i64) -> ()
        // 1: (i32) -> ()
        // 2: () -> (i32)
        val types = byteArrayOf(
            0x03,
            0x60, 0x01, 0x7e, 0x00,
            0x60, 0x01, 0x7f, 0x00,
            0x60, 0x00, 0x01, 0x7f,
        )
        section(1, types)
        // Import section (id=2): env::imp (type 2), env::pair (type 1)
        val imp = byteArrayOf(0x02) +
            str("env") + str("imp") + byteArrayOf(0x00, 0x02) +
            str("env") + str("pair") + byteArrayOf(0x00, 0x01)
        section(2, imp)
        // Function section (id=3): func2=bad(0), func3=dtor(1), func4=call-imp(2), func5=call-pair(1), func6=make(2)
        section(3, byteArrayOf(0x05, 0x00, 0x01, 0x02, 0x01, 0x02))
        // Table section (id=4): 1 funcref table min=1
        section(4, byteArrayOf(0x01, 0x70, 0x00, 0x01))
        // Memory section (id=5): 1 memory min=1
        section(5, byteArrayOf(0x01, 0x00, 0x01))
        // Export section (id=7)
        val exports = byteArrayOf(0x06) +
            str("mem") + byteArrayOf(0x02, 0x00) +
            str("tbl") + byteArrayOf(0x01, 0x00) +
            str("dtor") + byteArrayOf(0x00, 0x03) +
            str("call-imp") + byteArrayOf(0x00, 0x04) +
            str("call-pair") + byteArrayOf(0x00, 0x05) +
            str("make") + byteArrayOf(0x00, 0x06)
        section(7, exports)
        // Element section (id=9): table 0 offset 0 -> func 2 (bad)
        section(9, byteArrayOf(0x01, 0x00, 0x41, 0x00, 0x0b, 0x01, 0x02))
        // Code section (id=10)
        val code = byteArrayOf(
            0x05,
            0x02, 0x00, 0x0b,                         // bad
            0x02, 0x00, 0x0b,                         // dtor
            0x04, 0x00, 0x10, 0x00, 0x0b,             // call-imp: call 0
            0x06, 0x00, 0x20, 0x00, 0x10, 0x01, 0x0b, // call-pair: local.get 0; call 1
            0x04, 0x00, 0x41, 0x2a, 0x0b,             // make: i32.const 42
        )
        section(10, code)
        return out.toByteArray()
    }

    private fun buildPlan(pairType: FuncType, impType: FuncType): ComponentPlan = ComponentPlan(
        modules = listOf(
            PlanModule(
                index = 0,
                file = "core0.wasm",
                imports = listOf(
                    PlanModuleImport("env", "imp", "func"),
                    PlanModuleImport("env", "pair", "func"),
                ),
            ),
        ),
        initializers = listOf(
            Initializer.Instantiate(
                instance = 0,
                module = 0,
                args = listOf(
                    InstantiateArg("env", "imp", CoreDef.Trampoline(0)),
                    InstantiateArg("env", "pair", CoreDef.Trampoline(1)),
                ),
            ),
            Initializer.ExtractMemory(0, CoreExportRef(0, "mem")),
            Initializer.ExtractTable(0, CoreExportRef(0, "tbl")),
            Initializer.Resource(resource = 0, dtor = CoreDef.Export(CoreExportRef(0, "dtor")), instance = 0),
        ),
        trampolines = mapOf(
            0 to Trampoline.LowerImport(import = 0, type = impType, options = 0),
            1 to Trampoline.LowerImport(import = 1, type = pairType, options = 0),
            2 to Trampoline.Async(
                kind = "thread-new-indirect",
                instance = 0,
                table = 0,
                options = null,
                async = false,
                cancellable = false,
                results = null,
                resultsIndex = null,
                memory = null,
                callback = null,
                postReturn = null,
            ),
        ),
        options = mapOf(0 to CanonOptions(StringEncoding.UTF8, memory = 0, realloc = null, postReturn = null, async = false, instance = 0)),
        imports = mapOf(
            0 to PlanImport("imp", emptyList()),
            1 to PlanImport("pair", emptyList()),
        ),
        resourceTables = mapOf(0 to ResourceTableInfo(index = 0, resource = 0, imported = false, abstract = false, instance = 0)),
        exports = listOf(
            PlanExport(null, "make", CoreDef.Export(CoreExportRef(0, "make")), 0, FuncType(emptyList(), listOf(WitType.Own(0)))),
            PlanExport(null, "call-imp", CoreDef.Export(CoreExportRef(0, "call-imp")), 0, FuncType(emptyList(), listOf(WitType.S32))),
            PlanExport(null, "call-pair", CoreDef.Export(CoreExportRef(0, "call-pair")), 0, FuncType(listOf("p" to WitType.S32), emptyList())),
        ),
    )

    @Test
    fun `callHost commits own resource moves (#276) and rejects invalid retPtr before calling host import (#281)`() {
        val impType = FuncType(emptyList(), listOf(WitType.Own(0)))
        val pairType = FuncType(emptyList(), listOf(WitType.S32, WitType.S32))
        val plan = buildPlan(pairType, impType)
        val core = CoreModule(Parser.parse(buildMinimalWasm()))
        var pairCalls = 0
        var returnedHostHandle = 0
        var trailingUnread = false
        val dispatcher = object : WitHostImportDispatcher {
            override fun hostFunction(key: String): HostFunction? = when (key) {
                "imp" -> HostFunction { _, r ->
                    r.int(returnedHostHandle)
                    if (trailingUnread) r.int(999)
                }
                "pair" -> HostFunction { _, r ->
                    pairCalls++
                    r.int(1)
                    r.int(2)
                }
                else -> null
            }
        }
        val inst = ChicoryComponent(plan, mapOf(0 to core)).instantiate(dispatcher) as ChicoryComponentInstance
        inst.use {
            // Seed a host-owned component-defined resource handle directly via make (returns handle in table 0)
            // First insert a resource rep directly into table 0 so `make` lifts it to a host handle.
            val g1 = inst.table(0).insert(101, own = true)
            assertEquals(1, g1)
            // Actually `make` returns core value 42; insert handles up to 42 isn't clean. Use res-edge for real own handle creation.
            val resEdge = ChicoryComponent.fromDirectory(TestComponent("res-edge").dir)
            val reInst = resEdge.instantiate(null) as ChicoryComponentInstance
            reInst.use {
                val h = reInst.invoke(reInst.resolve("api#make"), WitWriter().apply { int(42) }.toReader()).int()
                val reTable = reInst.plan.resourceTables.entries.first { !it.value.imported }.key
                val reOpt = reInst.plan.options.getValue(reInst.plan.options.keys.first())
                val cx = reInst.context(reOpt, ChicoryComponentInstance.Direction.GUEST_TO_HOST)
                cx.lowerOwn(reTable, h)
                assertThrows<IllegalStateException> { cx.lowerOwn(reTable, h) }
                cx.commitMoves()
                assertThrows<IllegalStateException> { reInst.dropResource(h) }
            }

            // #281: callHost rejects misaligned and out-of-bounds retPtr BEFORE calling host import.
            assertThrows<ComponentTrapException> {
                inst.invoke(inst.resolve("call-pair"), WitWriter().apply { int(2) }.toReader())
            }
            assertEquals(0, pairCalls)
            assertThrows<ComponentTrapException> {
                inst.invoke(inst.resolve("call-pair"), WitWriter().apply { int(65_536) }.toReader())
            }
            assertEquals(0, pairCalls)
        }
    }

    @Test
    fun `Chicory callHost actually invokes commitMoves and rollbackLowering on LowerImport trampoline (#276)`() {
        val impType = FuncType(emptyList(), listOf(WitType.Own(0)))
        val pairType = FuncType(emptyList(), listOf(WitType.S32, WitType.S32))
        val plan = buildPlan(pairType, impType)
        val core = CoreModule(Parser.parse(buildMinimalWasm()))
        var hostHandleToReturn = 0
        var addTrailing = false
        val dispatcher = object : WitHostImportDispatcher {
            override fun hostFunction(key: String): HostFunction? = when (key) {
                "imp" -> HostFunction { _, r ->
                    r.int(hostHandleToReturn)
                    if (addTrailing) r.int(123)
                }
                "pair" -> HostFunction { _, r -> r.int(1); r.int(2) }
                else -> null
            }
        }
        val inst = ChicoryComponent(plan, mapOf(0 to core)).instantiate(dispatcher) as ChicoryComponentInstance
        inst.use {
            // Prepare a host handle by calling make() on a table containing handle at index 42:
            val filler = (1..41).map { inst.table(0).insert(it, own = true) }
            val h42 = inst.table(0).insert(999, own = true)
            assertEquals(42, h42)
            hostHandleToReturn = inst.invoke(inst.resolve("make"), WitWriter().toReader()).int()
            filler.forEach { inst.table(0).remove(it) }

            // 1. Failure during result lowering (trailing unread byte) rolls back the inserted handle.
            addTrailing = true
            assertThrows<IllegalStateException> {
                inst.invoke(inst.resolve("call-imp"), WitWriter().toReader())
            }
            assertEquals(0, inst.async.state(0).handles.values().size, "rollbackLowering must remove inserted guest handle")
        }

        val inst2 = ChicoryComponent(plan, mapOf(0 to core)).instantiate(dispatcher) as ChicoryComponentInstance
        inst2.use {
            val filler = (1..41).map { inst2.table(0).insert(it, own = true) }
            val h42 = inst2.table(0).insert(999, own = true)
            assertEquals(42, h42)
            hostHandleToReturn = inst2.invoke(inst2.resolve("make"), WitWriter().toReader()).int()
            filler.forEach { inst2.table(0).remove(it) }

            // 2. Successful callHost commits the move: hostHandleToReturn is consumed and cannot be dropped by the host.
            addTrailing = false
            val newGuestHandle = inst2.invoke(inst2.resolve("call-imp"), WitWriter().toReader()).int()
            assertEquals(999, inst2.table(0).rep(newGuestHandle))
            assertThrows<IllegalStateException> { inst2.dropResource(hostHandleToReturn) }
        }
    }

    @Test
    fun `Context liftBorrow increments numLends and prevents dropGuestHandle until released (#278)`() {
        val hostRes = ChicoryComponent.fromDirectory(TestComponent("host-res").dir)
        val inst = hostRes.instantiate(
            object : WitHostImportDispatcher {
                override fun hostFunction(name: String): HostFunction? = HostFunction { _, _ -> }
            },
        ) as ChicoryComponentInstance
        inst.use {
            val importedTable = inst.plan.resourceTables.entries.first { it.value.imported }.key
            val opt = inst.plan.options.getValue(inst.plan.options.keys.first())
            val guestHandle = inst.table(importedTable).insert(99, own = true)
            val cx = inst.context(opt, ChicoryComponentInstance.Direction.GUEST_TO_HOST)
            assertEquals(99, cx.liftBorrow(importedTable, guestHandle))
            assertEquals(1, inst.table(importedTable).slotOrNull(guestHandle)?.numLends)
            assertThrows<ComponentTrapException> { inst.dropGuestHandle(importedTable, guestHandle) }
            cx.releaseLends()
            assertEquals(0, inst.table(importedTable).slotOrNull(guestHandle)?.numLends)
            inst.dropGuestHandle(importedTable, guestHandle)
        }
    }

    @Test
    fun `dropResource checks StackSwitching reentry on async component with destructor (#279)`() {
        val resEdge = ChicoryComponent.fromDirectory(TestComponent("res-edge").dir)
        val inst = resEdge.instantiate(null) as ChicoryComponentInstance
        inst.use {
            val handle = inst.invoke(inst.resolve("api#make"), WitWriter().apply { int(42) }.toReader()).int()
            val dummyTask = Task(
                inst = inst.async.state(0),
                ftAsync = true,
                optsAsync = false,
                hasCallback = false,
                checkReturn = { _, _ -> false },
                onStart = { LongArray(0) },
                onResolve = {},
            )
            val dummyThread = GuestThread(dummyTask, null)
            StackSwitching.installHostHandler(dummyThread)
            try {
                assertThrows<ComponentTrapException> {
                    inst.dropResource(handle)
                }
            } finally {
                StackSwitching.removeHostHandler()
            }
            assertTrue(inst.async.store.abandoned)
        }
    }

    @Test
    fun `ChicoryAsyncHost table rejects thread_new_indirect start function with non-i32 param (#281)`() {
        val plan = buildPlan(FuncType(emptyList(), listOf(WitType.S32, WitType.S32)), FuncType(emptyList(), listOf(WitType.S32)))
        val core = CoreModule(Parser.parse(buildMinimalWasm()))
        val inst = ChicoryComponent(plan, mapOf(0 to core)).instantiate(null) as ChicoryComponentInstance
        inst.use {
            val dummyTask = Task(
                inst = inst.async.state(0),
                ftAsync = true,
                optsAsync = false,
                hasCallback = false,
                checkReturn = { _, _ -> false },
                onStart = { LongArray(0) },
                onResolve = {},
            )
            val dummyThread = GuestThread(dummyTask, null)
            StackSwitching.installHostHandler(dummyThread)
            try {
                val err = assertThrows<ComponentTrapException> {
                    inst.async.invokeTrampoline(
                        AsyncTrampolineSpec("thread-new-indirect", instance = 0, table = 0),
                        null,
                        longArrayOf(0L, 0L),
                    )
                }
                assertTrue("wrong type" in err.message!!, err.message)
            } finally {
                StackSwitching.removeHostHandler()
            }
        }
    }
}
