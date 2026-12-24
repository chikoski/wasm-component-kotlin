@file:OptIn(InternalWasm2KtApi::class)

package wasm2kt.runtime.aot

import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import wasm2kt.runtime.canonical.AsyncTrampolineSpec
import wasm2kt.runtime.canonical.InternalWasm2KtApi
import wasm2kt.runtime.canonical.StringEncoding
import wasm2kt.runtime.canonical.WitType
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * AOT backend tests ported from `runtime-chicory`'s `HandleBearingAsyncTest`:
 * resource table identity matching across instances, destructor invocation on `dropResource`,
 * and `stream<own<R>>` passthrough across matching vs mismatching tables (#309).
 */
class AotHandleBearingAsyncTest {
    @Test
    fun `AotComponentBackend maps guest resources across tables with same resource ID and runs dtor on dropResource`() = runBlocking {
        val mem = LinearMemory(initialPages = 1, maxPages = 1)
        val opts = AotCanonOptions(StringEncoding.UTF8, instance = 0, memoryIndex = 0, async = true).apply {
            memory = mem
        }
        val resourceTables = arrayOf(
            AotResourceTableDesc(index = 0, resource = 7, imported = false, instance = 0, definedInInstance = 0),
            AotResourceTableDesc(index = 1, resource = 7, imported = false, instance = 1, definedInInstance = 0),
            AotResourceTableDesc(index = 2, resource = 8, imported = false, instance = 1, definedInInstance = 1),
        )
        val streamTables = arrayOf(
            AotTransmitTableDesc(index = 0, instance = 0, element = WitType.Own(0)),
            AotTransmitTableDesc(index = 1, instance = 1, element = WitType.Own(1)),
            AotTransmitTableDesc(index = 2, instance = 1, element = WitType.Own(2)),
        )
        val rt = AotComponentBackend(
            imports = null,
            resourceTables = resourceTables,
            usesAsync = true,
            streamTables = streamTables,
        ).apply {
            registerOptions(0, opts)
            registerMemory(0, mem)
            registerResourceDtor(7, AotResourceDtor { rep -> mem.storeI32(0, 0, rep) })
        }
        rt.use { c ->
            val abi = c.async!!
            // Expose sameResourceType check through subclass or directly inside runtime-aot:
            val hostHandle = c.resourceNew(0, 42)
            assertEquals(42, c.resourceRep(0, hostHandle))

            // Allocate a host resource handle from table 0 with rep 42, validate against table 1 (same resource ID 7)
            val exposedHandle = object : AotComponentRuntime(resourceTables) {
                init {
                    registerResourceDtor(7, AotResourceDtor { rep -> mem.storeI32(0, 0, rep) })
                }

                fun check() {
                    assertTrue(sameResourceType(0, 1))
                    assertTrue(!sameResourceType(0, 2))
                    val hh = registerHostResourceHandle(0, 42)
                    assertEquals(42, peekHostResourceRep(1, hh))
                    assertThrows<IllegalStateException> { peekHostResourceRep(2, hh) }
                    dropResource(hh)
                    assertEquals(42, mem.readInt(0))
                    assertThrows<IllegalStateException> { peekHostResourceRep(0, hh) }
                }
            }
            exposedHandle.check()
            exposedHandle.close()

            // Passthrough of a stream<own<R>> from table 0 (instance 0) to table 1 (instance 1) succeeds
            abi.onSession {
                val packed = abi.invokeTrampoline(AsyncTrampolineSpec("stream-new", table = 0), null, LongArray(0))!![0]
                val hostStreamId = abi.liftEndToHost(0, packed.toInt(), stream = true)
                assertThrows<IllegalArgumentException> { abi.lowerEndFromHost(2, hostStreamId, stream = true) }
                val lowered = abi.lowerEndFromHost(1, hostStreamId, stream = true)
                assertTrue(lowered > 0)
            }
        }
    }
}
