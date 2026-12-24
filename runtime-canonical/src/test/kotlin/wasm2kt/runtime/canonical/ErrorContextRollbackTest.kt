@file:OptIn(InternalWasm2KtApi::class)

package wasm2kt.runtime.canonical

import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test
import wasm2kt.runtime.AsyncHostFunction
import wasm2kt.runtime.ComponentBackend
import wasm2kt.runtime.HostFunction
import wasm2kt.runtime.WitReader
import wasm2kt.runtime.WitStreamChunk
import wasm2kt.runtime.WitWriter
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.random.Random
import kotlin.test.assertEquals
import kotlin.test.assertNull

/**
 * Pure `:runtime-canonical` test ported from `runtime-chicory`'s `AsyncHandleStateMachineTest`:
 * verifies that rolling back mixed `stream`, `future`, and `error-context` handles removes guest
 * handles while keeping host-owned objects reusable.
 */
class ErrorContextRollbackTest {
    private class StubMemory(size: Int = 4096) : CanonicalMemory {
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

    private class RollbackHost : AsyncBackendHost {
        val mem = StubMemory()
        override val guard = ComponentGuard()
        val guestHandles = HandleTable()
        val resTable = ResourceTable(guestHandles, 0)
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
            override fun liftBorrow(table: Int, handle: Int): Int = error("unused")
            override fun commitMoves() {}
            override fun rollbackLowering() {}
            override fun releaseLends() {}
            override fun checkBorrowsDropped() {}
        }

        override fun resourceTable(tableIndex: Int): ResourceTable = resTable
        override fun resourceTableInfo(tableIndex: Int): AsyncResourceTableInfo? = null
        override fun registerHostResourceHandle(tableIndex: Int, rep: Int): Int = error("unused")
        override fun peekHostResourceRep(tableIndex: Int, hostHandle: Int): Int = error("unused")
        override fun consumeHostResourceHandle(hostHandle: Int) = error("unused")
        override fun transmitTableInfo(tableIndex: Int, stream: Boolean): AsyncTransmitTableInfo =
            AsyncTransmitTableInfo(instance = 0, element = WitType.U32)
        override fun errorContextInstance(tableIndex: Int): Int = 0
        override fun canonOptions(optionsIndex: Int): AsyncCanonOptions =
            AsyncCanonOptions(StringEncoding.UTF8, memoryIndex = 0, memory = { mem }, realloc = null, postReturn = null, callback = null, async = true, instance = 0)
        override fun memory(memoryIndex: Int): CanonicalMemory = mem
        override fun callback(callbackIndex: Int): (LongArray) -> LongArray = error("unused")
        override fun postReturn(postReturnIndex: Int): (LongArray) -> Unit = error("unused")
        override fun table(tableIndex: Int): AsyncTable? = null
        override fun importDispatchKey(importIndex: Int): String = error("unused")
        override fun hostImport(importIndex: Int): HostFunction = error("unused")
        override fun asyncHostImport(importIndex: Int): AsyncHostFunction? = null
    }

    @Test
    fun `error-context and mixed async handle rollback removes guest handles and keeps host objects reusable`() = runBlocking {
        val abi = AsyncAbi(RollbackHost())
        try {
            for (seed in 1..20) {
                val rng = Random(seed * 131 + 11)
                val streamCollected = AtomicInteger()
                val streamClosed = AtomicInteger()
                val sourceFlow = flow {
                    streamCollected.incrementAndGet()
                    emit(WitStreamChunk(1, WitWriter().apply { int(seed) }.toByteArray()))
                }
                val streamId = abi.newHostStream(
                    object : kotlinx.coroutines.flow.Flow<WitStreamChunk> by sourceFlow, AutoCloseable {
                        override fun close() { streamClosed.incrementAndGet() }
                    },
                )
                val futureId = abi.newHostFuture(WitWriter().apply { int(seed + 5) }.toByteArray())
                val errorMessage = "diagnostic-$seed"

                val errorId = abi.onSession {
                    val state = abi.state(0)
                    val guestHandle = state.handles.add(ErrorContext(errorMessage))
                    abi.liftErrorContextToHost(0, guestHandle)
                }

                val kindOrder = listOf(0, 1, 2).shuffled(rng)
                abi.onSession {
                    val lowered = mutableListOf<Pair<Int, Int>>()
                    val rollbacks = mutableListOf<() -> Unit>()
                    for (kind in kindOrder) {
                        val h = when (kind) {
                            0 -> abi.lowerEndFromHost(0, streamId, stream = true, onRollback = rollbacks::add)
                            1 -> abi.lowerEndFromHost(0, futureId, stream = false, onRollback = rollbacks::add)
                            else -> abi.lowerErrorContextFromHost(0, errorId, onRollback = rollbacks::add)
                        }
                        lowered += kind to h
                    }
                    rollbacks.asReversed().forEach { it() }

                    val handles = abi.state(0).handles
                    for ((_, h) in lowered) {
                        assertNull(handles.getOrNull(h), "seed=$seed handle $h was not rolled back")
                    }
                }

                assertEquals(0, streamCollected.get())
                assertEquals(0, streamClosed.get())

                // Re-lowering the rolled-back error-context succeeds and preserves debugMessage.
                val preservedMsg = abi.onSession {
                    val ecHandle2 = abi.lowerErrorContextFromHost(0, errorId)
                    val obj = abi.state(0).handles.remove(ecHandle2) as ErrorContext
                    obj.debugMessage
                }
                assertEquals(errorMessage, preservedMsg)

                // Re-lowering the rolled-back stream and future succeeds and yields their values.
                val readBack = abi.onSession {
                    val sHandle = abi.lowerEndFromHost(0, streamId, stream = true)
                    val fHandle = abi.lowerEndFromHost(0, futureId, stream = false)
                    sHandle to fHandle
                }
                val sHost = abi.onSession { abi.liftEndToHost(0, readBack.first, stream = true) }
                val fHost = abi.onSession { abi.liftEndToHost(0, readBack.second, stream = false) }
                val chunk = abi.hostReadSuspending(sHost, 1, stream = true)!!
                assertEquals(1, chunk.length())
                assertEquals(seed, chunk.int())
                assertEquals(1, streamCollected.get())
                assertNull(abi.hostReadSuspending(sHost, 1, stream = true))
                assertEquals(1, streamClosed.get())
                assertEquals(seed + 5, abi.hostReadSuspending(fHost, 1, stream = false)!!.int())
            }
        } finally {
            abi.close()
        }
    }
}
