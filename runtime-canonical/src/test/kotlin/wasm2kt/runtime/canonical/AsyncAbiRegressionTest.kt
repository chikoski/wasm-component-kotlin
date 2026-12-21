@file:OptIn(InternalWasm2KtApi::class)

package wasm2kt.runtime.canonical

import kotlinx.coroutines.CompletableDeferred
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
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.test.assertEquals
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
        override fun resourceTableInfo(tableIndex: Int): AsyncResourceTableInfo = AsyncResourceTableInfo(true, 0, -1)
        override fun transmitTableInfo(tableIndex: Int, stream: Boolean): AsyncTransmitTableInfo =
            AsyncTransmitTableInfo(0, streamElement)
        override fun errorContextInstance(tableIndex: Int): Int = 0
        override fun canonOptions(optionsIndex: Int): AsyncCanonOptions = AsyncCanonOptions(
            stringEncoding = StringEncoding.UTF8,
            memoryIndex = 0,
            memory = { mem },
            realloc = { _, _ -> 256 },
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
        var sawTaskCancelledOnWait = false
        val exportType = FuncType(emptyList(), emptyList(), async = true)
        val impType = FuncType(emptyList(), emptyList(), async = true)
        val spec = AsyncExportSpec("wait-cancel", exportType, 0) {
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
            sawTaskCancelledOnWait = code == EventCode.TASK_CANCELLED
            abi.invokeTrampoline(AsyncTrampolineSpec("task-cancel", instance = 0), null, LongArray(0))
            LongArray(0)
        }
        val job = launch {
            val ignored = runCatching { abi.invokeSuspending(spec, WitReader(ByteArray(0))) }
            check(ignored.isFailure)
        }
        withTimeout(5_000) {
            entered.await()
            while (abi.state(0).handles.values().isEmpty()) yield()
        }
        job.cancel()
        withTimeout(5_000) { job.join() }
        gate.complete(Unit)
        assertTrue(sawTaskCancelledOnWait, "waitable-set.wait with options.cancellable=true must deliver TASK_CANCELLED")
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
        zeroListAbi.close()
    }
}
