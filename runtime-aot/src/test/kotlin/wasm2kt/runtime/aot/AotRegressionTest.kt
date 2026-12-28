@file:OptIn(InternalWasm2KtApi::class)

package wasm2kt.runtime.aot

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import wasm2kt.runtime.ComponentTrapException
import wasm2kt.runtime.HostFunction
import wasm2kt.runtime.WitHostImportDispatcher
import wasm2kt.runtime.WitWriter
import wasm2kt.runtime.canonical.AsyncTrampolineSpec
import wasm2kt.runtime.canonical.FuncType
import wasm2kt.runtime.canonical.InternalWasm2KtApi
import wasm2kt.runtime.canonical.StackSwitching
import wasm2kt.runtime.canonical.StringEncoding
import wasm2kt.runtime.canonical.Task
import wasm2kt.runtime.canonical.WitType
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Shared-contract regression tests ported to AOT from `runtime-chicory`'s `ChicoryRegressionTest`
 * (#276, #281) and `ComposedComponentTest` (sync-call resource lending and borrow rollback).
 * Note: #278, #279, and the #281 `retPtr` checks are already covered in [RuntimeAotTest].
 */
class AotRegressionTest {
    @Test
    fun `callHost commits own resource moves and rolls back on trailing unread bytes (#276)`() {
        val mem = LinearMemory(initialPages = 1, maxPages = 1)
        val opts = AotCanonOptions(StringEncoding.UTF8, instance = 0, memoryIndex = 0, async = false).apply {
            memory = mem
        }
        val tableDesc = AotResourceTableDesc(index = 0, resource = 0, imported = false, instance = 0, definedInInstance = 0)
        val impType = FuncType(emptyList(), listOf(WitType.Own(0)))

        var hostHandleToReturn = 0
        var addTrailing = false
        val dispatcher = object : WitHostImportDispatcher {
            override fun hostFunction(key: String): HostFunction? = if (key == "imp") {
                HostFunction { _, r ->
                    r.int(hostHandleToReturn)
                    if (addTrailing) r.int(123)
                }
            } else {
                null
            }
        }

        fun makeRt() = AotComponentBackend(
            imports = dispatcher,
            resourceTables = arrayOf(tableDesc),
            usesAsync = true,
            importDescs = arrayOf(AotImportDesc(0, "imp")),
        ).apply {
            registerOptions(0, opts)
            registerMemory(0, mem)
            setExports(
                arrayOf(
                    AotExportDesc(
                        instance = null,
                        name = "make",
                        type = FuncType(emptyList(), listOf(WitType.Own(0))),
                        options = opts,
                        optionsIndex = 0,
                        func = AotCoreFunction { longArrayOf(resourceNew(0, 999).toLong()) },
                    ),
                    AotExportDesc(
                        instance = null,
                        name = "call-imp",
                        type = FuncType(emptyList(), listOf(WitType.S32)),
                        options = opts,
                        optionsIndex = 0,
                        func = AotCoreFunction { callHost("imp", impType, opts, LongArray(0)) },
                    ),
                ),
            )
        }

        // 1. Failure during result lowering (trailing unread byte) rolls back the inserted handle.
        makeRt().use { rt ->
            hostHandleToReturn = rt.invoke(rt.resolve("make"), WitWriter().toReader()).int()
            addTrailing = true
            assertThrows<IllegalStateException> {
                rt.invoke(rt.resolve("call-imp"), WitWriter().toReader())
            }
            assertEquals(0, rt.async!!.state(0).handles.values().size, "rollbackLowering must remove inserted guest handle")
        }

        // 2. Successful callHost commits the move: hostHandleToReturn is consumed and cannot be dropped by the host.
        makeRt().use { rt ->
            hostHandleToReturn = rt.invoke(rt.resolve("make"), WitWriter().toReader()).int()
            addTrailing = false
            val newGuestHandle = rt.invoke(rt.resolve("call-imp"), WitWriter().toReader()).int()
            assertEquals(999, rt.resourceRep(0, newGuestHandle))
            assertThrows<IllegalStateException> { rt.dropResource(hostHandleToReturn) }
        }
    }

    @Test
    fun `lowerOwn rejects duplicate move and commitMoves consumes host handle (#276)`() {
        val tableDesc = AotResourceTableDesc(index = 0, resource = 0, imported = false, instance = 0, definedInInstance = 0)
        val opts = AotCanonOptions(StringEncoding.UTF8, instance = 0, memoryIndex = null, async = false)
        AotComponentBackend(imports = null, resourceTables = arrayOf(tableDesc), usesAsync = false).apply {
            registerOptions(0, opts)
            setExports(
                arrayOf(
                    AotExportDesc(
                        instance = null,
                        name = "make",
                        type = FuncType(emptyList(), listOf(WitType.Own(0))),
                        options = opts,
                        optionsIndex = 0,
                        func = AotCoreFunction { longArrayOf(resourceNew(0, 42).toLong()) },
                    ),
                ),
            )
        }.use { rt ->
            val h = rt.invoke(rt.resolve("make"), WitWriter().toReader()).int()
            val rc = rt.newResourceContext(AbiDirection.HOST_TO_GUEST)
            rc.lowerOwn(0, h)
            assertThrows<IllegalStateException> { rc.lowerOwn(0, h) }
            rc.commitMoves()
            assertThrows<IllegalStateException> { rt.dropResource(h) }
        }
    }

    @Test
    fun `AsyncHost table rejects thread_new_indirect start function with non-i32 param (#281)`() {
        val badFunc = FuncRef.core(
            owner = object : CoreModuleInstance {
                override fun invokeIndirect(funcIndex: Int, args: Array<Any?>): Array<Any?>? = null
            },
            funcIndex = 0,
            signature = "(J)V",
        )
        val tbl = WasmTable<FuncRef>(initialSize = 1, maxSize = 1, initValue = null).apply {
            set(0, badFunc)
        }
        AotComponentBackend(
            imports = null,
            resourceTables = emptyArray(),
            usesAsync = true,
        ).apply {
            registerTable(0, tbl)
        }.use { rt ->
            val abi = rt.async!!
            val dummyTask = Task(
                inst = abi.state(0),
                ftAsync = true,
                optsAsync = false,
                hasCallback = false,
                checkReturn = { _, _ -> false },
                onStart = { LongArray(0) },
                onResolve = {},
            )
            val dummyThread = wasm2kt.runtime.canonical.GuestThread(dummyTask, null)
            StackSwitching.installHostHandler(dummyThread)
            try {
                val err = assertThrows<ComponentTrapException> {
                    abi.invokeTrampoline(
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

    @Test
    fun `borrowing an owned resource into its defining instance tracks active lends`() {
        val tables = arrayOf(
            AotResourceTableDesc(index = 0, resource = 0, imported = false, instance = 0, definedInInstance = 0),
            AotResourceTableDesc(index = 1, resource = 0, imported = true, instance = 1, definedInInstance = 0),
        )
        val opts = AotCanonOptions(StringEncoding.UTF8, instance = 1, memoryIndex = null, async = false)
        fun makeRt(): AotComponentBackend = AotComponentBackend(
            imports = null,
            resourceTables = tables,
            usesAsync = true,
        ).apply {
            registerOptions(0, opts)
            registerAsyncTrampoline(0, AsyncTrampolineSpec("resource-transfer-own"))
            registerAsyncTrampoline(1, AsyncTrampolineSpec("resource-transfer-borrow"))
            registerAsyncTrampoline(2, AsyncTrampolineSpec("enter-sync-call"))
            registerAsyncTrampoline(3, AsyncTrampolineSpec("exit-sync-call"))
            setExports(
                arrayOf(
                    AotExportDesc(
                        null, "borrow-only", FuncType(emptyList(), listOf(WitType.S32)), opts,
                        AotCoreFunction {
                            val r = resourceNew(0, 42)
                            val h = callAsyncTrampoline(0, longArrayOf(r.toLong(), 0L, 1L))!![0]
                            callAsyncTrampoline(2, longArrayOf(1L, 0L, 0L))
                            val rep = callAsyncTrampoline(1, longArrayOf(h, 1L, 0L))!![0]
                            callAsyncTrampoline(3, LongArray(0))
                            callAsyncTrampoline(0, longArrayOf(h, 1L, 0L))
                            longArrayOf(rep)
                        },
                        optionsIndex = 0,
                    ),
                    AotExportDesc(
                        null, "borrow-and-take", FuncType(emptyList(), listOf(WitType.S32)), opts,
                        AotCoreFunction {
                            val r = resourceNew(0, 42)
                            val h = callAsyncTrampoline(0, longArrayOf(r.toLong(), 0L, 1L))!![0]
                            callAsyncTrampoline(2, longArrayOf(1L, 0L, 0L))
                            callAsyncTrampoline(1, longArrayOf(h, 1L, 0L))
                            callAsyncTrampoline(0, longArrayOf(h, 1L, 0L)) // must trap while lent
                            callAsyncTrampoline(3, LongArray(0))
                            longArrayOf(0L)
                        },
                        optionsIndex = 0,
                    ),
                    AotExportDesc(
                        null, "nested-sync", FuncType(emptyList(), listOf(WitType.S32)), opts,
                        AotCoreFunction {
                            val r = resourceNew(0, 42)
                            val h = callAsyncTrampoline(0, longArrayOf(r.toLong(), 0L, 1L))!![0]
                            callAsyncTrampoline(2, longArrayOf(1L, 0L, 0L))
                            val rep = callAsyncTrampoline(1, longArrayOf(h, 1L, 0L))!![0]
                            callAsyncTrampoline(2, longArrayOf(0L, 0L, 1L))
                            callAsyncTrampoline(3, LongArray(0))
                            callAsyncTrampoline(3, LongArray(0))
                            callAsyncTrampoline(0, longArrayOf(h, 1L, 0L))
                            longArrayOf(rep)
                        },
                        optionsIndex = 0,
                    ),
                    AotExportDesc(
                        null, "unreleased-borrow-exit", FuncType(emptyList(), listOf(WitType.S32)), opts,
                        AotCoreFunction {
                            val r = resourceNew(0, 42)
                            val h = callAsyncTrampoline(0, longArrayOf(r.toLong(), 0L, 1L))!![0]
                            callAsyncTrampoline(2, longArrayOf(1L, 0L, 1L))
                            callAsyncTrampoline(1, longArrayOf(h, 1L, 1L))
                            callAsyncTrampoline(3, LongArray(0)) // must trap with unreleased borrow handles
                            longArrayOf(0L)
                        },
                        optionsIndex = 0,
                    ),
                    AotExportDesc(
                        null, "make-host-res", FuncType(emptyList(), listOf(WitType.Own(0))), opts,
                        AotCoreFunction { longArrayOf(resourceNew(0, 42).toLong()) },
                        optionsIndex = 0,
                    ),
                    AotExportDesc(
                        null, "borrow-then-own",
                        FuncType(listOf("a" to WitType.Borrow(0), "b" to WitType.Own(0)), emptyList()),
                        opts,
                        AotCoreFunction { null },
                        optionsIndex = 0,
                    ),
                    AotExportDesc(
                        null, "take-host-res",
                        FuncType(listOf("a" to WitType.Own(0)), emptyList()),
                        opts,
                        AotCoreFunction { null },
                        optionsIndex = 0,
                    ),
                ),
            )
        }

        makeRt().use { rt ->
            val abi = rt.async!!
            assertEquals(42, rt.invoke(rt.resolve("borrow-only"), WitWriter().toReader()).int())
            assertEquals(0, abi.syncCallDepth())
            assertNull(StackSwitching.currentHandler())

            assertEquals(42, rt.invoke(rt.resolve("nested-sync"), WitWriter().toReader()).int())
            assertEquals(0, abi.syncCallDepth())
            assertNull(StackSwitching.currentHandler())

            val hostHandle = rt.invoke(rt.resolve("make-host-res"), WitWriter().toReader()).int()
            assertThrows<IllegalStateException> {
                rt.invoke(rt.resolve("borrow-then-own"), WitWriter().apply { int(hostHandle); int(hostHandle) }.toReader())
            }
            rt.invoke(rt.resolve("take-host-res"), WitWriter().apply { int(hostHandle) }.toReader())

            val trap = assertThrows<ComponentTrapException> {
                rt.invoke(rt.resolve("borrow-and-take"), WitWriter().toReader())
            }
            assertTrue("while it is lent" in trap.message!!, trap.message)
            assertEquals(0, abi.syncCallDepth())
            assertNull(StackSwitching.currentHandler())

            val poisoned = assertThrows<ComponentTrapException> {
                rt.invoke(rt.resolve("borrow-only"), WitWriter().toReader())
            }
            assertTrue("unusable" in poisoned.message!!)
        }

        makeRt().use { rt ->
            val abi = rt.async!!
            val borrowTrap = assertThrows<ComponentTrapException> {
                rt.invoke(rt.resolve("unreleased-borrow-exit"), WitWriter().toReader())
            }
            assertTrue("borrow handles still remain at the end of the call" in borrowTrap.message!!, borrowTrap.message)
            assertEquals(0, abi.syncCallDepth())
            assertNull(StackSwitching.currentHandler())
        }
    }
}
