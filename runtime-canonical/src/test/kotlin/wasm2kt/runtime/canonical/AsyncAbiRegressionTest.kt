@file:OptIn(InternalWasm2KtApi::class)

package wasm2kt.runtime.canonical

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import wasm2kt.runtime.AsyncHostFunction
import wasm2kt.runtime.ComponentBackend
import wasm2kt.runtime.ComponentTrapException
import wasm2kt.runtime.HostFunction
import wasm2kt.runtime.WitReader
import wasm2kt.runtime.WitStreamChunk
import wasm2kt.runtime.WitWriter
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class AsyncAbiRegressionTest {
    private class ByteArrayMemory(size: Int = 4096) : CanonicalMemory {
        val data = ByteArray(size)
        override val byteSize: Long get() = data.size.toLong()
        override fun backingByteArrayOrNull(): ByteArray = data
        override fun readByte(addr: Int): Byte = data[addr]
        override fun readShort(addr: Int): Short =
            ((data[addr].toInt() and 0xFF) or (data[addr + 1].toInt() shl 8)).toShort()
        override fun readInt(addr: Int): Int =
            (data[addr].toInt() and 0xFF) or ((data[addr + 1].toInt() and 0xFF) shl 8) or
                ((data[addr + 2].toInt() and 0xFF) shl 16) or (data[addr + 3].toInt() shl 24)
        override fun readLong(addr: Int): Long =
            (readInt(addr).toLong() and 0xFFFF_FFFFL) or (readInt(addr + 4).toLong() shl 32)
        override fun readBytes(addr: Int, len: Int): ByteArray = if (len == 0) ByteArray(0) else data.copyOfRange(addr, addr + len)
        override fun readBytesInto(addr: Int, dst: ByteArray, dstOffset: Int, len: Int) {
            if (len > 0) System.arraycopy(data, addr, dst, dstOffset, len)
        }
        override fun writeByte(addr: Int, value: Byte) { data[addr] = value }
        override fun writeShort(addr: Int, value: Short) {
            data[addr] = value.toByte()
            data[addr + 1] = (value.toInt() ushr 8).toByte()
        }
        override fun writeInt(addr: Int, value: Int) {
            data[addr] = value.toByte()
            data[addr + 1] = (value ushr 8).toByte()
            data[addr + 2] = (value ushr 16).toByte()
            data[addr + 3] = (value ushr 24).toByte()
        }
        override fun writeLong(addr: Int, value: Long) {
            writeInt(addr, value.toInt())
            writeInt(addr + 4, (value ushr 32).toInt())
        }
        override fun writeBytes(addr: Int, src: ByteArray, srcOffset: Int, len: Int) {
            if (len > 0) System.arraycopy(src, srcOffset, data, addr, len)
        }
    }

    private class FakeHost(
        val mem: ByteArrayMemory = ByteArrayMemory(),
        var syncImport: HostFunction = HostFunction { _, _ -> },
        var asyncImport: AsyncHostFunction? = null,
        var cancellableOption: Boolean = false,
        var streamElement: WitType? = null,
        val transmitTables: MutableMap<Pair<Boolean, Int>, AsyncTransmitTableInfo> = HashMap(),
        var reallocFn: (align: Int, size: Int) -> Int = { _, _ -> 256 },
    ) : AsyncBackendHost {
        override val guard = ComponentGuard()
        var commitCount = 0
        var rollbackCount = 0
        var releaseCount = 0
        var guestToHostCommitCount = 0
        var guestToHostRollbackCount = 0
        var guestToHostReleaseCount = 0
        val guestHandles = HandleTable()
        val resTable = ResourceTable(guestHandles, 0)
        val guestLends = ArrayList<ResourceHandle>()

        override val backend: ComponentBackend = object : ComponentBackend {
            override fun resolve(functionName: String): Int = 0
            override fun invoke(function: Int, args: WitReader): WitReader = WitReader(ByteArray(0))
            override fun dropResource(handle: Int) {}
            override fun close() {}
        }

        override fun checkUsable() = guard.checkUsable()
        override fun poison(message: String): Nothing = guard.poison(message)
        override fun <T> guest(block: () -> T): T = guard.guest(block = block)
        override fun asTrap(e: Throwable): Throwable = guard.mapTrap(e)
        override fun <T> withoutLeaving(block: () -> T): T = guard.withoutLeaving(block)
        override fun checkMayLeave(what: String) = guard.checkMayLeave(what)
        override fun <T> mapUnsupported(block: () -> T): T = block()
        override fun <T> bind(block: () -> T): T = block()
        override fun asContextElement(): CoroutineContext = EmptyCoroutineContext

        override fun context(
            optionsIndex: Int,
            direction: AbiBoundaryDirection,
            borrowScope: (() -> BorrowScope)?,
        ): AsyncAbiContext = object : AsyncAbiContext {
            override val memory: CanonicalMemory = mem
            override val encoding: StringEncoding = StringEncoding.UTF8
            override fun realloc(align: Int, size: Int): Int = 256
            override fun lowerOwn(table: Int, id: Int): Int = resTable.insert(id, own = true)
            override fun lowerBorrow(table: Int, id: Int): Int = error("unused")
            override fun liftOwn(table: Int, handle: Int): Int = resTable.remove(handle).rep
            override fun liftBorrow(table: Int, handle: Int): Int {
                val slot = resTable.slotOrNull(handle) ?: trap("Unknown resource handle $handle")
                slot.numLends++
                guestLends.add(slot)
                return slot.rep
            }

            override fun commitMoves() {
                commitCount++
                if (direction == AbiBoundaryDirection.GUEST_TO_HOST) guestToHostCommitCount++
            }
            override fun rollbackLowering() {
                rollbackCount++
                if (direction == AbiBoundaryDirection.GUEST_TO_HOST) guestToHostRollbackCount++
            }
            override fun releaseLends() {
                releaseCount++
                if (direction == AbiBoundaryDirection.GUEST_TO_HOST) guestToHostReleaseCount++
                for (h in guestLends) h.numLends--
                guestLends.clear()
            }
            override fun checkBorrowsDropped() {}
            override fun takeGuestLenders(target: (ResourceHandle) -> Unit) {
                for (h in guestLends) target(h)
                guestLends.clear()
            }
        }

        override fun resourceTable(tableIndex: Int): ResourceTable = resTable
        override fun resourceTableInfo(tableIndex: Int): AsyncResourceTableInfo = AsyncResourceTableInfo(true, 0, -1, 0)
        override fun registerHostResourceHandle(tableIndex: Int, rep: Int): Int = rep
        override fun peekHostResourceRep(tableIndex: Int, hostHandle: Int): Int = hostHandle
        override fun consumeHostResourceHandle(hostHandle: Int) {}
        override fun transmitTableInfo(tableIndex: Int, stream: Boolean): AsyncTransmitTableInfo =
            transmitTables[stream to tableIndex] ?: AsyncTransmitTableInfo(0, streamElement)
        override fun errorContextInstance(tableIndex: Int): Int = 0
        override fun canonOptions(optionsIndex: Int): AsyncCanonOptions = AsyncCanonOptions(
            stringEncoding = StringEncoding.UTF8,
            memoryIndex = 0,
            memory = { mem },
            realloc = { align, size -> reallocFn(align, size) },
            postReturn = null,
            callback = null,
            async = true,
            instance = 0,
            cancellable = cancellableOption,
        )
        override fun memory(memoryIndex: Int): CanonicalMemory = mem
        override fun callback(callbackIndex: Int): (LongArray) -> LongArray = { LongArray(0) }
        override fun postReturn(postReturnIndex: Int): (LongArray) -> Unit = {}
        override fun table(tableIndex: Int): AsyncTable? = null
        override fun importDispatchKey(importIndex: Int): String = "test#imp"
        override fun hostImport(importIndex: Int): HostFunction = syncImport
        override fun asyncHostImport(importIndex: Int): AsyncHostFunction? = asyncImport
    }

    @Test
    fun `callHostAsync commits moves on success and rolls back on failure (#276)`() = runBlocking {
        // Sync host function branch
        val syncHost = FakeHost(syncImport = HostFunction { _, r -> r.int(7) })
        val syncAbi = AsyncAbi(syncHost)
        val type = FuncType(emptyList(), listOf(WitType.S32), async = false)
        val res = syncAbi.callHostAsync(0, type, 0, longArrayOf(64L))
        assertEquals(Subtask.State.RETURNED.toLong(), res[0])
        assertEquals(7, syncHost.mem.readInt(64))
        assertEquals(1, syncHost.commitCount)
        assertEquals(0, syncHost.rollbackCount)
        assertEquals(1, syncHost.releaseCount)
        syncAbi.close()

        // Sync host function branch: unread trailing result bytes trigger rollback
        val badSyncHost = FakeHost(syncImport = HostFunction { _, r -> r.int(7); r.int(8) })
        val badSyncAbi = AsyncAbi(badSyncHost)
        assertThrows<IllegalStateException> {
            badSyncAbi.callHostAsync(0, type, 0, longArrayOf(64L))
        }
        assertEquals(0, badSyncHost.commitCount)
        assertEquals(1, badSyncHost.rollbackCount)
        assertEquals(1, badSyncHost.releaseCount)
        badSyncAbi.close()

        // Suspending host function branch
        val asyncHost = FakeHost(asyncImport = AsyncHostFunction { _, r -> r.int(99) })
        val asyncAbi = AsyncAbi(asyncHost)
        val asyncType = FuncType(emptyList(), listOf(WitType.S32), async = true)
        val spec = AsyncExportSpec("run", FuncType(emptyList(), listOf(WitType.S32), async = true), 0) {
            val started = asyncAbi.callHostAsync(0, asyncType, 0, longArrayOf(64L))
            val subtaskIdx = (started[0] ushr 4).toInt()
            val wset = asyncAbi.invokeTrampoline(AsyncTrampolineSpec("waitable-set-new", instance = 0), null, LongArray(0))!![0].toInt()
            asyncAbi.invokeTrampoline(AsyncTrampolineSpec("waitable-join", instance = 0), null, longArrayOf(subtaskIdx.toLong(), wset.toLong()))
            val code = asyncAbi.invokeTrampoline(AsyncTrampolineSpec("waitable-set-wait", instance = 0, options = 0), null, longArrayOf(wset.toLong(), 128L))!![0].toInt()
            assertEquals(EventCode.SUBTASK, code)
            asyncAbi.invokeTrampoline(
                AsyncTrampolineSpec("task-return", instance = 0, options = 0, results = listOf(WitType.S32)),
                null,
                longArrayOf(asyncHost.mem.readInt(64).toLong()),
            )
            LongArray(0)
        }
        assertEquals(99, asyncAbi.invokeSuspending(spec, WitReader(ByteArray(0))).int())
        assertEquals(1, asyncHost.guestToHostCommitCount)
        assertEquals(0, asyncHost.guestToHostRollbackCount)
        assertEquals(1, asyncHost.guestToHostReleaseCount)
        asyncAbi.close()
    }

    @Test
    fun `callHostAsync rejects invalid retPtr before invoking host import (#281)`() = runBlocking {
        var calls = 0
        val host = FakeHost(
            syncImport = HostFunction { _, r -> calls++; r.int(1) },
            asyncImport = AsyncHostFunction { _, r -> calls++; r.int(1) },
        )
        val abi = AsyncAbi(host)
        val syncType = FuncType(emptyList(), listOf(WitType.S32), async = false)
        val asyncType = FuncType(emptyList(), listOf(WitType.S32), async = true)
        // Misaligned pointer (align = 4)
        assertThrows<ComponentTrapException> { abi.callHostAsync(0, syncType, 0, longArrayOf(2L)) }
        assertThrows<ComponentTrapException> { abi.callHostAsync(0, asyncType, 0, longArrayOf(2L)) }
        // Out-of-bounds pointer
        assertThrows<ComponentTrapException> { abi.callHostAsync(0, syncType, 0, longArrayOf(4096L)) }
        assertThrows<ComponentTrapException> { abi.callHostAsync(0, asyncType, 0, longArrayOf(4096L)) }
        assertEquals(0, calls, "host import must not run when retPtr is invalid")
        abi.close()
    }

    @Test
    fun `waitable-set wait and poll propagate cancellable from options and return TASK_CANCELLED (#277)`() = runBlocking {
        val gate = CompletableDeferred<Unit>()
        val host = FakeHost(
            cancellableOption = true,
            asyncImport = AsyncHostFunction { _, _ -> gate.await() },
        )
        val abi = AsyncAbi(host)
        val entered = CompletableDeferred<Unit>()
        val waitCode = CompletableDeferred<Int>()
        val guestDone = CompletableDeferred<Unit>()
        val exportType = FuncType(emptyList(), emptyList(), async = true)
        val impType = FuncType(emptyList(), emptyList(), async = true)
        val spec = AsyncExportSpec("wait-cancel", exportType, 0) {
            try {
                val wset = abi.invokeTrampoline(AsyncTrampolineSpec("waitable-set-new", instance = 0), null, LongArray(0))!![0].toInt()
                // Start a pending async import so hostWork > 0 and waitable-set.wait actually suspends instead of deadlocking.
                val started = abi.callHostAsync(0, impType, 0, LongArray(0))
                val subtaskIdx = (started[0] ushr 4).toInt()
                abi.invokeTrampoline(AsyncTrampolineSpec("waitable-join", instance = 0), null, longArrayOf(subtaskIdx.toLong(), wset.toLong()))
                entered.complete(Unit)
                // Trampoline spec has cancellable = false, relying on AsyncCanonOptions.cancellable = true
                val code = abi.invokeTrampoline(
                    AsyncTrampolineSpec("waitable-set-wait", instance = 0, options = 0, cancellable = false),
                    null,
                    longArrayOf(wset.toLong(), 128L),
                )!![0].toInt()
                waitCode.complete(code)
                abi.invokeTrampoline(AsyncTrampolineSpec("task-cancel", instance = 0), null, LongArray(0))
                guestDone.complete(Unit)
                LongArray(0)
            } catch (t: Throwable) {
                entered.completeExceptionally(t)
                waitCode.completeExceptionally(t)
                guestDone.completeExceptionally(t)
                throw t
            }
        }
        val job = launch {
            val ignored = runCatching { abi.invokeSuspending(spec, WitReader(ByteArray(0))) }
            check(ignored.isFailure)
        }
        withTimeout(5_000) {
            entered.await()
        }
        // Wait for the current SessionLoop step to finish so the guest thread is suspended in waitable-set.wait.
        abi.onSession { }
        job.cancel()
        withTimeout(5_000) { job.join() }
        // Drain the queued cancellation runnable (requestCancellation + drain) before releasing the host import.
        abi.onSession { }
        gate.complete(Unit)
        assertTrue(waitCode.isCompleted, "waitable-set.wait with options.cancellable=true must resume on cancellation")
        assertEquals(
            EventCode.TASK_CANCELLED,
            withTimeout(5_000) { waitCode.await() },
            "waitable-set.wait with options.cancellable=true must deliver TASK_CANCELLED",
        )
        withTimeout(5_000) { guestDone.await() }
        abi.close()

        // Also test waitable-set-poll with cancellable from options on a fresh instance
        val pollHost = FakeHost(cancellableOption = true)
        val pollAbi = AsyncAbi(pollHost)
        var sawTaskCancelledOnPoll = false
        val pollSpec = AsyncExportSpec("poll-cancel", exportType, 0) {
            val wset = pollAbi.invokeTrampoline(AsyncTrampolineSpec("waitable-set-new", instance = 0), null, LongArray(0))!![0].toInt()
            currentTask().state = Task.State.PENDING_CANCEL
            val code = pollAbi.invokeTrampoline(
                AsyncTrampolineSpec("waitable-set-poll", instance = 0, options = 0, cancellable = false),
                null,
                longArrayOf(wset.toLong(), 128L),
            )!![0].toInt()
            sawTaskCancelledOnPoll = code == EventCode.TASK_CANCELLED
            pollAbi.invokeTrampoline(AsyncTrampolineSpec("task-cancel", instance = 0), null, LongArray(0))
            LongArray(0)
        }
        assertThrows<kotlinx.coroutines.CancellationException> {
            pollAbi.invokeSuspending(pollSpec, WitReader(ByteArray(0)))
        }
        assertTrue(sawTaskCancelledOnPoll, "waitable-set.poll with options.cancellable=true must deliver TASK_CANCELLED")
        pollAbi.close()
    }

    @Test
    fun `liftBorrow keeps numLends positive during async host import and releases on resolve (#278)`() = runBlocking {
        val gate = CompletableDeferred<Unit>()
        val host = FakeHost(
            asyncImport = AsyncHostFunction { a, _ ->
                assertEquals(42, a.int())
                gate.await()
            },
        )
        val abi = AsyncAbi(host)
        val importType = FuncType(listOf("r" to WitType.Borrow(0)), emptyList(), async = true)
        val spec = AsyncExportSpec("borrow-async", FuncType(emptyList(), emptyList(), async = true), 0) {
            val handle = host.resTable.insert(42, own = true)
            val started = abi.callHostAsync(0, importType, 0, longArrayOf(handle.toLong()))
            val subtaskIdx = (started[0] ushr 4).toInt()
            // While host coroutine is suspended, numLends must be 1 and liftOwn must trap.
            assertEquals(1, host.resTable.slotOrNull(handle)?.numLends)
            assertThrows<ComponentTrapException> { abi.liftOwn(0, handle) }

            val wset = abi.invokeTrampoline(AsyncTrampolineSpec("waitable-set-new", instance = 0), null, LongArray(0))!![0].toInt()
            abi.invokeTrampoline(AsyncTrampolineSpec("waitable-join", instance = 0), null, longArrayOf(subtaskIdx.toLong(), wset.toLong()))
            gate.complete(Unit)
            val code = abi.invokeTrampoline(AsyncTrampolineSpec("waitable-set-wait", instance = 0, options = 0), null, longArrayOf(wset.toLong(), 128L))!![0].toInt()
            assertEquals(EventCode.SUBTASK, code)
            assertEquals(0, host.resTable.slotOrNull(handle)?.numLends)
            assertEquals(42, abi.liftOwn(0, handle))
            abi.invokeTrampoline(AsyncTrampolineSpec("task-return", instance = 0, options = 0, results = emptyList()), null, LongArray(0))
            LongArray(0)
        }
        abi.invokeSuspending(spec, WitReader(ByteArray(0)))
        abi.close()
    }

    @Test
    fun `HostReadableBuffer skips strings and fixed lists in bulk and rejects oversized zero-sized lists (#280, #282)`() = runBlocking {
        // 1. Stream of record { s: string, xs: list<u32>, tag: u8 }
        val elemType = WitType.Record(
            listOf(
                "s" to WitType.Str,
                "xs" to WitType.ListOf(WitType.U32),
                "tag" to WitType.U8,
            ),
        )
        val host = FakeHost(streamElement = elemType)
        val abi = AsyncAbi(host)
        val bytes = WitWriter().apply {
            string("hello-world")
            length(3); int(10); int(20); int(30)
            byte(77)
        }.toByteArray()
        val hostStream = abi.onSession { abi.newHostStream(bytes, 1) }
        val spec = AsyncExportSpec("read-stream", FuncType(emptyList(), listOf(WitType.S32), async = true), 0) {
            val h = abi.lowerEndFromHost(0, hostStream, stream = true)
            val rc = abi.invokeTrampoline(
                AsyncTrampolineSpec("stream-read", table = 0, options = 0),
                null,
                longArrayOf(h.toLong(), 64L, 1L),
            )!![0].toInt()
            if (rc == BLOCKED) {
                val wset = abi.invokeTrampoline(AsyncTrampolineSpec("waitable-set-new", instance = 0), null, LongArray(0))!![0].toInt()
                abi.invokeTrampoline(AsyncTrampolineSpec("waitable-join", instance = 0), null, longArrayOf(h.toLong(), wset.toLong()))
                val code = abi.invokeTrampoline(AsyncTrampolineSpec("waitable-set-wait", instance = 0, options = 0), null, longArrayOf(wset.toLong(), 128L))!![0].toInt()
                assertEquals(EventCode.STREAM_READ, code)
            }
            val tag = host.mem.readByte(64 + 16).toInt() and 0xFF
            abi.invokeTrampoline(
                AsyncTrampolineSpec("task-return", instance = 0, options = 0, results = listOf(WitType.S32)),
                null,
                longArrayOf(tag.toLong()),
            )
            LongArray(0)
        }
        assertEquals(77, abi.invokeSuspending(spec, WitReader(ByteArray(0))).int())
        abi.close()

        // 2. Zero-sized element list inside stream element rejects oversized count
        val zeroListHost = FakeHost(streamElement = WitType.ListOf(WitType.Tuple(emptyList())))
        val zeroListAbi = AsyncAbi(zeroListHost)
        val over = (CanonicalAbi.MAX_LIST_BYTE_LENGTH + 1).toInt()
        val badBytes = WitWriter().apply { int(over) }.toByteArray()
        val badStream = zeroListAbi.onSession { zeroListAbi.newHostStream(badBytes, 1) }
        val badSpec = AsyncExportSpec("bad-zero-stream", FuncType(emptyList(), emptyList(), async = true), 0) {
            val h = zeroListAbi.lowerEndFromHost(0, badStream, stream = true)
            val rc = zeroListAbi.invokeTrampoline(
                AsyncTrampolineSpec("stream-read", table = 0, options = 0),
                null,
                longArrayOf(h.toLong(), 64L, 1L),
            )!![0].toInt()
            if (rc == BLOCKED) {
                val wset = zeroListAbi.invokeTrampoline(AsyncTrampolineSpec("waitable-set-new", instance = 0), null, LongArray(0))!![0].toInt()
                zeroListAbi.invokeTrampoline(AsyncTrampolineSpec("waitable-join", instance = 0), null, longArrayOf(h.toLong(), wset.toLong()))
                zeroListAbi.invokeTrampoline(AsyncTrampolineSpec("waitable-set-wait", instance = 0, options = 0), null, longArrayOf(wset.toLong(), 128L))
            }
            LongArray(0)
        }
        assertThrows<IllegalArgumentException> {
            zeroListAbi.invokeSuspending(badSpec, WitReader(ByteArray(0)))
        }
        assertNull(zeroListHost.guard.poisoned, "Host value error must not poison the instance")
        zeroListAbi.close()
    }

    @Test
    fun `intra-component stream and future copy traps on bool and char including zero-length (#306)`() = runBlocking {
        // 1. future<char> and future<bool> trap on read-after-write and write-after-read
        for (elemType in listOf(WitType.Char, WitType.Bool)) {
            for (writeFirst in listOf(true, false)) {
                val host = FakeHost(streamElement = elemType)
                val abi = AsyncAbi(host)
                var reachedAfterCopy = false
                val spec = AsyncExportSpec("intra-future", FuncType(emptyList(), emptyList(), async = true), 0) {
                    val pair = abi.invokeTrampoline(AsyncTrampolineSpec("future-new", table = 0), null, LongArray(0))!![0]
                    val rx = pair.toInt()
                    val tx = (pair ushr 32).toInt()
                    if (writeFirst) {
                        assertEquals(BLOCKED, abi.invokeTrampoline(AsyncTrampolineSpec("future-write", table = 0, options = 0), null, longArrayOf(tx.toLong(), 0L))!![0].toInt())
                        abi.invokeTrampoline(AsyncTrampolineSpec("future-read", table = 0, options = 0), null, longArrayOf(rx.toLong(), 8L))
                    } else {
                        assertEquals(BLOCKED, abi.invokeTrampoline(AsyncTrampolineSpec("future-read", table = 0, options = 0), null, longArrayOf(rx.toLong(), 8L))!![0].toInt())
                        abi.invokeTrampoline(AsyncTrampolineSpec("future-write", table = 0, options = 0), null, longArrayOf(tx.toLong(), 0L))
                    }
                    reachedAfterCopy = true
                    LongArray(0)
                }
                val err = assertThrows<ComponentTrapException> {
                    abi.invokeSuspending(spec, WitReader(ByteArray(0)))
                }
                assertTrue(!reachedAfterCopy, "built-in must trap directly for $elemType (writeFirst=$writeFirst)")
                assertTrue("non-numeric payload" in err.message!!, err.message)
                abi.close()
            }
        }

        // 2. stream<bool> traps for all zero-length and non-zero combinations in both orders
        for (writeFirst in listOf(true, false)) {
            for (wLen in listOf(0, 1)) {
                for (rLen in listOf(0, 1)) {
                    val host = FakeHost(streamElement = WitType.Bool)
                    val abi = AsyncAbi(host)
                    var reachedAfterCopy = false
                    val spec = AsyncExportSpec("intra-stream-bool", FuncType(emptyList(), emptyList(), async = true), 0) {
                        val pair = abi.invokeTrampoline(AsyncTrampolineSpec("stream-new", table = 0), null, LongArray(0))!![0]
                        val rx = pair.toInt()
                        val tx = (pair ushr 32).toInt()
                        if (writeFirst) {
                            assertEquals(BLOCKED, abi.invokeTrampoline(AsyncTrampolineSpec("stream-write", table = 0, options = 0), null, longArrayOf(tx.toLong(), 0L, wLen.toLong()))!![0].toInt())
                            abi.invokeTrampoline(AsyncTrampolineSpec("stream-read", table = 0, options = 0), null, longArrayOf(rx.toLong(), 8L, rLen.toLong()))
                        } else {
                            assertEquals(BLOCKED, abi.invokeTrampoline(AsyncTrampolineSpec("stream-read", table = 0, options = 0), null, longArrayOf(rx.toLong(), 8L, rLen.toLong()))!![0].toInt())
                            abi.invokeTrampoline(AsyncTrampolineSpec("stream-write", table = 0, options = 0), null, longArrayOf(tx.toLong(), 0L, wLen.toLong()))
                        }
                        reachedAfterCopy = true
                        LongArray(0)
                    }
                    val err = assertThrows<ComponentTrapException> {
                        abi.invokeSuspending(spec, WitReader(ByteArray(0)))
                    }
                    assertTrue(!reachedAfterCopy, "stream<bool> must trap (writeFirst=$writeFirst, wLen=$wLen, rLen=$rLen)")
                    assertTrue("non-numeric payload" in err.message!!, err.message)
                    abi.close()
                }
            }
        }

        // 3. Empty payload and numeric payloads remain allowed intra-component
        for (elemType in listOf(null, WitType.U8, WitType.S32, WitType.F64)) {
            val host = FakeHost(streamElement = elemType)
            val abi = AsyncAbi(host)
            val spec = AsyncExportSpec("intra-numeric", FuncType(emptyList(), listOf(WitType.S32), async = true), 0) {
                val pair = abi.invokeTrampoline(AsyncTrampolineSpec("stream-new", table = 0), null, LongArray(0))!![0]
                val rx = pair.toInt()
                val tx = (pair ushr 32).toInt()
                assertEquals(BLOCKED, abi.invokeTrampoline(AsyncTrampolineSpec("stream-write", table = 0, options = 0), null, longArrayOf(tx.toLong(), 0L, 1L))!![0].toInt())
                val res = abi.invokeTrampoline(AsyncTrampolineSpec("stream-read", table = 0, options = 0), null, longArrayOf(rx.toLong(), 16L, 1L))!![0].toInt()
                assertEquals(CopyResult.COMPLETED or (1 shl 4), res)
                abi.invokeTrampoline(AsyncTrampolineSpec("task-return", instance = 0, options = 0, results = listOf(WitType.S32)), null, longArrayOf(1L))
                LongArray(0)
            }
            assertEquals(1, abi.invokeSuspending(spec, WitReader(ByteArray(0))).int())
            abi.close()
        }
    }

    @Test
    fun `failing host future and stream propagate errors without unwritten future drop or silent EOF (#308)`() = runBlocking {
        // 1. Failing newHostFuture (IllegalStateException) traps and poisons, never delivering DROPPED to live reader
        run {
            val host = FakeHost(streamElement = WitType.U32)
            val abi = AsyncAbi(host)
            var readerResumedWithDropped = false
            val futureId = abi.onSession { abi.newHostFuture { throw IllegalStateException("upstream boom") } }
            val spec = AsyncExportSpec("read-future", FuncType(emptyList(), emptyList(), async = true), 0) {
                val h = abi.lowerEndFromHost(0, futureId, stream = false)
                val rc = abi.invokeTrampoline(AsyncTrampolineSpec("future-read", table = 0, options = 0), null, longArrayOf(h.toLong(), 64L))!![0].toInt()
                if (rc == BLOCKED) {
                    val wset = abi.invokeTrampoline(AsyncTrampolineSpec("waitable-set-new", instance = 0), null, LongArray(0))!![0].toInt()
                    abi.invokeTrampoline(AsyncTrampolineSpec("waitable-join", instance = 0), null, longArrayOf(h.toLong(), wset.toLong()))
                    abi.invokeTrampoline(AsyncTrampolineSpec("waitable-set-wait", instance = 0, options = 0), null, longArrayOf(wset.toLong(), 128L))
                    if (host.mem.readInt(132) == CopyResult.DROPPED) readerResumedWithDropped = true
                } else if (rc == CopyResult.DROPPED) {
                    readerResumedWithDropped = true
                }
                LongArray(0)
            }
            val err = assertThrows<ComponentTrapException> { abi.invokeSuspending(spec, WitReader(ByteArray(0))) }
            assertTrue("upstream boom" in err.message!!, err.message)
            assertTrue(!readerResumedWithDropped, "live future reader must never receive DROPPED")
            assertNotNull(host.guard.poisoned)
            abi.close()
        }

        // 2. Cancelled host future (CancellationException while reader is live) also traps, never delivering DROPPED
        run {
            val host = FakeHost(streamElement = WitType.U32)
            val abi = AsyncAbi(host)
            var readerResumedWithDropped = false
            val cancelled = CompletableDeferred<ByteArray>().apply { cancel() }
            val futureId = abi.onSession { abi.newHostFuture { cancelled.await() } }
            val spec = AsyncExportSpec("read-cancelled-future", FuncType(emptyList(), emptyList(), async = true), 0) {
                val h = abi.lowerEndFromHost(0, futureId, stream = false)
                val rc = abi.invokeTrampoline(AsyncTrampolineSpec("future-read", table = 0, options = 0), null, longArrayOf(h.toLong(), 64L))!![0].toInt()
                if (rc == BLOCKED) {
                    val wset = abi.invokeTrampoline(AsyncTrampolineSpec("waitable-set-new", instance = 0), null, LongArray(0))!![0].toInt()
                    abi.invokeTrampoline(AsyncTrampolineSpec("waitable-join", instance = 0), null, longArrayOf(h.toLong(), wset.toLong()))
                    abi.invokeTrampoline(AsyncTrampolineSpec("waitable-set-wait", instance = 0, options = 0), null, longArrayOf(wset.toLong(), 128L))
                    if (host.mem.readInt(132) == CopyResult.DROPPED) readerResumedWithDropped = true
                }
                LongArray(0)
            }
            assertThrows<ComponentTrapException> { abi.invokeSuspending(spec, WitReader(ByteArray(0))) }
            assertTrue(!readerResumedWithDropped)
            assertNotNull(host.guard.poisoned)
            abi.close()
        }

        // 3. Mid-stream Flow exception traps instead of silently ending the stream
        run {
            val host = FakeHost(streamElement = WitType.U32)
            val abi = AsyncAbi(host)
            var sawEof = false
            val streamId = abi.onSession {
                abi.newHostStream(
                    flow {
                        emit(WitStreamChunk(1, WitWriter().apply { int(42) }.toByteArray()))
                        throw IllegalStateException("stream broke")
                    },
                )
            }
            val spec = AsyncExportSpec("read-failing-stream", FuncType(emptyList(), emptyList(), async = true), 0) {
                val h = abi.lowerEndFromHost(0, streamId, stream = true)
                val wset = abi.invokeTrampoline(AsyncTrampolineSpec("waitable-set-new", instance = 0), null, LongArray(0))!![0].toInt()
                abi.invokeTrampoline(AsyncTrampolineSpec("waitable-join", instance = 0), null, longArrayOf(h.toLong(), wset.toLong()))
                while (true) {
                    val rc = abi.invokeTrampoline(AsyncTrampolineSpec("stream-read", table = 0, options = 0), null, longArrayOf(h.toLong(), 64L, 1L))!![0].toInt()
                    val status = if (rc == BLOCKED) {
                        abi.invokeTrampoline(AsyncTrampolineSpec("waitable-set-wait", instance = 0, options = 0), null, longArrayOf(wset.toLong(), 128L))
                        host.mem.readInt(132)
                    } else {
                        rc
                    }
                    if ((status and 0xf) == CopyResult.DROPPED) {
                        sawEof = true
                        break
                    }
                }
                LongArray(0)
            }
            val err = assertThrows<ComponentTrapException> { abi.invokeSuspending(spec, WitReader(ByteArray(0))) }
            assertTrue("stream broke" in err.message!!, err.message)
            assertTrue(!sawEof, "failing host stream must not appear as normal EOF")
            assertNotNull(host.guard.poisoned)
            abi.close()
        }
    }

    @Test
    fun `bad WitStreamChunk and Flow encoding errors throw IllegalArgumentException without poisoning while cabi_realloc traps poison (#308)`() = runBlocking {
        // 1. Negative count, empty chunk with trailing bytes, non-empty chunk with trailing bytes, bad char, bad UTF-8, Flow encoding IAE
        val badCases: List<Pair<WitType, () -> kotlinx.coroutines.flow.Flow<WitStreamChunk>>> = listOf(
            WitType.U32 to { flow { emit(WitStreamChunk(-1, ByteArray(0))) } },
            WitType.U32 to { flow { emit(WitStreamChunk(0, ByteArray(4))) } },
            WitType.U32 to { flow { emit(WitStreamChunk(1, ByteArray(8))) } },
            WitType.U32 to { flow { emit(WitStreamChunk(2, ByteArray(4))) } },
            WitType.Bool to { flow { emit(WitStreamChunk(1, byteArrayOf(2))) } },
            WitType.Char to { flow { emit(WitStreamChunk(1, WitWriter().apply { int(0xD800) }.toByteArray())) } },
            WitType.Str to { flow { emit(WitStreamChunk(1, WitWriter().apply { length(1); byte(0xFF) }.toByteArray())) } },
            WitType.Str to { flow { emit(WitStreamChunk(1, WitWriter().apply { string("\uD800") }.toByteArray())) } },
        )
        for ((elemType, chunkFlowFactory) in badCases) {
            val host = FakeHost(streamElement = elemType)
            val abi = AsyncAbi(host)
            val streamId = abi.onSession { abi.newHostStream(chunkFlowFactory()) }
            val readSpec = AsyncExportSpec("read-bad", FuncType(emptyList(), emptyList(), async = true), 0) {
                val h = abi.lowerEndFromHost(0, streamId, stream = true)
                val rc = abi.invokeTrampoline(AsyncTrampolineSpec("stream-read", table = 0, options = 0), null, longArrayOf(h.toLong(), 64L, 1L))!![0].toInt()
                if (rc == BLOCKED) {
                    val wset = abi.invokeTrampoline(AsyncTrampolineSpec("waitable-set-new", instance = 0), null, LongArray(0))!![0].toInt()
                    abi.invokeTrampoline(AsyncTrampolineSpec("waitable-join", instance = 0), null, longArrayOf(h.toLong(), wset.toLong()))
                    abi.invokeTrampoline(AsyncTrampolineSpec("waitable-set-wait", instance = 0, options = 0), null, longArrayOf(wset.toLong(), 128L))
                }
                LongArray(0)
            }
            assertThrows<IllegalArgumentException> {
                abi.invokeSuspending(readSpec, WitReader(ByteArray(0)))
            }
            assertNull(host.guard.poisoned, "Host value error for $elemType must NOT poison instance")

            // Instance remains usable after host value error
            val pingSpec = AsyncExportSpec("ping", FuncType(emptyList(), listOf(WitType.S32), async = true), 0) {
                abi.invokeTrampoline(AsyncTrampolineSpec("task-return", instance = 0, options = 0, results = listOf(WitType.S32)), null, longArrayOf(7L))
                LongArray(0)
            }
            assertEquals(7, abi.invokeSuspending(pingSpec, WitReader(ByteArray(0))).int())
            abi.close()
        }

        // 2. Guest cabi_realloc trap during valid host string chunk copy MUST trap and poison the instance
        val trapHost = FakeHost(
            streamElement = WitType.Str,
            reallocFn = { _, _ -> trap("guest cabi_realloc exploded") },
        )
        val trapAbi = AsyncAbi(trapHost)
        val validStringStream = trapAbi.onSession {
            trapAbi.newHostStream(WitWriter().apply { string("hello") }.toByteArray(), 1)
        }
        val trapSpec = AsyncExportSpec("read-realloc-trap", FuncType(emptyList(), emptyList(), async = true), 0) {
            val h = trapAbi.lowerEndFromHost(0, validStringStream, stream = true)
            val rc = trapAbi.invokeTrampoline(AsyncTrampolineSpec("stream-read", table = 0, options = 0), null, longArrayOf(h.toLong(), 64L, 1L))!![0].toInt()
            if (rc == BLOCKED) {
                val wset = trapAbi.invokeTrampoline(AsyncTrampolineSpec("waitable-set-new", instance = 0), null, LongArray(0))!![0].toInt()
                trapAbi.invokeTrampoline(AsyncTrampolineSpec("waitable-join", instance = 0), null, longArrayOf(h.toLong(), wset.toLong()))
                trapAbi.invokeTrampoline(AsyncTrampolineSpec("waitable-set-wait", instance = 0, options = 0), null, longArrayOf(wset.toLong(), 128L))
            }
            LongArray(0)
        }
        val trapErr = assertThrows<ComponentTrapException> {
            trapAbi.invokeSuspending(trapSpec, WitReader(ByteArray(0)))
        }
        assertTrue("guest cabi_realloc exploded" in trapErr.message!!, trapErr.message)
        assertNotNull(trapHost.guard.poisoned, "Guest cabi_realloc trap MUST poison instance")
        trapAbi.close()
    }

    @Test
    fun `host future and stream start lazily on first read and unread drop closes AutoCloseable without invoking producer (#311)`() = runBlocking {
        // 1. Unread drop of host future and stream never evaluates producer, still closes AutoCloseable
        run {
            val host = FakeHost(streamElement = WitType.U32)
            val abi = AsyncAbi(host)
            val futureInvocations = AtomicInteger(0)
            val streamCollections = AtomicInteger(0)
            val streamClosed = AtomicInteger(0)
            val futureId = abi.onSession {
                abi.newHostFuture {
                    futureInvocations.incrementAndGet()
                    WitWriter().apply { int(123) }.toByteArray()
                }
            }
            val streamId = abi.onSession {
                val chunks = flow {
                    streamCollections.incrementAndGet()
                    emit(WitStreamChunk(1, WitWriter().apply { int(456) }.toByteArray()))
                }
                abi.newHostStream(object : kotlinx.coroutines.flow.Flow<WitStreamChunk> by chunks, AutoCloseable {
                    override fun close() {
                        streamClosed.incrementAndGet()
                    }
                })
            }
            val dropUnreadSpec = AsyncExportSpec("drop-unread", FuncType(emptyList(), listOf(WitType.S32), async = true), 0) {
                val fh = abi.lowerEndFromHost(0, futureId, stream = false)
                val sh = abi.lowerEndFromHost(0, streamId, stream = true)
                // Neither producer has been started after lowering
                assertEquals(0, futureInvocations.get())
                assertEquals(0, streamCollections.get())
                abi.invokeTrampoline(AsyncTrampolineSpec("future-drop-readable", table = 0), null, longArrayOf(fh.toLong()))
                abi.invokeTrampoline(AsyncTrampolineSpec("stream-drop-readable", table = 0), null, longArrayOf(sh.toLong()))
                abi.invokeTrampoline(AsyncTrampolineSpec("task-return", instance = 0, options = 0, results = listOf(WitType.S32)), null, longArrayOf(99L))
                LongArray(0)
            }
            assertEquals(99, abi.invokeSuspending(dropUnreadSpec, WitReader(ByteArray(0))).int())
            assertEquals(0, futureInvocations.get(), "unread future lambda must not be evaluated")
            assertEquals(0, streamCollections.get(), "unread stream flow must not be collected")
            assertEquals(1, streamClosed.get(), "unread AutoCloseable stream must be closed on drop")
            abi.close()
        }

        // 2. Zero-length stream.read triggers lazy evaluation and subsequent read receives the buffered chunk
        run {
            val host = FakeHost(streamElement = WitType.U32)
            val abi = AsyncAbi(host)
            val collections = AtomicInteger(0)
            val streamId = abi.onSession {
                abi.newHostStream(
                    flow {
                        collections.incrementAndGet()
                        emit(WitStreamChunk(2, WitWriter().apply { int(11); int(22) }.toByteArray()))
                    },
                )
            }
            val zeroReadSpec = AsyncExportSpec("zero-read", FuncType(emptyList(), listOf(WitType.S32), async = true), 0) {
                val h = abi.lowerEndFromHost(0, streamId, stream = true)
                assertEquals(0, collections.get(), "must not collect before first read")
                val rc0 = abi.invokeTrampoline(AsyncTrampolineSpec("stream-read", table = 0, options = 0), null, longArrayOf(h.toLong(), 64L, 0L))!![0].toInt()
                assertEquals(BLOCKED, rc0)
                val wset = abi.invokeTrampoline(AsyncTrampolineSpec("waitable-set-new", instance = 0), null, LongArray(0))!![0].toInt()
                abi.invokeTrampoline(AsyncTrampolineSpec("waitable-join", instance = 0), null, longArrayOf(h.toLong(), wset.toLong()))
                val evCode = abi.invokeTrampoline(AsyncTrampolineSpec("waitable-set-wait", instance = 0, options = 0), null, longArrayOf(wset.toLong(), 128L))!![0].toInt()
                assertEquals(EventCode.STREAM_READ, evCode)
                assertEquals(CopyResult.COMPLETED, host.mem.readInt(132))
                assertEquals(1, collections.get(), "zero-length read must trigger collection")
                val rc2 = abi.invokeTrampoline(AsyncTrampolineSpec("stream-read", table = 0, options = 0), null, longArrayOf(h.toLong(), 64L, 2L))!![0].toInt()
                assertEquals(CopyResult.COMPLETED or (2 shl 4), rc2)
                val sum = host.mem.readInt(64) + host.mem.readInt(68)
                abi.invokeTrampoline(AsyncTrampolineSpec("task-return", instance = 0, options = 0, results = listOf(WitType.S32)), null, longArrayOf(sum.toLong()))
                LongArray(0)
            }
            assertEquals(33, abi.invokeSuspending(zeroReadSpec, WitReader(ByteArray(0))).int())
            assertEquals(1, collections.get())
            abi.close()
        }

        // 3. Unread host future does not keep hostWork > 0 and does not mask a real deadlock
        run {
            val host = FakeHost(streamElement = WitType.U32)
            val abi = AsyncAbi(host)
            val futureEvaluated = AtomicInteger(0)
            val futureId = abi.onSession {
                abi.newHostFuture {
                    futureEvaluated.incrementAndGet()
                    awaitCancellation()
                }
            }
            val deadlockSpec = AsyncExportSpec("deadlock-with-unread-future", FuncType(emptyList(), emptyList(), async = true), 0) {
                abi.lowerEndFromHost(0, futureId, stream = false)
                val wset = abi.invokeTrampoline(AsyncTrampolineSpec("waitable-set-new", instance = 0), null, LongArray(0))!![0].toInt()
                abi.invokeTrampoline(AsyncTrampolineSpec("waitable-set-wait", instance = 0, options = 0), null, longArrayOf(wset.toLong(), 128L))
                LongArray(0)
            }
            val err = assertThrows<ComponentTrapException> {
                withTimeout(5_000) { abi.invokeSuspending(deadlockSpec, WitReader(ByteArray(0))) }
            }
            assertTrue("deadlock" in err.message!!, err.message)
            assertEquals(0, futureEvaluated.get())
            abi.close()
        }

        // 4. Closing session with an unread lowered AutoCloseable stream closes it without collecting
        run {
            val host = FakeHost(streamElement = WitType.U32)
            val abi = AsyncAbi(host)
            val collected = AtomicInteger(0)
            val closed = AtomicInteger(0)
            val streamId = abi.onSession {
                val chunks = flow {
                    collected.incrementAndGet()
                    emit(WitStreamChunk(1, WitWriter().apply { int(1) }.toByteArray()))
                }
                abi.newHostStream(object : kotlinx.coroutines.flow.Flow<WitStreamChunk> by chunks, AutoCloseable {
                    override fun close() {
                        closed.incrementAndGet()
                    }
                })
            }
            val leakSpec = AsyncExportSpec("keep-unread", FuncType(emptyList(), emptyList(), async = true), 0) {
                abi.lowerEndFromHost(0, streamId, stream = true)
                abi.invokeTrampoline(AsyncTrampolineSpec("task-return", instance = 0, options = 0, results = emptyList()), null, LongArray(0))
                LongArray(0)
            }
            abi.invokeSuspending(leakSpec, WitReader(ByteArray(0)))
            assertEquals(0, collected.get())
            assertEquals(0, closed.get())
            abi.close()
            assertEquals(0, collected.get())
            assertEquals(1, closed.get())
        }
    }

    @Test
    fun `stream-forward and future-forward wire End_forward with full spec checks (#310)`() = runBlocking {
        // 1. Stream rendezvous during forward with asymmetric buffer sizes & zero-length readiness
        run {
            val host = FakeHost(streamElement = WitType.U8)
            val abi = AsyncAbi(host)
            val spec = AsyncExportSpec("stream-forward-rendezvous", FuncType(emptyList(), listOf(WitType.S32), async = true), 0) {
                // Case A: rb.remain() < wb.remain() (read 2, write 4)
                val pairA = abi.invokeTrampoline(AsyncTrampolineSpec("stream-new", table = 0), null, LongArray(0))!![0]
                val rA = pairA.toInt(); val wA = (pairA ushr 32).toInt()
                val pairB = abi.invokeTrampoline(AsyncTrampolineSpec("stream-new", table = 0), null, LongArray(0))!![0]
                val rB = pairB.toInt(); val wB = (pairB ushr 32).toInt()
                host.mem.writeInt(0, 0x04030201)
                assertEquals(BLOCKED, abi.invokeTrampoline(AsyncTrampolineSpec("stream-write", table = 0, options = 0), null, longArrayOf(wA.toLong(), 0L, 4L))!![0].toInt())
                assertEquals(BLOCKED, abi.invokeTrampoline(AsyncTrampolineSpec("stream-read", table = 0, options = 0), null, longArrayOf(rB.toLong(), 16L, 2L))!![0].toInt())
                abi.invokeTrampoline(AsyncTrampolineSpec("stream-forward", table = 0), null, longArrayOf(rA.toLong(), wB.toLong()))
                assertEquals(0x0201, host.mem.readShort(16).toInt() and 0xFFFF)
                val ws = abi.invokeTrampoline(AsyncTrampolineSpec("waitable-set-new", instance = 0), null, LongArray(0))!![0].toInt()
                abi.invokeTrampoline(AsyncTrampolineSpec("waitable-join", instance = 0), null, longArrayOf(wA.toLong(), ws.toLong()))
                abi.invokeTrampoline(AsyncTrampolineSpec("waitable-join", instance = 0), null, longArrayOf(rB.toLong(), ws.toLong()))
                val ev1 = abi.invokeTrampoline(AsyncTrampolineSpec("waitable-set-poll", instance = 0, options = 0), null, longArrayOf(ws.toLong(), 32L))!![0].toInt()
                val ev2 = abi.invokeTrampoline(AsyncTrampolineSpec("waitable-set-poll", instance = 0, options = 0), null, longArrayOf(ws.toLong(), 40L))!![0].toInt()
                assertEquals(setOf(EventCode.STREAM_WRITE, EventCode.STREAM_READ), setOf(ev1, ev2))
                assertEquals(CopyResult.COMPLETED or (2 shl 4), host.mem.readInt(36))
                assertEquals(CopyResult.COMPLETED or (2 shl 4), host.mem.readInt(44))

                // Case B: zero-length read (rb.remain() == 0) + non-zero write (wb.remain() == 4) during forward
                val pairC = abi.invokeTrampoline(AsyncTrampolineSpec("stream-new", table = 0), null, LongArray(0))!![0]
                val rC = pairC.toInt(); val wC = (pairC ushr 32).toInt()
                val pairD = abi.invokeTrampoline(AsyncTrampolineSpec("stream-new", table = 0), null, LongArray(0))!![0]
                val rD = pairD.toInt(); val wD = (pairD ushr 32).toInt()
                assertEquals(BLOCKED, abi.invokeTrampoline(AsyncTrampolineSpec("stream-write", table = 0, options = 0), null, longArrayOf(wC.toLong(), 0L, 4L))!![0].toInt())
                assertEquals(BLOCKED, abi.invokeTrampoline(AsyncTrampolineSpec("stream-read", table = 0, options = 0), null, longArrayOf(rD.toLong(), 64L, 0L))!![0].toInt())
                abi.invokeTrampoline(AsyncTrampolineSpec("stream-forward", table = 0), null, longArrayOf(rC.toLong(), wD.toLong()))
                val ws2 = abi.invokeTrampoline(AsyncTrampolineSpec("waitable-set-new", instance = 0), null, LongArray(0))!![0].toInt()
                abi.invokeTrampoline(AsyncTrampolineSpec("waitable-join", instance = 0), null, longArrayOf(rD.toLong(), ws2.toLong()))
                assertEquals(EventCode.STREAM_READ, abi.invokeTrampoline(AsyncTrampolineSpec("waitable-set-poll", instance = 0, options = 0), null, longArrayOf(ws2.toLong(), 80L))!![0].toInt())
                assertEquals(CopyResult.COMPLETED, host.mem.readInt(84))
                // Now actual read completes against wC's still-pending write buffer
                val rc = abi.invokeTrampoline(AsyncTrampolineSpec("stream-read", table = 0, options = 0), null, longArrayOf(rD.toLong(), 64L, 4L))!![0].toInt()
                assertEquals(CopyResult.COMPLETED or (4 shl 4), rc)
                assertEquals(0x04030201, host.mem.readInt(64))

                // Case C: self-forward frees src then dst (LIFO reuse order)
                val pairE = abi.invokeTrampoline(AsyncTrampolineSpec("stream-new", table = 0), null, LongArray(0))!![0]
                val rE = pairE.toInt(); val wE = (pairE ushr 32).toInt()
                abi.invokeTrampoline(AsyncTrampolineSpec("stream-forward", table = 0), null, longArrayOf(rE.toLong(), wE.toLong()))
                val pairF = abi.invokeTrampoline(AsyncTrampolineSpec("stream-new", table = 0), null, LongArray(0))!![0]
                assertEquals(wE, pairF.toInt())
                assertEquals(rE, (pairF ushr 32).toInt())

                abi.invokeTrampoline(AsyncTrampolineSpec("task-return", instance = 0, options = 0, results = listOf(WitType.S32)), null, longArrayOf(42L))
                LongArray(0)
            }
            assertEquals(42, abi.invokeSuspending(spec, WitReader(ByteArray(0))).int())
            abi.close()
        }

        // 2. Future forward discards unwritten writer and transfers value across chain
        run {
            val host = FakeHost(streamElement = WitType.U8)
            val abi = AsyncAbi(host)
            val spec = AsyncExportSpec("future-forward-chain", FuncType(emptyList(), listOf(WitType.S32), async = true), 0) {
                val pairA = abi.invokeTrampoline(AsyncTrampolineSpec("future-new", table = 0), null, LongArray(0))!![0]
                val rA = pairA.toInt(); val wA = (pairA ushr 32).toInt()
                val pairB = abi.invokeTrampoline(AsyncTrampolineSpec("future-new", table = 0), null, LongArray(0))!![0]
                val rB = pairB.toInt(); val wB = (pairB ushr 32).toInt()
                val pairC = abi.invokeTrampoline(AsyncTrampolineSpec("future-new", table = 0), null, LongArray(0))!![0]
                val rC = pairC.toInt(); val wC = (pairC ushr 32).toInt()
                abi.invokeTrampoline(AsyncTrampolineSpec("future-forward", table = 0), null, longArrayOf(rA.toLong(), wB.toLong()))
                abi.invokeTrampoline(AsyncTrampolineSpec("future-forward", table = 0), null, longArrayOf(rC.toLong(), wA.toLong()))
                host.mem.writeByte(0, 0x5A)
                assertEquals(BLOCKED, abi.invokeTrampoline(AsyncTrampolineSpec("future-write", table = 0, options = 0), null, longArrayOf(wC.toLong(), 0L))!![0].toInt())
                assertEquals(CopyResult.COMPLETED, abi.invokeTrampoline(AsyncTrampolineSpec("future-read", table = 0, options = 0), null, longArrayOf(rB.toLong(), 8L))!![0].toInt())
                val v = host.mem.readByte(8).toInt() and 0xFF
                abi.invokeTrampoline(AsyncTrampolineSpec("task-return", instance = 0, options = 0, results = listOf(WitType.S32)), null, longArrayOf(v.toLong()))
                LongArray(0)
            }
            assertEquals(0x5A, abi.invokeSuspending(spec, WitReader(ByteArray(0))).int())
            abi.close()
        }

        // 3. Forwarding an unread lazy host stream into a stream with a pending read starts the producer
        run {
            val host = FakeHost(streamElement = WitType.U32)
            val abi = AsyncAbi(host)
            val collected = AtomicInteger(0)
            val hostStreamId = abi.onSession {
                abi.newHostStream(
                    flow {
                        collected.incrementAndGet()
                        emit(WitStreamChunk(1, WitWriter().apply { int(777) }.toByteArray()))
                    },
                )
            }
            val spec = AsyncExportSpec("forward-lazy-host", FuncType(emptyList(), listOf(WitType.S32), async = true), 0) {
                val rA = abi.lowerEndFromHost(0, hostStreamId, stream = true)
                val pairB = abi.invokeTrampoline(AsyncTrampolineSpec("stream-new", table = 0), null, LongArray(0))!![0]
                val rB = pairB.toInt(); val wB = (pairB ushr 32).toInt()
                assertEquals(BLOCKED, abi.invokeTrampoline(AsyncTrampolineSpec("stream-read", table = 0, options = 0), null, longArrayOf(rB.toLong(), 64L, 1L))!![0].toInt())
                assertEquals(0, collected.get())
                abi.invokeTrampoline(AsyncTrampolineSpec("stream-forward", table = 0), null, longArrayOf(rA.toLong(), wB.toLong()))
                val ws = abi.invokeTrampoline(AsyncTrampolineSpec("waitable-set-new", instance = 0), null, LongArray(0))!![0].toInt()
                abi.invokeTrampoline(AsyncTrampolineSpec("waitable-join", instance = 0), null, longArrayOf(rB.toLong(), ws.toLong()))
                assertEquals(EventCode.STREAM_READ, abi.invokeTrampoline(AsyncTrampolineSpec("waitable-set-wait", instance = 0, options = 0), null, longArrayOf(ws.toLong(), 128L))!![0].toInt())
                val v = host.mem.readInt(64)
                abi.invokeTrampoline(AsyncTrampolineSpec("task-return", instance = 0, options = 0, results = listOf(WitType.S32)), null, longArrayOf(v.toLong()))
                LongArray(0)
            }
            assertEquals(777, abi.invokeSuspending(spec, WitReader(ByteArray(0))).int())
            assertEquals(1, collected.get())
            abi.close()
        }

        // 4. Spec trap checks: may_leave, swapped args, kind mismatch, table mismatch, same index, busy, done, in waitable set, use-after-forward
        suspend fun assertForwardTraps(
            setupTables: MutableMap<Pair<Boolean, Int>, AsyncTransmitTableInfo>.() -> Unit = {},
            body: (AsyncAbi, FakeHost) -> Unit,
        ) {
            val host = FakeHost(streamElement = WitType.U8).apply { transmitTables.setupTables() }
            val abi = AsyncAbi(host)
            val spec = AsyncExportSpec("trap-check", FuncType(emptyList(), emptyList(), async = true), 0) {
                body(abi, host)
                LongArray(0)
            }
            assertThrows<ComponentTrapException> { abi.invokeSuspending(spec, WitReader(ByteArray(0))) }
            abi.close()
        }

        // may_leave == false
        assertForwardTraps { abi, host ->
            val p1 = abi.invokeTrampoline(AsyncTrampolineSpec("stream-new", table = 0), null, LongArray(0))!![0]
            val p2 = abi.invokeTrampoline(AsyncTrampolineSpec("stream-new", table = 0), null, LongArray(0))!![0]
            host.withoutLeaving {
                abi.invokeTrampoline(AsyncTrampolineSpec("stream-forward", table = 0), null, longArrayOf(p1.toInt().toLong(), (p2 ushr 32)))
            }
        }
        // swapped args (writable, readable)
        assertForwardTraps { abi, _ ->
            val p1 = abi.invokeTrampoline(AsyncTrampolineSpec("stream-new", table = 0), null, LongArray(0))!![0]
            val p2 = abi.invokeTrampoline(AsyncTrampolineSpec("stream-new", table = 0), null, LongArray(0))!![0]
            abi.invokeTrampoline(AsyncTrampolineSpec("stream-forward", table = 0), null, longArrayOf((p1 ushr 32), p2.toInt().toLong()))
        }
        // stream-forward on future handles
        assertForwardTraps { abi, _ ->
            val p1 = abi.invokeTrampoline(AsyncTrampolineSpec("future-new", table = 0), null, LongArray(0))!![0]
            val p2 = abi.invokeTrampoline(AsyncTrampolineSpec("future-new", table = 0), null, LongArray(0))!![0]
            abi.invokeTrampoline(AsyncTrampolineSpec("stream-forward", table = 0), null, longArrayOf(p1.toInt().toLong(), (p2 ushr 32)))
        }
        // table mismatch
        assertForwardTraps(
            setupTables = {
                put(true to 0, AsyncTransmitTableInfo(0, WitType.U8))
                put(true to 1, AsyncTransmitTableInfo(0, WitType.U32))
            },
        ) { abi, _ ->
            val p1 = abi.invokeTrampoline(AsyncTrampolineSpec("stream-new", table = 0), null, LongArray(0))!![0]
            val p2 = abi.invokeTrampoline(AsyncTrampolineSpec("stream-new", table = 0), null, LongArray(0))!![0]
            abi.invokeTrampoline(AsyncTrampolineSpec("stream-forward", table = 1), null, longArrayOf(p1.toInt().toLong(), (p2 ushr 32)))
        }
        // same index (rA, rA)
        assertForwardTraps { abi, _ ->
            val p1 = abi.invokeTrampoline(AsyncTrampolineSpec("stream-new", table = 0), null, LongArray(0))!![0]
            val rA = p1.toInt().toLong()
            abi.invokeTrampoline(AsyncTrampolineSpec("stream-forward", table = 0), null, longArrayOf(rA, rA))
        }
        // src copying (busy)
        assertForwardTraps { abi, _ ->
            val p1 = abi.invokeTrampoline(AsyncTrampolineSpec("stream-new", table = 0), null, LongArray(0))!![0]
            val p2 = abi.invokeTrampoline(AsyncTrampolineSpec("stream-new", table = 0), null, LongArray(0))!![0]
            abi.invokeTrampoline(AsyncTrampolineSpec("stream-read", table = 0, options = 0), null, longArrayOf(p1.toInt().toLong(), 0L, 4L))
            abi.invokeTrampoline(AsyncTrampolineSpec("stream-forward", table = 0), null, longArrayOf(p1.toInt().toLong(), (p2 ushr 32)))
        }
        // dst copying (busy)
        assertForwardTraps { abi, _ ->
            val p1 = abi.invokeTrampoline(AsyncTrampolineSpec("stream-new", table = 0), null, LongArray(0))!![0]
            val p2 = abi.invokeTrampoline(AsyncTrampolineSpec("stream-new", table = 0), null, LongArray(0))!![0]
            abi.invokeTrampoline(AsyncTrampolineSpec("stream-write", table = 0, options = 0), null, longArrayOf((p2 ushr 32), 0L, 4L))
            abi.invokeTrampoline(AsyncTrampolineSpec("stream-forward", table = 0), null, longArrayOf(p1.toInt().toLong(), (p2 ushr 32)))
        }
        // src in waitable set
        assertForwardTraps { abi, _ ->
            val p1 = abi.invokeTrampoline(AsyncTrampolineSpec("stream-new", table = 0), null, LongArray(0))!![0]
            val p2 = abi.invokeTrampoline(AsyncTrampolineSpec("stream-new", table = 0), null, LongArray(0))!![0]
            val ws = abi.invokeTrampoline(AsyncTrampolineSpec("waitable-set-new", instance = 0), null, LongArray(0))!![0]
            abi.invokeTrampoline(AsyncTrampolineSpec("waitable-join", instance = 0), null, longArrayOf(p1.toInt().toLong(), ws))
            abi.invokeTrampoline(AsyncTrampolineSpec("stream-forward", table = 0), null, longArrayOf(p1.toInt().toLong(), (p2 ushr 32)))
        }
        // dst in waitable set
        assertForwardTraps { abi, _ ->
            val p1 = abi.invokeTrampoline(AsyncTrampolineSpec("stream-new", table = 0), null, LongArray(0))!![0]
            val p2 = abi.invokeTrampoline(AsyncTrampolineSpec("stream-new", table = 0), null, LongArray(0))!![0]
            val ws = abi.invokeTrampoline(AsyncTrampolineSpec("waitable-set-new", instance = 0), null, LongArray(0))!![0]
            abi.invokeTrampoline(AsyncTrampolineSpec("waitable-join", instance = 0), null, longArrayOf((p2 ushr 32), ws))
            abi.invokeTrampoline(AsyncTrampolineSpec("stream-forward", table = 0), null, longArrayOf(p1.toInt().toLong(), (p2 ushr 32)))
        }
        // src done
        assertForwardTraps { abi, _ ->
            val p1 = abi.invokeTrampoline(AsyncTrampolineSpec("stream-new", table = 0), null, LongArray(0))!![0]
            val p2 = abi.invokeTrampoline(AsyncTrampolineSpec("stream-new", table = 0), null, LongArray(0))!![0]
            abi.invokeTrampoline(AsyncTrampolineSpec("stream-drop-writable", table = 0), null, longArrayOf(p1 ushr 32))
            abi.invokeTrampoline(AsyncTrampolineSpec("stream-read", table = 0, options = 0), null, longArrayOf(p1.toInt().toLong(), 0L, 4L))
            abi.invokeTrampoline(AsyncTrampolineSpec("stream-forward", table = 0), null, longArrayOf(p1.toInt().toLong(), (p2 ushr 32)))
        }
        // use-after-forward
        assertForwardTraps { abi, _ ->
            val p1 = abi.invokeTrampoline(AsyncTrampolineSpec("stream-new", table = 0), null, LongArray(0))!![0]
            val p2 = abi.invokeTrampoline(AsyncTrampolineSpec("stream-new", table = 0), null, LongArray(0))!![0]
            abi.invokeTrampoline(AsyncTrampolineSpec("stream-forward", table = 0), null, longArrayOf(p1.toInt().toLong(), (p2 ushr 32)))
            abi.invokeTrampoline(AsyncTrampolineSpec("stream-drop-readable", table = 0), null, longArrayOf(p1.toInt().toLong()))
        }
    }

    @Test
    fun `producer failures after reader drop, throwing AutoCloseable, un-lowered close, and pendingHostError behave safely (#308, #311)`() = runBlocking {
        // 1. Non-CancellationException (e.g. IOException) thrown after guest drops readable end must NOT poison instance
        run {
            val host = FakeHost(streamElement = WitType.U32)
            val abi = AsyncAbi(host)
            val started = CompletableDeferred<Unit>()
            val releaseRead = CompletableDeferred<Unit>()
            val streamId = abi.onSession {
                val delegate = flow<WitStreamChunk> {
                    started.complete(Unit)
                    releaseRead.await()
                    throw java.io.IOException("closed channel")
                }
                abi.newHostStream(object : kotlinx.coroutines.flow.Flow<WitStreamChunk> by delegate, AutoCloseable {
                    override fun close() {
                        releaseRead.complete(Unit)
                    }
                })
            }
            val readThenDropSpec = AsyncExportSpec("read-then-drop", FuncType(emptyList(), listOf(WitType.S32), async = true), 0) {
                val h = abi.lowerEndFromHost(0, streamId, stream = true)
                val rc = abi.invokeTrampoline(AsyncTrampolineSpec("stream-read", table = 0, options = 0), null, longArrayOf(h.toLong(), 64L, 1L))!![0].toInt()
                assertEquals(BLOCKED, rc)
                abi.invokeTrampoline(AsyncTrampolineSpec("stream-cancel-read", table = 0), null, longArrayOf(h.toLong()))
                abi.invokeTrampoline(AsyncTrampolineSpec("stream-drop-readable", table = 0), null, longArrayOf(h.toLong()))
                abi.invokeTrampoline(AsyncTrampolineSpec("task-return", instance = 0, options = 0, results = listOf(WitType.S32)), null, longArrayOf(11L))
                LongArray(0)
            }
            assertEquals(11, abi.invokeSuspending(readThenDropSpec, WitReader(ByteArray(0))).int())
            // Give producer coroutine a chance to finish throwing IOException on SessionLoop
            val pingSpec = AsyncExportSpec("ping", FuncType(emptyList(), listOf(WitType.S32), async = true), 0) {
                abi.invokeTrampoline(AsyncTrampolineSpec("task-return", instance = 0, options = 0, results = listOf(WitType.S32)), null, longArrayOf(22L))
                LongArray(0)
            }
            assertEquals(22, abi.invokeSuspending(pingSpec, WitReader(ByteArray(0))).int())
            assertNull(host.guard.poisoned, "IOException after reader dropped must not poison instance")
            abi.close()
        }

        // 2. Throwing AutoCloseable.close() must not break startHostWriter cleanup or subsequent calls
        run {
            val host = FakeHost(streamElement = WitType.U32)
            val abi = AsyncAbi(host)
            val streamId = abi.onSession {
                val delegate = flow {
                    emit(WitStreamChunk(1, WitWriter().apply { int(5) }.toByteArray()))
                }
                abi.newHostStream(object : kotlinx.coroutines.flow.Flow<WitStreamChunk> by delegate, AutoCloseable {
                    override fun close() {
                        throw IllegalStateException("close failed")
                    }
                })
            }
            val readSpec = AsyncExportSpec("read-throwing-close", FuncType(emptyList(), listOf(WitType.S32), async = true), 0) {
                val h = abi.lowerEndFromHost(0, streamId, stream = true)
                val wset = abi.invokeTrampoline(AsyncTrampolineSpec("waitable-set-new", instance = 0), null, LongArray(0))!![0].toInt()
                abi.invokeTrampoline(AsyncTrampolineSpec("waitable-join", instance = 0), null, longArrayOf(h.toLong(), wset.toLong()))
                var sum = 0
                while (true) {
                    val rc = abi.invokeTrampoline(AsyncTrampolineSpec("stream-read", table = 0, options = 0), null, longArrayOf(h.toLong(), 64L, 1L))!![0].toInt()
                    val status = if (rc == BLOCKED) {
                        abi.invokeTrampoline(AsyncTrampolineSpec("waitable-set-wait", instance = 0, options = 0), null, longArrayOf(wset.toLong(), 128L))
                        host.mem.readInt(132)
                    } else {
                        rc
                    }
                    if ((status and 0xf) == CopyResult.DROPPED) break
                    sum += host.mem.readInt(64)
                }
                abi.invokeTrampoline(AsyncTrampolineSpec("task-return", instance = 0, options = 0, results = listOf(WitType.S32)), null, longArrayOf(sum.toLong()))
                LongArray(0)
            }
            assertEquals(5, abi.invokeSuspending(readSpec, WitReader(ByteArray(0))).int())
            assertNull(host.guard.poisoned)
            abi.close()
        }

        // 3. Un-lowered AutoCloseable HostSource is closed on AsyncAbi.close()
        run {
            val host = FakeHost(streamElement = WitType.U32)
            val abi = AsyncAbi(host)
            val closed = AtomicInteger(0)
            abi.onSession {
                val delegate = flow<WitStreamChunk> {}
                abi.newHostStream(object : kotlinx.coroutines.flow.Flow<WitStreamChunk> by delegate, AutoCloseable {
                    override fun close() {
                        closed.incrementAndGet()
                    }
                })
            }
            assertEquals(0, closed.get())
            abi.close()
            assertEquals(1, closed.get(), "un-lowered AutoCloseable HostSource must be closed on AsyncAbi.close()")
        }

        // 4. pendingHostError recorded while no call/read is active is delivered on next sync export without poisoning
        run {
            val host = FakeHost(streamElement = WitType.U32)
            val abi = AsyncAbi(host)
            val badChunkReady = CompletableDeferred<Unit>()
            val badStream = abi.onSession {
                abi.newHostStream(
                    flow {
                        badChunkReady.await()
                        emit(WitStreamChunk(1, ByteArray(8))) // 4 trailing bytes -> IAE
                    },
                )
            }
            val startBgReadSpec = AsyncExportSpec("start-bg-read", FuncType(emptyList(), emptyList(), async = true), 0) {
                val h = abi.lowerEndFromHost(0, badStream, stream = true)
                val rc = abi.invokeTrampoline(AsyncTrampolineSpec("stream-read", table = 0, options = 0), null, longArrayOf(h.toLong(), 64L, 1L))!![0].toInt()
                assertEquals(BLOCKED, rc)
                // Return immediately while the stream read stays pending in background
                abi.invokeTrampoline(AsyncTrampolineSpec("task-return", instance = 0, options = 0, results = emptyList()), null, LongArray(0))
                LongArray(0)
            }
            abi.invokeSuspending(startBgReadSpec, WitReader(ByteArray(0)))
            // Trigger bad chunk while pendingCalls & hostReads are both empty
            badChunkReady.complete(Unit)
            // Wait until the coroutine runs on SessionLoop and records pendingHostError
            abi.onSession { }
            val syncExportSpec = AsyncExportSpec("sync-export", FuncType(emptyList(), listOf(WitType.S32), async = false), 0) {
                longArrayOf(99L)
            }
            assertThrows<IllegalArgumentException> {
                abi.invokeSuspending(syncExportSpec, WitReader(ByteArray(0)))
            }
            assertNull(host.guard.poisoned, "pendingHostError must not poison instance")
            // Next call succeeds cleanly
            val pingSpec = AsyncExportSpec("ping", FuncType(emptyList(), listOf(WitType.S32), async = true), 0) {
                abi.invokeTrampoline(AsyncTrampolineSpec("task-return", instance = 0, options = 0, results = listOf(WitType.S32)), null, longArrayOf(33L))
                LongArray(0)
            }
            assertEquals(33, abi.invokeSuspending(pingSpec, WitReader(ByteArray(0))).int())
            abi.close()
        }

        // 5. Mid-call IllegalArgumentException while an exclusive task holds exclusiveThread poisons to prevent deadlock
        run {
            val host = FakeHost(streamElement = WitType.U32)
            val abi = AsyncAbi(host)
            val badStream = abi.onSession {
                abi.newHostStream(flow { emit(WitStreamChunk(1, ByteArray(8))) })
            }
            val exclusiveSpec = AsyncExportSpec("exclusive-bad", FuncType(emptyList(), emptyList(), async = true), 0) {
                // Simulate an exclusive task holding inst.exclusiveThread while blocked on badStream
                abi.state(0).exclusiveThread = currentThread()
                val h = abi.lowerEndFromHost(0, badStream, stream = true)
                val rc = abi.invokeTrampoline(AsyncTrampolineSpec("stream-read", table = 0, options = 0), null, longArrayOf(h.toLong(), 64L, 1L))!![0].toInt()
                if (rc == BLOCKED) {
                    val wset = abi.invokeTrampoline(AsyncTrampolineSpec("waitable-set-new", instance = 0), null, LongArray(0))!![0].toInt()
                    abi.invokeTrampoline(AsyncTrampolineSpec("waitable-join", instance = 0), null, longArrayOf(h.toLong(), wset.toLong()))
                    abi.invokeTrampoline(AsyncTrampolineSpec("waitable-set-wait", instance = 0, options = 0), null, longArrayOf(wset.toLong(), 128L))
                }
                LongArray(0)
            }
            assertThrows<IllegalArgumentException> {
                abi.invokeSuspending(exclusiveSpec, WitReader(ByteArray(0)))
            }
            assertNotNull(host.guard.poisoned, "Unrecoverable exclusiveThread state must poison instance instead of deadlocking")
            abi.close()
        }
    }

    @Test
    fun `AsyncAbi streams transfer MapOf and handle-plus-MapOf records cleanly`() = runBlocking {
        // 1. stream<map<string, u32>> host -> guest -> host via AsyncAbi buffers
        run {
            val mapType = WitType.MapOf(WitType.Str, WitType.U32)
            var bump = 512
            val host = FakeHost(
                streamElement = mapType,
                reallocFn = { align, size ->
                    val aligned = (bump + align - 1) / align * align
                    bump = aligned + size
                    aligned
                },
            )
            val abi = AsyncAbi(host)
            val payload = WitWriter().apply {
                length(2)
                string("alpha"); int(10)
                string("beta"); int(20)
            }.toByteArray()
            val src = abi.onSession {
                abi.newHostStream(flow { emit(WitStreamChunk(1, payload)) })
            }
            val readSpec = AsyncExportSpec("read-map", FuncType(emptyList(), listOf(WitType.S32), async = true), 0) {
                val h = abi.lowerEndFromHost(0, src, stream = true)
                val rc = abi.invokeTrampoline(AsyncTrampolineSpec("stream-read", table = 0, options = 0), null, longArrayOf(h.toLong(), 64L, 1L))!![0].toInt()
                if (rc == BLOCKED) {
                    val wset = abi.invokeTrampoline(AsyncTrampolineSpec("waitable-set-new", instance = 0), null, LongArray(0))!![0].toInt()
                    abi.invokeTrampoline(AsyncTrampolineSpec("waitable-join", instance = 0), null, longArrayOf(h.toLong(), wset.toLong()))
                    abi.invokeTrampoline(AsyncTrampolineSpec("waitable-set-wait", instance = 0, options = 0), null, longArrayOf(wset.toLong(), 128L))
                }
                // Memory at 64 holds (ptr, len) for the single map element
                val count = host.mem.readInt(68)
                abi.invokeTrampoline(AsyncTrampolineSpec("task-return", instance = 0, options = 0, results = listOf(WitType.S32)), null, longArrayOf(count.toLong()))
                LongArray(0)
            }
            assertEquals(2, abi.invokeSuspending(readSpec, WitReader(ByteArray(0))).int())
            abi.close()
        }

        // 2. stream<record { m: map<string, u32>, h: own<r> }> exercises rewriteToHost & rewriteFromHost across MapOf
        run {
            val recType = WitType.Record(
                listOf(
                    "m" to WitType.MapOf(WitType.Str, WitType.U32),
                    "h" to WitType.Own(0),
                ),
            )
            var bump = 512
            val host = FakeHost(
                streamElement = recType,
                reallocFn = { align, size ->
                    val aligned = (bump + align - 1) / align * align
                    bump = aligned + size
                    aligned
                },
            )
            val abi = AsyncAbi(host)
            val wireItem = WitWriter().apply {
                length(1)
                string("k"); int(77)
                int(42) // host resource handle id
            }.toByteArray()
            val srcStarted = CompletableDeferred<Unit>()
            val releaseSrc = CompletableDeferred<Unit>()
            val src = abi.onSession {
                abi.newHostStream(
                    flow {
                        srcStarted.complete(Unit)
                        releaseSrc.await()
                        emit(WitStreamChunk(1, wireItem))
                    },
                )
            }
            val (outHandle, wrEnd) = abi.onSession {
                val pair = abi.invokeTrampoline(AsyncTrampolineSpec("stream-new", table = 0), null, LongArray(0))!![0]
                val rdEnd = (pair and 0xFFFF_FFFFL).toInt()
                val wr = (pair ushr 32).toInt()
                abi.liftEndToHost(0, rdEnd, stream = true) to wr
            }
            val relaySpec = AsyncExportSpec("relay-rec", FuncType(emptyList(), emptyList(), async = true), 0) {
                val hIn = abi.lowerEndFromHost(0, src, stream = true)
                val rc = abi.invokeTrampoline(AsyncTrampolineSpec("stream-read", table = 0, options = 0), null, longArrayOf(hIn.toLong(), 64L, 1L))!![0].toInt()
                if (rc == BLOCKED) {
                    val wset = abi.invokeTrampoline(AsyncTrampolineSpec("waitable-set-new", instance = 0), null, LongArray(0))!![0].toInt()
                    abi.invokeTrampoline(AsyncTrampolineSpec("waitable-join", instance = 0), null, longArrayOf(hIn.toLong(), wset.toLong()))
                    abi.invokeTrampoline(AsyncTrampolineSpec("waitable-set-wait", instance = 0, options = 0), null, longArrayOf(wset.toLong(), 128L))
                }
                val wc = abi.invokeTrampoline(AsyncTrampolineSpec("stream-write", table = 0, options = 0), null, longArrayOf(wrEnd.toLong(), 64L, 1L))!![0].toInt()
                assertEquals(CopyResult.COMPLETED or (1 shl 4), wc)
                abi.invokeTrampoline(AsyncTrampolineSpec("stream-drop-writable", table = 0), null, longArrayOf(wrEnd.toLong()))
                abi.invokeTrampoline(AsyncTrampolineSpec("task-return", instance = 0, options = 0, results = emptyList()), null, LongArray(0))
                LongArray(0)
            }
            var relayJob: kotlinx.coroutines.Job? = null
            var readJob: kotlinx.coroutines.Job? = null
            try {
                // Start relaySpec first so src's HostWriter keeps hostWork > 0 while the host parks on hostReadSuspending,
                // ensuring stream-write transfers directly into HostWritableBuffer without triggering deadlock detection.
                relayJob = launch {
                    abi.invokeSuspending(relaySpec, WitReader(ByteArray(0)))
                }
                withTimeout(5_000) { srcStarted.await() }
                readJob = launch {
                    val r = assertNotNull(abi.hostReadSuspending(outHandle, 4, stream = true))
                    assertEquals(1, r.length()) // 1 stream element
                    assertEquals(1, r.length()) // map length = 1
                    assertEquals("k", r.string())
                    assertEquals(77, r.int())
                    assertEquals(42, r.int())
                    assertEquals(0, r.remaining)
                    assertNull(abi.hostReadSuspending(outHandle, 4, stream = true))
                }
                withTimeout(5_000) {
                    while (!abi.hasActiveHostRead(outHandle)) {
                        yield()
                    }
                }
                releaseSrc.complete(Unit)
                withTimeout(5_000) {
                    relayJob.join()
                    readJob.join()
                }
            } finally {
                relayJob?.cancel()
                readJob?.cancel()
                releaseSrc.complete(Unit)
                abi.close()
            }
        }
    }

    @Test
    fun `unresolved task whose last thread exits does not trap and releases exclusive lock (#315)`() = runBlocking {
        // 1. Callback-mode async task exiting with CALLBACK_EXIT before task.return stays unresolved without trapping,
        //    releases exclusiveThread, and lets subsequent calls proceed cleanly.
        run {
            val host = FakeHost()
            val abi = AsyncAbi(host)
            val inst = abi.state(0)
            var resolvedValue: Int? = null
            val childTask = abi.onSession {
                abi.canonLift(
                    inst = inst,
                    ftAsync = true,
                    optsAsync = true,
                    callee = { longArrayOf(0L) }, // CALLBACK_EXIT without calling task.return
                    callback = { error("callback must not run after CALLBACK_EXIT") },
                    postReturn = null,
                    checkReturn = { _, _ -> true },
                    onStart = { LongArray(0) },
                    onResolve = { flat -> resolvedValue = flat?.firstOrNull()?.toInt() },
                )
            }
            assertEquals(Task.State.STARTED, childTask.state)
            assertNull(resolvedValue)
            assertNull(inst.exclusiveThread)
            assertNull(childTask.implicitThread?.index)

            val okSpec = AsyncExportSpec("ok", FuncType(emptyList(), listOf(WitType.S32), async = true), 0) {
                abi.invokeTrampoline(AsyncTrampolineSpec("task-return", instance = 0, options = 0, results = listOf(WitType.S32)), null, longArrayOf(42L))
                LongArray(0)
            }
            assertEquals(42, abi.invokeSuspending(okSpec, WitReader(ByteArray(0))).int())
            assertEquals(42, abi.invokeSuspending(okSpec, WitReader(ByteArray(0))).int())
            abi.close()
        }

        // 2. Stackful async task spawning a secondary thread where both exit without resolving does not trap.
        run {
            var spawnedRan = false
            var spawnedTid = -1
            var implicitTid = -1
            val table = object : AsyncTable {
                override fun newThreadStart(index: Int, closure: Long): () -> Unit = {
                    spawnedRan = true
                }
            }
            val fakeHost = FakeHost()
            val host = object : AsyncBackendHost by fakeHost {
                override fun table(tableIndex: Int): AsyncTable = table
            }
            val abi = AsyncAbi(host)
            val inst = abi.state(0)
            val threadNewSpec = AsyncTrampolineSpec("thread-new-indirect", instance = 0, table = 0)
            val stackfulTask = abi.onSession {
                abi.canonLift(
                    inst = inst,
                    ftAsync = true,
                    optsAsync = true,
                    callee = {
                        implicitTid = currentThread().index!!
                        spawnedTid = abi.invokeTrampoline(threadNewSpec, null, longArrayOf(0L, 0L))!![0].toInt()
                        abi.invokeTrampoline(AsyncTrampolineSpec("thread-resume-later", instance = 0), null, longArrayOf(spawnedTid.toLong()))
                        LongArray(0)
                    },
                    callback = null,
                    postReturn = null,
                    checkReturn = { _, _ -> true },
                    onStart = { LongArray(0) },
                    onResolve = { error("unresolved task must not resolve") },
                )
            }
            abi.onSession {
                while (abi.store.tick()) {
                    // drain spawned thread to exit
                }
            }
            assertTrue(spawnedRan)
            assertEquals(Task.State.STARTED, stackfulTask.state)
            assertNull(inst.exclusiveThread)
            assertNull(stackfulTask.implicitThread?.index)
            assertNull(inst.threads.getOrNull(implicitTid))
            assertNull(inst.threads.getOrNull(spawnedTid))
            abi.close()
        }

        // 3. Host awaiting an async export whose last thread exits without resolving deadlocks instead of trapping on exit.
        run {
            val host = FakeHost()
            val abi = AsyncAbi(host)
            val exitSpec = AsyncExportSpec("exit", FuncType(emptyList(), listOf(WitType.S32), async = true), 0) {
                LongArray(0) // stackful exit without task.return
            }
            val err = assertThrows<ComponentTrapException> {
                abi.invokeSuspending(exitSpec, WitReader(ByteArray(0)))
            }
            assertTrue(err.message.orEmpty().contains("deadlock detected"), "expected deadlock trap, got: ${err.message}")
            abi.close()
        }

        // 4. Guest-to-guest subtask whose callee exits without resolving:
        //    - non-waiting caller (async-start-call) returns cleanly and subsequent calls succeed
        //    - synchronous caller (sync-start-call) traps with "cannot block a synchronous task before returning"
        run {
            val baseHost = FakeHost()
            val coreInst = object : AsyncCoreInstance {
                override fun callRef(funcIndex: Int, args: LongArray): LongArray = when (funcIndex) {
                    1 -> LongArray(0) // adapter start
                    2 -> LongArray(0) // adapter return
                    3 -> longArrayOf(0L) // callee CALLBACK_EXIT without task.return
                    else -> error("unexpected callRef $funcIndex")
                }
            }
            val host = object : AsyncBackendHost by baseHost {
                override fun callback(callbackIndex: Int): (LongArray) -> LongArray = { error("callback must not run") }
                override fun canonOptions(optionsIndex: Int): AsyncCanonOptions = AsyncCanonOptions(
                    stringEncoding = StringEncoding.UTF8,
                    memoryIndex = 0,
                    memory = { baseHost.mem },
                    realloc = { align, size -> baseHost.reallocFn(align, size) },
                    postReturn = null,
                    callback = null,
                    async = optionsIndex == 0,
                    instance = if (optionsIndex == 0) 1 else 0,
                    cancellable = false,
                )
            }
            val abiWithCb = AsyncAbi(host)
            val prepareSpec = AsyncTrampolineSpec("prepare-call", instance = 0)
            val asyncStartSpec = AsyncTrampolineSpec("async-start-call", instance = 0, callback = 0)
            val syncStartSpec = AsyncTrampolineSpec("sync-start-call", instance = 0, callback = 0)

            val noWaitSpec = AsyncExportSpec("no-wait", FuncType(emptyList(), listOf(WitType.S32), async = false), 1) {
                abiWithCb.invokeTrampoline(prepareSpec, coreInst, longArrayOf(1L, 2L, 0L, 1L, 0L, 1L, 0L, 0L))
                val started = abiWithCb.invokeTrampoline(asyncStartSpec, coreInst, longArrayOf(3L, 0L, 0L, 1L))!![0].toInt()
                assertEquals(Subtask.State.STARTED, started and 0xF)
                longArrayOf(42L)
            }
            assertEquals(42, abiWithCb.invokeSuspending(noWaitSpec, WitReader(ByteArray(0))).int())
            assertEquals(42, abiWithCb.invokeSuspending(noWaitSpec, WitReader(ByteArray(0))).int())

            val syncWaitSpec = AsyncExportSpec("sync-wait", FuncType(emptyList(), listOf(WitType.S32), async = false), 1) {
                abiWithCb.invokeTrampoline(prepareSpec, coreInst, longArrayOf(1L, 2L, 0L, 1L, 0L, 1L, 0L, 0L))
                abiWithCb.invokeTrampoline(syncStartSpec, coreInst, longArrayOf(3L, 0L, 0L, 0L))
                LongArray(0)
            }
            val err = assertThrows<ComponentTrapException> {
                abiWithCb.invokeSuspending(syncWaitSpec, WitReader(ByteArray(0)))
            }
            assertTrue(
                err.message.orEmpty().contains("cannot block a synchronous task before returning"),
                "expected sync-block trap, got: ${err.message}",
            )
            abiWithCb.close()
        }
    }
}
