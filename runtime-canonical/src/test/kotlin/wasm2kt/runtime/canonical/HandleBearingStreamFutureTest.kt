@file:OptIn(InternalWasm2KtApi::class)

package wasm2kt.runtime.canonical

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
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
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class HandleBearingStreamFutureTest {
    private class ByteArrayMemory(size: Int = 8192) : CanonicalMemory {
        val data = ByteArray(size)
        var nextAlloc = 2048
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
        fun alloc(align: Int, size: Int): Int {
            val aligned = CanonicalAbi.alignTo(nextAlloc, maxOf(align, 1))
            nextAlloc = aligned + size
            return aligned
        }
    }

    private class HostResSlot(val table: Int, val rep: Int, var lends: Int = 0)

    private class MultiTableHost(
        val resourceInfos: Map<Int, AsyncResourceTableInfo> = emptyMap(),
        val streamInfos: Map<Int, AsyncTransmitTableInfo> = emptyMap(),
        val futureInfos: Map<Int, AsyncTransmitTableInfo> = emptyMap(),
        val asyncImport: AsyncHostFunction? = null,
    ) : AsyncBackendHost {
        val mem = ByteArrayMemory()
        override val guard = ComponentGuard()
        lateinit var abi: AsyncAbi

        val hostHandles = LinkedHashMap<Int, HostResSlot>()
        val droppedHostHandles = ArrayList<Int>()
        private var nextHostHandle = 100

        override val backend: ComponentBackend = object : ComponentBackend {
            override fun resolve(functionName: String): Int = 0
            override fun invoke(function: Int, args: WitReader): WitReader = WitReader(ByteArray(0))
            override fun dropResource(handle: Int) {
                if (hostHandles.remove(handle) != null) {
                    droppedHostHandles += handle
                }
            }
            override fun close() {}
        }

        private fun sameResourceType(a: Int, b: Int): Boolean {
            if (a == b) return true
            val ra = resourceInfos[a]?.resource ?: -1
            val rb = resourceInfos[b]?.resource ?: -1
            return ra >= 0 && ra == rb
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
            private val rollbacks = ArrayList<() -> Unit>()
            override val memory: CanonicalMemory = mem
            override val encoding: StringEncoding = StringEncoding.UTF8
            override fun realloc(align: Int, size: Int): Int = mem.alloc(align, size)
            override fun lowerOwn(table: Int, id: Int): Int = resourceTable(table).insert(id, own = true)
            override fun lowerBorrow(table: Int, id: Int): Int = error("unused")
            override fun liftOwn(table: Int, handle: Int): Int = resourceTable(table).remove(handle).rep
            override fun liftBorrow(table: Int, handle: Int): Int = error("unused")
            override fun liftStream(table: Int, handle: Int): Int = abi.liftEndToHost(table, handle, stream = true)
            override fun lowerStream(table: Int, id: Int): Int = abi.lowerEndFromHost(table, id, stream = true, onRollback = rollbacks::add)
            override fun liftFuture(table: Int, handle: Int): Int = abi.liftEndToHost(table, handle, stream = false)
            override fun lowerFuture(table: Int, id: Int): Int = abi.lowerEndFromHost(table, id, stream = false, onRollback = rollbacks::add)
            override fun liftErrorContext(handle: Int): Int = abi.liftErrorContextToHost(optionsIndex, handle)
            override fun lowerErrorContext(id: Int): Int = abi.lowerErrorContextFromHost(optionsIndex, id, onRollback = rollbacks::add)
            override fun commitMoves() { rollbacks.clear() }
            override fun rollbackLowering() {
                for (rb in rollbacks.asReversed()) rb()
                rollbacks.clear()
            }
            override fun releaseLends() {}
            override fun checkBorrowsDropped() {}
        }

        override fun resourceTable(tableIndex: Int): ResourceTable {
            val inst = resourceInfos[tableIndex]?.instance ?: 0
            return ResourceTable(abi.state(inst).handles, tableIndex)
        }

        override fun resourceTableInfo(tableIndex: Int): AsyncResourceTableInfo? = resourceInfos[tableIndex]

        override fun registerHostResourceHandle(tableIndex: Int, rep: Int): Int {
            val id = nextHostHandle++
            hostHandles[id] = HostResSlot(tableIndex, rep)
            return id
        }

        override fun peekHostResourceRep(tableIndex: Int, hostHandle: Int): Int {
            val slot = hostHandles[hostHandle]
                ?: throw IllegalStateException("Resource handle $hostHandle not found or already consumed")
            check(sameResourceType(slot.table, tableIndex)) { "Resource handle $hostHandle belongs to a different resource type" }
            check(slot.lends == 0) { "Cannot move resource handle $hostHandle while it is borrowed by a call in progress" }
            return slot.rep
        }

        override fun consumeHostResourceHandle(hostHandle: Int) {
            hostHandles.remove(hostHandle)
        }

        override fun transmitTableInfo(tableIndex: Int, stream: Boolean): AsyncTransmitTableInfo {
            val map = if (stream) streamInfos else futureInfos
            return map[tableIndex] ?: error("Unknown ${if (stream) "stream" else "future"} table $tableIndex")
        }

        override fun errorContextInstance(tableIndex: Int): Int = tableIndex
        override fun canonOptions(optionsIndex: Int): AsyncCanonOptions = AsyncCanonOptions(
            stringEncoding = StringEncoding.UTF8,
            memoryIndex = 0,
            memory = { mem },
            realloc = { align, size -> mem.alloc(align, size) },
            postReturn = null,
            callback = null,
            async = true,
            instance = optionsIndex,
        )

        override fun memory(memoryIndex: Int): CanonicalMemory = mem
        override fun callback(callbackIndex: Int): (LongArray) -> LongArray = { LongArray(0) }
        override fun postReturn(postReturnIndex: Int): (LongArray) -> Unit = {}
        override fun table(tableIndex: Int): AsyncTable? = null
        override fun importDispatchKey(importIndex: Int): String = "test#imp"
        override fun hostImport(importIndex: Int): HostFunction = HostFunction { _, _ -> }
        override fun asyncHostImport(importIndex: Int): AsyncHostFunction? = asyncImport
    }

    private fun AsyncAbi.waitOn(inst: Int, options: Int, waitable: Int): Int {
        val wset = invokeTrampoline(AsyncTrampolineSpec("waitable-set-new", instance = inst), null, LongArray(0))!![0].toInt()
        invokeTrampoline(AsyncTrampolineSpec("waitable-join", instance = inst), null, longArrayOf(waitable.toLong(), wset.toLong()))
        val code = invokeTrampoline(AsyncTrampolineSpec("waitable-set-wait", instance = inst, options = options), null, longArrayOf(wset.toLong(), 0L))!![0].toInt()
        invokeTrampoline(AsyncTrampolineSpec("waitable-join", instance = inst), null, longArrayOf(waitable.toLong(), 0L))
        invokeTrampoline(AsyncTrampolineSpec("waitable-set-drop", instance = inst), null, longArrayOf(wset.toLong()))
        return code
    }

    private fun AsyncAbi.readSync(table: Int, options: Int, inst: Int, handle: Int, ptr: Int, len: Int, stream: Boolean) {
        val kind = if (stream) "stream-read" else "future-read"
        val args = if (stream) longArrayOf(handle.toLong(), ptr.toLong(), len.toLong()) else longArrayOf(handle.toLong(), ptr.toLong())
        val rc = invokeTrampoline(AsyncTrampolineSpec(kind, table = table, options = options), null, args)!![0].toInt()
        if (rc == BLOCKED) waitOn(inst, options, handle)
    }

    private fun AsyncAbi.writeSync(table: Int, options: Int, inst: Int, handle: Int, ptr: Int, len: Int, stream: Boolean) {
        val kind = if (stream) "stream-write" else "future-write"
        val args = if (stream) longArrayOf(handle.toLong(), ptr.toLong(), len.toLong()) else longArrayOf(handle.toLong(), ptr.toLong())
        val rc = invokeTrampoline(AsyncTrampolineSpec(kind, table = table, options = options), null, args)!![0].toInt()
        if (rc == BLOCKED) waitOn(inst, options, handle)
    }

    @Test
    fun `lowerEndFromHost compares element types structurally and by resource identity across tables`() = runBlocking {
        val host = MultiTableHost(
            resourceInfos = mapOf(
                0 to AsyncResourceTableInfo(imported = false, instance = 0, definedInInstance = 0, resource = 5),
                1 to AsyncResourceTableInfo(imported = false, instance = 1, definedInInstance = 0, resource = 5),
                2 to AsyncResourceTableInfo(imported = false, instance = 1, definedInInstance = 1, resource = 6),
                3 to AsyncResourceTableInfo(imported = false, instance = 1, definedInInstance = -1, resource = -1),
            ),
            streamInfos = mapOf(
                // stream<u8> in instance 0 vs instance 1
                10 to AsyncTransmitTableInfo(instance = 0, element = WitType.U8),
                11 to AsyncTransmitTableInfo(instance = 1, element = WitType.U8),
                // stream<stream<u8>> in instance 0 vs instance 1
                20 to AsyncTransmitTableInfo(instance = 0, element = WitType.Stream(10)),
                21 to AsyncTransmitTableInfo(instance = 1, element = WitType.Stream(11)),
                // stream<own<R>> in instance 0 (table 0, res=5) vs instance 1 (table 1, res=5) vs other res (table 2, res=6) vs abstract (table 3, res=-1)
                30 to AsyncTransmitTableInfo(instance = 0, element = WitType.Own(0)),
                31 to AsyncTransmitTableInfo(instance = 1, element = WitType.Own(1)),
                32 to AsyncTransmitTableInfo(instance = 1, element = WitType.Own(2)),
                33 to AsyncTransmitTableInfo(instance = 1, element = WitType.Own(3)),
            ),
            futureInfos = mapOf(
                40 to AsyncTransmitTableInfo(instance = 0, element = WitType.Record(listOf("r" to WitType.Own(0), "s" to WitType.Stream(10)))),
                41 to AsyncTransmitTableInfo(instance = 1, element = WitType.Record(listOf("r" to WitType.Own(1), "s" to WitType.Stream(11)))),
                42 to AsyncTransmitTableInfo(instance = 1, element = WitType.Record(listOf("r" to WitType.Own(2), "s" to WitType.Stream(11)))),
            ),
        )
        val abi = AsyncAbi(host)
        host.abi = abi

        abi.onSession {
            // 1. stream<stream<u8>> table 20 -> table 21 succeeds
            val packed1 = abi.invokeTrampoline(AsyncTrampolineSpec("stream-new", table = 20), null, LongArray(0))!![0]
            val r1 = packed1.toInt()
            val hostId1 = abi.liftEndToHost(20, r1, stream = true)
            val lowered1 = abi.lowerEndFromHost(21, hostId1, stream = true)
            assertTrue(abi.state(1).handles.get(lowered1) is End)

            // 2. stream<own<R>> table 30 (res=5) -> table 31 (res=5) succeeds
            val packed2 = abi.invokeTrampoline(AsyncTrampolineSpec("stream-new", table = 30), null, LongArray(0))!![0]
            val hostId2 = abi.liftEndToHost(30, packed2.toInt(), stream = true)
            val lowered2 = abi.lowerEndFromHost(31, hostId2, stream = true)
            assertTrue(abi.state(1).handles.get(lowered2) is End)

            // 3. stream<own<R>> table 30 (res=5) -> table 32 (res=6) fails, and host handle stays intact
            val packed3 = abi.invokeTrampoline(AsyncTrampolineSpec("stream-new", table = 30), null, LongArray(0))!![0]
            val hostId3 = abi.liftEndToHost(30, packed3.toInt(), stream = true)
            assertThrows<IllegalArgumentException> { abi.lowerEndFromHost(32, hostId3, stream = true) }
            // Abstract table (-1) must not match concrete table
            assertThrows<IllegalArgumentException> { abi.lowerEndFromHost(33, hostId3, stream = true) }
            // Still valid to lower into matching table 31
            assertTrue(abi.state(1).handles.get(abi.lowerEndFromHost(31, hostId3, stream = true)) is End)

            // 4. future<record { r: own<R>, s: stream<u8> }> table 40 -> table 41 succeeds, table 42 fails
            val packed4 = abi.invokeTrampoline(AsyncTrampolineSpec("future-new", table = 40), null, LongArray(0))!![0]
            val hostId4 = abi.liftEndToHost(40, packed4.toInt(), stream = false)
            assertThrows<IllegalArgumentException> { abi.lowerEndFromHost(42, hostId4, stream = false) }
            assertTrue(abi.state(1).handles.get(abi.lowerEndFromHost(41, hostId4, stream = false)) is End)
        }
        abi.close()
    }

    @Test
    fun `stream and future of guest-defined and host-defined own resources roundtrip across host boundary`() = runBlocking {
        val resultOwnHost = WitType.Variant(WitType.VariantKind.RESULT, listOf("ok" to WitType.Own(1), "err" to WitType.U32))
        val host = MultiTableHost(
            resourceInfos = mapOf(
                0 to AsyncResourceTableInfo(imported = false, instance = 0, definedInInstance = 0, resource = 0),
                1 to AsyncResourceTableInfo(imported = true, instance = 0, definedInInstance = -1, resource = 1),
            ),
            streamInfos = mapOf(
                0 to AsyncTransmitTableInfo(instance = 0, element = WitType.Own(0)), // stream<own<GuestRes>>
                1 to AsyncTransmitTableInfo(instance = 0, element = WitType.Own(1)), // stream<own<HostRes>>
            ),
            futureInfos = mapOf(
                0 to AsyncTransmitTableInfo(instance = 0, element = resultOwnHost), // future<result<own<HostRes>, u32>>
            ),
        )
        val abi = AsyncAbi(host)
        host.abi = abi

        // 1. Guest writes two guest-defined resources (reps 11, 22) to stream<own<GuestRes>>; host reads host handles.
        val produceGuest = AsyncExportSpec("produce-guest", FuncType(emptyList(), listOf(WitType.Stream(0)), async = true), 0) {
            val packed = abi.invokeTrampoline(AsyncTrampolineSpec("stream-new", table = 0), null, LongArray(0))!![0]
            val r = packed.toInt()
            val w = (packed ushr 32).toInt()
            abi.invokeTrampoline(AsyncTrampolineSpec("task-return", instance = 0, options = 0, results = listOf(WitType.Stream(0))), null, longArrayOf(r.toLong()))
            val g1 = host.resourceTable(0).insert(11, own = true)
            val g2 = host.resourceTable(0).insert(22, own = true)
            host.mem.writeInt(64, g1)
            host.mem.writeInt(68, g2)
            abi.writeSync(table = 0, options = 0, inst = 0, handle = w, ptr = 64, len = 2, stream = true)
            abi.invokeTrampoline(AsyncTrampolineSpec("stream-drop-writable", table = 0), null, longArrayOf(w.toLong()))
            LongArray(0)
        }
        val streamId = abi.invokeSuspending(produceGuest, WitReader(ByteArray(0))).int()
        val reader = abi.hostReadSuspending(streamId, 8, stream = true)!!
        assertEquals(2, reader.length())
        val h1 = reader.int()
        val h2 = reader.int()
        reader.requireEnd()
        assertNull(abi.hostReadSuspending(streamId, 8, stream = true))
        assertEquals(11, host.hostHandles[h1]?.rep)
        assertEquals(22, host.hostHandles[h2]?.rep)

        // 2. Host passes [h1, h2] back via newStream; guest reads them and sums their reps.
        val hostStream = abi.onSession {
            abi.newHostStream(WitWriter().apply { int(h1); int(h2) }.toByteArray(), 2)
        }
        val consumeGuest = AsyncExportSpec("consume-guest", FuncType(listOf("s" to WitType.Stream(0)), listOf(WitType.U32), async = true), 0) { args ->
            val s = args[0].toInt()
            abi.readSync(table = 0, options = 0, inst = 0, handle = s, ptr = 128, len = 2, stream = true)
            val gh1 = host.mem.readInt(128)
            val gh2 = host.mem.readInt(132)
            val sum = host.resourceTable(0).remove(gh1).rep + host.resourceTable(0).remove(gh2).rep
            abi.invokeTrampoline(AsyncTrampolineSpec("stream-drop-readable", table = 0), null, longArrayOf(s.toLong()))
            abi.invokeTrampoline(AsyncTrampolineSpec("task-return", instance = 0, options = 0, results = listOf(WitType.U32)), null, longArrayOf(sum.toLong()))
            LongArray(0)
        }
        assertEquals(33, abi.invokeSuspending(consumeGuest, WitWriter().apply { int(hostStream) }.toReader()).int())
        assertFalse(h1 in host.hostHandles)
        assertFalse(h2 in host.hostHandles)

        // 3. Host passes future<result<own<HostRes>, u32>> (Ok(rep=77)) -> guest lifts rep and returns it in future<result<own<HostRes>, u32>>.
        val hostFut = abi.onSession {
            abi.newHostFuture(WitWriter().apply { byte(0); int(77) }.toByteArray())
        }
        val echoHostFut = AsyncExportSpec("echo-host-fut", FuncType(listOf("f" to WitType.Future(0)), listOf(WitType.Future(0)), async = true), 0) { args ->
            val inF = args[0].toInt()
            val packed = abi.invokeTrampoline(AsyncTrampolineSpec("future-new", table = 0), null, LongArray(0))!![0]
            val outR = packed.toInt()
            val outW = (packed ushr 32).toInt()
            abi.invokeTrampoline(AsyncTrampolineSpec("task-return", instance = 0, options = 0, results = listOf(WitType.Future(0))), null, longArrayOf(outR.toLong()))
            abi.readSync(table = 0, options = 0, inst = 0, handle = inF, ptr = 256, len = 1, stream = false)
            assertEquals(0, host.mem.readByte(256).toInt())
            val guestH = host.mem.readInt(260)
            assertEquals(77, host.resourceTable(1).rep(guestH))
            abi.invokeTrampoline(AsyncTrampolineSpec("future-drop-readable", table = 0), null, longArrayOf(inF.toLong()))
            // Write same handle out
            host.mem.writeByte(280, 0)
            host.mem.writeInt(284, guestH)
            abi.writeSync(table = 0, options = 0, inst = 0, handle = outW, ptr = 280, len = 1, stream = false)
            abi.invokeTrampoline(AsyncTrampolineSpec("future-drop-writable", table = 0), null, longArrayOf(outW.toLong()))
            LongArray(0)
        }
        val outFutId = abi.invokeSuspending(echoHostFut, WitWriter().apply { int(hostFut) }.toReader()).int()
        val futReader = abi.hostReadSuspending(outFutId, 1, stream = false)!!
        assertEquals(0, futReader.byte().toInt())
        assertEquals(77, futReader.int())
        futReader.requireEnd()
        abi.close()
    }

    @Test
    fun `nested stream of streams, future of streams, stream of futures, future of futures, and error-context work in both directions`() = runBlocking {
        val host = MultiTableHost(
            streamInfos = mapOf(
                0 to AsyncTransmitTableInfo(instance = 0, element = WitType.U8), // stream<u8>
                1 to AsyncTransmitTableInfo(instance = 0, element = WitType.Stream(0)), // stream<stream<u8>>
                2 to AsyncTransmitTableInfo(instance = 0, element = WitType.Future(0)), // stream<future<u32>>
                3 to AsyncTransmitTableInfo(instance = 0, element = WitType.ErrorContext), // stream<error-context>
            ),
            futureInfos = mapOf(
                0 to AsyncTransmitTableInfo(instance = 0, element = WitType.U32), // future<u32>
                1 to AsyncTransmitTableInfo(instance = 0, element = WitType.Stream(0)), // future<stream<u8>>
                2 to AsyncTransmitTableInfo(instance = 0, element = WitType.Future(0)), // future<future<u32>>
                3 to AsyncTransmitTableInfo(instance = 0, element = WitType.ErrorContext), // future<error-context>
            ),
        )
        val abi = AsyncAbi(host)
        host.abi = abi

        // 1. Host -> Guest stream<stream<u8>> with 2 inner streams in one chunk (read 1 by 1 so pumpHostWriters dynamically adds inner HostWriter!)
        val inner1 = abi.onSession { abi.newHostStream("ab".encodeToByteArray(), 2) }
        val inner2 = abi.onSession { abi.newHostStream("cde".encodeToByteArray(), 3) }
        val outerStream = abi.onSession {
            abi.newHostStream(WitWriter().apply { int(inner1); int(inner2) }.toByteArray(), 2)
        }
        val sumNestedBytes = AsyncExportSpec("sum-nested", FuncType(listOf("s" to WitType.Stream(1)), listOf(WitType.U32), async = true), 0) { args ->
            val outer = args[0].toInt()
            var total = 0
            repeat(2) {
                abi.readSync(table = 1, options = 0, inst = 0, handle = outer, ptr = 64, len = 1, stream = true)
                val inner = host.mem.readInt(64)
                val bufPtr = 128
                while (true) {
                    val rc = abi.invokeTrampoline(AsyncTrampolineSpec("stream-read", table = 0, options = 0), null, longArrayOf(inner.toLong(), bufPtr.toLong(), 8L))!![0].toInt()
                    val codeAndCount = if (rc == BLOCKED) {
                        val wset = abi.invokeTrampoline(AsyncTrampolineSpec("waitable-set-new", instance = 0), null, LongArray(0))!![0].toInt()
                        abi.invokeTrampoline(AsyncTrampolineSpec("waitable-join", instance = 0), null, longArrayOf(inner.toLong(), wset.toLong()))
                        abi.invokeTrampoline(AsyncTrampolineSpec("waitable-set-wait", instance = 0, options = 0), null, longArrayOf(wset.toLong(), 0L))
                        val p2 = host.mem.readInt(4)
                        abi.invokeTrampoline(AsyncTrampolineSpec("waitable-join", instance = 0), null, longArrayOf(inner.toLong(), 0L))
                        abi.invokeTrampoline(AsyncTrampolineSpec("waitable-set-drop", instance = 0), null, longArrayOf(wset.toLong()))
                        p2
                    } else rc
                    val count = codeAndCount ushr 4
                    for (k in 0 until count) total += host.mem.readByte(bufPtr + k).toInt() and 0xFF
                    if ((codeAndCount and 0xF) == CopyResult.DROPPED) break
                }
                abi.invokeTrampoline(AsyncTrampolineSpec("stream-drop-readable", table = 0), null, longArrayOf(inner.toLong()))
            }
            abi.invokeTrampoline(AsyncTrampolineSpec("stream-drop-readable", table = 1), null, longArrayOf(outer.toLong()))
            abi.invokeTrampoline(AsyncTrampolineSpec("task-return", instance = 0, options = 0, results = listOf(WitType.U32)), null, longArrayOf(total.toLong()))
            LongArray(0)
        }
        val expectedSum = "abcde".encodeToByteArray().sumOf { it.toInt() and 0xFF }
        assertEquals(expectedSum, abi.invokeSuspending(sumNestedBytes, WitWriter().apply { int(outerStream) }.toReader()).int())

        // 2. Guest -> Host future<future<u32>>
        val produceNestedFut = AsyncExportSpec("produce-nested-fut", FuncType(emptyList(), listOf(WitType.Future(2)), async = true), 0) {
            val outerPacked = abi.invokeTrampoline(AsyncTrampolineSpec("future-new", table = 2), null, LongArray(0))!![0]
            val outerR = outerPacked.toInt()
            val outerW = (outerPacked ushr 32).toInt()
            abi.invokeTrampoline(AsyncTrampolineSpec("task-return", instance = 0, options = 0, results = listOf(WitType.Future(2))), null, longArrayOf(outerR.toLong()))
            val innerPacked = abi.invokeTrampoline(AsyncTrampolineSpec("future-new", table = 0), null, LongArray(0))!![0]
            val innerR = innerPacked.toInt()
            val innerW = (innerPacked ushr 32).toInt()
            host.mem.writeInt(200, innerR)
            abi.writeSync(table = 2, options = 0, inst = 0, handle = outerW, ptr = 200, len = 1, stream = false)
            abi.invokeTrampoline(AsyncTrampolineSpec("future-drop-writable", table = 2), null, longArrayOf(outerW.toLong()))
            host.mem.writeInt(204, 1234)
            abi.writeSync(table = 0, options = 0, inst = 0, handle = innerW, ptr = 204, len = 1, stream = false)
            abi.invokeTrampoline(AsyncTrampolineSpec("future-drop-writable", table = 0), null, longArrayOf(innerW.toLong()))
            LongArray(0)
        }
        val outerFutId = abi.invokeSuspending(produceNestedFut, WitReader(ByteArray(0))).int()
        val innerFutId = abi.hostReadSuspending(outerFutId, 1, stream = false)!!.int()
        assertEquals(1234, abi.hostReadSuspending(innerFutId, 1, stream = false)!!.int())

        // 3. Guest -> Host stream<error-context> -> Host -> Guest future<error-context> -> debug-message roundtrip
        val produceEcStream = AsyncExportSpec("produce-ec", FuncType(emptyList(), listOf(WitType.Stream(3)), async = true), 0) {
            val packed = abi.invokeTrampoline(AsyncTrampolineSpec("stream-new", table = 3), null, LongArray(0))!![0]
            val r = packed.toInt()
            val w = (packed ushr 32).toInt()
            abi.invokeTrampoline(AsyncTrampolineSpec("task-return", instance = 0, options = 0, results = listOf(WitType.Stream(3))), null, longArrayOf(r.toLong()))
            val msgBytes = "boom-309".encodeToByteArray()
            host.mem.writeBytes(300, msgBytes, 0, msgBytes.size)
            val ecH = abi.invokeTrampoline(AsyncTrampolineSpec("error-context-new", instance = 0, options = 0), null, longArrayOf(300L, msgBytes.size.toLong()))!![0].toInt()
            host.mem.writeInt(320, ecH)
            abi.writeSync(table = 3, options = 0, inst = 0, handle = w, ptr = 320, len = 1, stream = true)
            abi.invokeTrampoline(AsyncTrampolineSpec("stream-drop-writable", table = 3), null, longArrayOf(w.toLong()))
            abi.invokeTrampoline(AsyncTrampolineSpec("error-context-drop", instance = 0), null, longArrayOf(ecH.toLong()))
            LongArray(0)
        }
        val ecStreamId = abi.invokeSuspending(produceEcStream, WitReader(ByteArray(0))).int()
        val ecChunk = abi.hostReadSuspending(ecStreamId, 4, stream = true)!!
        assertEquals(1, ecChunk.length())
        val hostEcId = ecChunk.int()
        assertNull(abi.hostReadSuspending(ecStreamId, 4, stream = true))

        val ecFuture = abi.onSession { abi.newHostFuture(WitWriter().apply { int(hostEcId) }.toByteArray()) }
        val readEcMessage = AsyncExportSpec("read-ec", FuncType(listOf("f" to WitType.Future(3)), listOf(WitType.Str), async = true), 0) { args ->
            val f = args[0].toInt()
            abi.readSync(table = 3, options = 0, inst = 0, handle = f, ptr = 340, len = 1, stream = false)
            val ecH = host.mem.readInt(340)
            abi.invokeTrampoline(AsyncTrampolineSpec("future-drop-readable", table = 3), null, longArrayOf(f.toLong()))
            abi.invokeTrampoline(AsyncTrampolineSpec("error-context-debug-message", instance = 0, options = 0), null, longArrayOf(ecH.toLong(), 360L))
            val strPtr = host.mem.readInt(360)
            val strLen = host.mem.readInt(364)
            abi.invokeTrampoline(AsyncTrampolineSpec("error-context-drop", instance = 0), null, longArrayOf(ecH.toLong()))
            abi.invokeTrampoline(AsyncTrampolineSpec("task-return", instance = 0, options = 0, results = listOf(WitType.Str)), null, longArrayOf(strPtr.toLong(), strLen.toLong()))
            LongArray(0)
        }
        assertEquals("boom-309", abi.invokeSuspending(readEcMessage, WitWriter().apply { int(ecFuture) }.toReader()).string())

        // 4. Host -> Host passthrough (HostReadableBuffer -> HostWritableBuffer) of stream<future<u32>>
        val hostInnerFut = abi.onSession { abi.newHostFuture(WitWriter().apply { int(888) }.toByteArray()) }
        val hostOuter = abi.onSession { abi.newHostStream(WitWriter().apply { int(hostInnerFut) }.toByteArray(), 1) }
        val identitySpec = AsyncExportSpec("id-sf", FuncType(listOf("s" to WitType.Stream(2)), listOf(WitType.Stream(2)), async = true), 0) { args ->
            abi.invokeTrampoline(AsyncTrampolineSpec("task-return", instance = 0, options = 0, results = listOf(WitType.Stream(2))), null, longArrayOf(args[0]))
            LongArray(0)
        }
        val returnedOuter = abi.invokeSuspending(identitySpec, WitWriter().apply { int(hostOuter) }.toReader()).int()
        val returnedChunk = abi.hostReadSuspending(returnedOuter, 4, stream = true)!!
        assertEquals(1, returnedChunk.length())
        val returnedInnerFut = returnedChunk.int()
        assertEquals(888, abi.hostReadSuspending(returnedInnerFut, 1, stream = false)!!.int())
        assertNull(abi.hostReadSuspending(returnedOuter, 4, stream = true))
        abi.close()
    }

    @Test
    fun `HostReadableBuffer rejects duplicate move, borrow types, and rolls back partial chunk failures`() = runBlocking {
        // 1. Borrow inside stream/future is rejected on both host write and host read
        val borrowHost = MultiTableHost(
            resourceInfos = mapOf(0 to AsyncResourceTableInfo(imported = false, instance = 0, definedInInstance = 0, resource = 0)),
            streamInfos = mapOf(0 to AsyncTransmitTableInfo(instance = 0, element = WitType.Borrow(0))),
        )
        val borrowAbi = AsyncAbi(borrowHost)
        borrowHost.abi = borrowAbi
        val s = borrowAbi.onSession { borrowAbi.newHostStream(WitWriter().apply { int(1) }.toByteArray(), 1) }
        assertThrows<IllegalArgumentException> {
            borrowAbi.onSession { borrowAbi.lowerEndFromHost(0, s, stream = true) }
        }
        val packedBorrow = borrowAbi.onSession {
            borrowAbi.invokeTrampoline(AsyncTrampolineSpec("stream-new", table = 0), null, LongArray(0))!![0]
        }
        val borrowHostId = borrowAbi.onSession { borrowAbi.liftEndToHost(0, packedBorrow.toInt(), stream = true) }
        assertThrows<IllegalArgumentException> {
            borrowAbi.hostReadSuspending(borrowHostId, 1, stream = true)
        }
        borrowAbi.close()

        // 2. Partial chunk failure rolls back earlier nested stream and preserves guest resource handle
        val recType = WitType.Record(listOf("r" to WitType.Own(0), "s" to WitType.Stream(0)))
        val host = MultiTableHost(
            resourceInfos = mapOf(0 to AsyncResourceTableInfo(imported = false, instance = 0, definedInInstance = 0, resource = 0)),
            streamInfos = mapOf(
                0 to AsyncTransmitTableInfo(instance = 0, element = WitType.U8),
                1 to AsyncTransmitTableInfo(instance = 0, element = recType),
            ),
        )
        val abi = AsyncAbi(host)
        host.abi = abi

        val h1 = host.registerHostResourceHandle(0, 55)
        var innerCollected = false
        val innerStream = abi.onSession {
            abi.newHostStream(
                flow {
                    innerCollected = true
                    emit(WitStreamChunk(1, byteArrayOf(1)))
                },
            )
        }
        // Element 0 is valid (h1, innerStream); element 1 reuses h1 (duplicate move!)
        val badChunk = WitWriter().apply {
            int(h1); int(innerStream)
            int(h1); int(99999)
        }.toByteArray()
        val outer = abi.onSession { abi.newHostStream(badChunk, 2) }
        val readTwo = AsyncExportSpec("read-two", FuncType(listOf("s" to WitType.Stream(1)), emptyList(), async = true), 0) { args ->
            abi.readSync(table = 1, options = 0, inst = 0, handle = args[0].toInt(), ptr = 64, len = 2, stream = true)
            abi.invokeTrampoline(AsyncTrampolineSpec("task-return", instance = 0, options = 0, results = emptyList()), null, LongArray(0))
            LongArray(0)
        }
        val dupErr = assertThrows<IllegalStateException> {
            abi.invokeSuspending(readTwo, WitWriter().apply { int(outer) }.toReader())
        }
        assertFalse(dupErr is ComponentTrapException, "Host duplicate-move error must not trap/poison: $dupErr")
        assertNull(host.guard.poisoned)
        // h1 must NOT have been consumed because the chunk read rolled back
        assertTrue(h1 in host.hostHandles)
        assertFalse(innerCollected)
        abi.close()

        // 3. Borrowed guest resource handle cannot be moved in a stream (non-poisoning host error)
        val lentHost = MultiTableHost(
            resourceInfos = mapOf(0 to AsyncResourceTableInfo(imported = false, instance = 0, definedInInstance = 0, resource = 0)),
            streamInfos = mapOf(0 to AsyncTransmitTableInfo(instance = 0, element = WitType.Own(0))),
        )
        val lentAbi = AsyncAbi(lentHost)
        lentHost.abi = lentAbi
        val lentHandle = lentHost.registerHostResourceHandle(0, 99)
        lentHost.hostHandles[lentHandle]!!.lends = 1
        val lentStream = lentAbi.onSession { lentAbi.newHostStream(WitWriter().apply { int(lentHandle) }.toByteArray(), 1) }
        val readOne = AsyncExportSpec("read-one", FuncType(listOf("s" to WitType.Stream(0)), emptyList(), async = true), 0) { args ->
            lentAbi.readSync(table = 0, options = 0, inst = 0, handle = args[0].toInt(), ptr = 64, len = 1, stream = true)
            lentAbi.invokeTrampoline(AsyncTrampolineSpec("task-return", instance = 0, options = 0, results = emptyList()), null, LongArray(0))
            LongArray(0)
        }
        val lentErr = assertThrows<IllegalStateException> {
            lentAbi.invokeSuspending(readOne, WitWriter().apply { int(lentStream) }.toReader())
        }
        assertFalse(lentErr is ComponentTrapException, "Host lent-resource error must not trap/poison: $lentErr")
        assertNull(lentHost.guard.poisoned)
        assertTrue(lentHandle in lentHost.hostHandles)
        lentAbi.close()
    }

    @Test
    fun `cancelled host read releases guest resources and nested ends without leaking`() = runBlocking {
        val gate = CompletableDeferred<Unit>()
        val recType = WitType.Record(listOf("r" to WitType.Own(0), "s" to WitType.Stream(0)))
        val host = MultiTableHost(
            resourceInfos = mapOf(0 to AsyncResourceTableInfo(imported = false, instance = 0, definedInInstance = 0, resource = 0)),
            streamInfos = mapOf(
                0 to AsyncTransmitTableInfo(instance = 0, element = WitType.U8),
                1 to AsyncTransmitTableInfo(instance = 0, element = recType),
            ),
            asyncImport = AsyncHostFunction { _, _ -> gate.await() },
        )
        val abi = AsyncAbi(host)
        host.abi = abi

        // Keep an active async host import parked on `gate` so `hostWork > 0` while the host parks on
        // `hostReadSuspending` (otherwise drain() legitimately detects a deadlock when no task can write).
        val parked = CompletableDeferred<Unit>()
        val impType = FuncType(emptyList(), emptyList(), async = true)
        val keepAlive = AsyncExportSpec("keep-alive", FuncType(emptyList(), emptyList(), async = true), 0) {
            val wset = abi.invokeTrampoline(AsyncTrampolineSpec("waitable-set-new", instance = 0), null, LongArray(0))!![0].toInt()
            val started = abi.callHostAsync(0, impType, 0, LongArray(0))
            val subtask = (started[0] ushr 4).toInt()
            abi.invokeTrampoline(AsyncTrampolineSpec("waitable-join", instance = 0), null, longArrayOf(subtask.toLong(), wset.toLong()))
            parked.complete(Unit)
            abi.invokeTrampoline(AsyncTrampolineSpec("waitable-set-wait", instance = 0, options = 0), null, longArrayOf(wset.toLong(), 256L))
            abi.invokeTrampoline(AsyncTrampolineSpec("subtask-drop", instance = 0), null, longArrayOf(subtask.toLong()))
            abi.invokeTrampoline(AsyncTrampolineSpec("waitable-set-drop", instance = 0), null, longArrayOf(wset.toLong()))
            abi.invokeTrampoline(AsyncTrampolineSpec("task-return", instance = 0, options = 0, results = emptyList()), null, LongArray(0))
            LongArray(0)
        }
        val keepAliveJob = launch { abi.invokeSuspending(keepAlive, WitReader(ByteArray(0))) }
        parked.await()

        // Create outer stream<record { r: own<R>, s: stream<u8> }> and lift its readable end to the host.
        val packedOuter = abi.onSession {
            abi.invokeTrampoline(AsyncTrampolineSpec("stream-new", table = 1), null, LongArray(0))!![0]
        }
        val outerWrite = (packedOuter ushr 32).toInt()
        val outerHostId = abi.onSession { abi.liftEndToHost(1, packedOuter.toInt(), stream = true) }

        // Start a host read that parks waiting for the guest to write.
        val readJob = launch { abi.hostReadSuspending(outerHostId, 1, stream = true) }
        while (!abi.hasActiveHostRead(outerHostId)) {
            kotlinx.coroutines.yield()
        }

        // Cancel the host read, and before its posted invokeOnCancellation runs, have the guest write one
        // record containing a guest resource and a nested stream<u8> so cancellation cleanup discards it.
        var nestedWrite = -1
        abi.onSession {
            readJob.cancel()
            val guestRes = host.resourceTable(0).insert(777, own = true)
            val packedInner = abi.invokeTrampoline(AsyncTrampolineSpec("stream-new", table = 0), null, LongArray(0))!![0]
            val innerRead = packedInner.toInt()
            nestedWrite = (packedInner ushr 32).toInt()
            host.mem.writeInt(128, guestRes)
            host.mem.writeInt(132, innerRead)
            val res = abi.invokeTrampoline(
                AsyncTrampolineSpec("stream-write", table = 1, options = 1),
                null,
                longArrayOf(outerWrite.toLong(), 128L, 1L),
            )!![0].toInt()
            assertEquals(CopyResult.COMPLETED or (1 shl 4), res)
        }
        readJob.join()
        // Barrier on the session loop so posted invokeOnCancellation cleanup has completed.
        abi.onSession {}

        // The guest resource handle created during copy must have been dropped via backend.dropResource,
        // leaving hostHandles empty, and the nested stream's readable end must have been dropped.
        assertEquals(1, host.droppedHostHandles.size)
        assertTrue(host.hostHandles.isEmpty())
        val innerWriteRes = abi.onSession {
            host.mem.writeByte(200, 42)
            abi.invokeTrampoline(
                AsyncTrampolineSpec("stream-write", table = 0, options = 1),
                null,
                longArrayOf(nestedWrite.toLong(), 200L, 1L),
            )!![0].toInt()
        }
        assertEquals(CopyResult.DROPPED, innerWriteRes)

        // Also verify hostDropReadable cleans up a cancelled read immediately.
        val readJob2 = launch { abi.hostReadSuspending(outerHostId, 1, stream = true) }
        while (!abi.hasActiveHostRead(outerHostId)) {
            kotlinx.coroutines.yield()
        }
        abi.onSession {
            readJob2.cancel()
            abi.hostDropReadable(outerHostId)
        }
        readJob2.join()
        gate.complete(Unit)
        keepAliveJob.join()
        abi.close()
    }
}
