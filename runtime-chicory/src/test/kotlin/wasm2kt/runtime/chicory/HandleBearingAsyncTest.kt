@file:OptIn(InternalWasm2KtApi::class)

package wasm2kt.runtime.chicory

import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import wasm2kt.runtime.WitReadableHandle
import wasm2kt.runtime.WitWriter
import wasm2kt.runtime.canonical.AsyncTrampolineSpec
import wasm2kt.runtime.canonical.FuncType
import wasm2kt.runtime.canonical.InternalWasm2KtApi
import wasm2kt.runtime.canonical.StringEncoding
import wasm2kt.runtime.canonical.WitType
import wasm2kt.runtime.witFuture
import wasm2kt.runtime.witStream
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Chicory-specific tests for handle-bearing streams/futures, resource table identity matching,
 * destructor invocation on stream-received guest resources, and [WitReadableHandle] direct passthrough (#309).
 */
class HandleBearingAsyncTest {
    private fun minimalWasmTrackingDtor(): ByteArray {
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
        out.write(byteArrayOf(0x00, 0x61, 0x73, 0x6d, 0x01, 0x00, 0x00, 0x00))
        // Type 0: (i32) -> ()
        section(1, byteArrayOf(0x01, 0x60, 0x01, 0x7f, 0x00))
        // Function 0: dtor (type 0)
        section(3, byteArrayOf(0x01, 0x00))
        // Memory 0: 1 page
        section(5, byteArrayOf(0x01, 0x00, 0x01))
        // Exports: mem, dtor
        section(
            7,
            byteArrayOf(0x02) +
                str("mem") + byteArrayOf(0x02, 0x00) +
                str("dtor") + byteArrayOf(0x00, 0x00),
        )
        // Code: dtor stores rep into memory[0]
        // (local.get 0 -> i32.const 0; local.get 0; i32.store align=2 offset=0)
        val body = byteArrayOf(0x00, 0x41, 0x00, 0x20, 0x00, 0x36, 0x02, 0x00, 0x0b)
        section(10, byteArrayOf(0x01, body.size.toByte()) + body)
        return out.toByteArray()
    }

    @Test
    fun `ChicoryComponentInstance maps guest resources across tables with same resource ID and runs dtor on dropResource`() = runBlocking {
        val plan = ComponentPlan(
            modules = listOf(PlanModule(0, "core0.wasm", emptyList())),
            initializers = listOf(
                Initializer.Instantiate(instance = 0, module = 0, args = emptyList()),
                Initializer.ExtractMemory(0, CoreExportRef(0, "mem")),
                Initializer.Resource(resource = 7, dtor = CoreDef.Export(CoreExportRef(0, "dtor")), instance = 0),
            ),
            trampolines = mapOf(
                0 to Trampoline.Async("stream-new", null, 0, null, false, false, null, null, null, null, null),
            ),
            options = mapOf(0 to CanonOptions(StringEncoding.UTF8, memory = 0, realloc = null, postReturn = null, async = true, instance = 0)),
            imports = emptyMap(),
            resourceTables = mapOf(
                0 to ResourceTableInfo(index = 0, resource = 7, imported = false, abstract = false, instance = 0),
                1 to ResourceTableInfo(index = 1, resource = 7, imported = false, abstract = false, instance = 1),
                2 to ResourceTableInfo(index = 2, resource = 8, imported = false, abstract = false, instance = 1),
            ),
            streamTables = mapOf(
                0 to TransmitTableInfo(index = 0, instance = 0, element = WitType.Own(0)),
                1 to TransmitTableInfo(index = 1, instance = 1, element = WitType.Own(1)),
                2 to TransmitTableInfo(index = 2, instance = 1, element = WitType.Own(2)),
            ),
            futureTables = emptyMap(),
            errorContextTables = emptyMap(),
            exports = emptyList(),
        )
        val comp = ChicoryComponent(plan, mapOf(0 to CoreModule.interpreted(minimalWasmTrackingDtor())))
        val inst = comp.instantiate(null) as ChicoryComponentInstance
        inst.use { c ->
            assertTrue(c.sameResourceType(0, 1))
            assertTrue(!c.sameResourceType(0, 2))

            // Allocate a host resource handle from table 0 with rep 42, validate against table 1 (same resource ID 7)
            val hostHandle = c.registerHostResourceHandle(0, 42)
            assertEquals(42, c.peekHostResourceRep(1, hostHandle))
            assertThrows<IllegalStateException> { c.peekHostResourceRep(2, hostHandle) }

            // Dropping the host resource handle invokes core dtor(42) which writes 42 into memory[0]
            c.dropResource(hostHandle)
            assertEquals(42, c.canonicalMemories.getValue(0).readInt(0))
            assertThrows<IllegalStateException> { c.peekHostResourceRep(0, hostHandle) }

            // Passthrough of a stream<own<R>> from table 0 (instance 0) to table 1 (instance 1) succeeds
            c.async.onSession {
                val packed = c.async.invokeTrampoline(AsyncTrampolineSpec("stream-new", table = 0), null, LongArray(0))!![0]
                val hostStreamId = c.async.liftEndToHost(0, packed.toInt(), stream = true)
                assertThrows<IllegalArgumentException> { c.async.lowerEndFromHost(2, hostStreamId, stream = true) }
                val lowered = c.async.lowerEndFromHost(1, hostStreamId, stream = true)
                assertTrue(lowered > 0)
            }
        }
    }

    @Test
    fun `witStream and witFuture direct passthrough on async-stream fixture transfers underlying handle`() = runBlocking {
        ChicoryComponent.fromDirectory(TestComponent("async-stream").dir).instantiate(null).use { c ->
            val streamId = c.invokeSuspending(c.resolve("count-up"), WitWriter().apply { int(5) }.toReader()).int()
            val flow = witStream(c, streamId) { r -> List(r.length()) { r.int() } }
            val rh = WitReadableHandle.find(flow)
            assertNotNull(rh)
            val passthroughId = rh.peekHandleFor(c)
            assertEquals(streamId, passthroughId)
            val sum = c.invokeSuspending(c.resolve("sum"), WitWriter().apply { int(passthroughId!!) }.toReader()).int()
            rh.commitTransfer()
            assertEquals(0 + 1 + 2 + 3 + 4, sum)
            assertNull(rh.peekHandleFor(c))

            val futId = c.invokeSuspending(c.resolve("later"), WitWriter().apply { int(6) }.toReader()).int()
            val deferred = witFuture(c, futId) { r -> r.int() }
            val frh = WitReadableHandle.find(deferred)
            assertNotNull(frh)
            val fPass = frh.peekHandleFor(c)
            assertEquals(futId, fPass)
            val res = c.invokeSuspending(c.resolve("times-ten"), WitWriter().apply { int(fPass!!) }.toReader()).int()
            frh.commitTransfer()
            assertEquals(70, res)
            assertNull(WitReadableHandle.find(deferred))
        }
    }
}
