package wasm2kt

import org.junit.jupiter.api.Test
import wasm2kt.runtime.WitWriter
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Multi-threaded instantiation test on a shared AOT component factory, ported from
 * `runtime-chicory`'s `VariantAndCachingTest`.
 */
class AotVariantAndCachingE2ETest {
    @Test
    fun `threads instantiate separate backends sharing AOT component factory`() {
        val factory = AotTestComponents.factory("types")
        val threads = 4
        val pool = Executors.newFixedThreadPool(threads)
        val ready = CountDownLatch(threads)
        try {
            val futures = (0 until threads).map { threadId ->
                pool.submit<Pair<Triple<Int, Int, Int>, List<String?>>> {
                    factory.instantiate(null).use { backend ->
                        ready.countDown()
                        assertTrue(ready.await(10, TimeUnit.SECONDS), "Timed out waiting for concurrent workers")
                        val echoName = backend.resolve("echo-name")
                        val echoBytes = backend.resolve("echo-bytes")
                        val echoBlob = backend.resolve("echo-blob")
                        val observed = ArrayList<String?>()
                        repeat(20) { iter ->
                            val input = if (iter % 2 == 0) "t$threadId-$iter" else null
                            val out = backend.invoke(
                                echoName,
                                WitWriter().apply {
                                    if (input == null) {
                                        byte(0)
                                    } else {
                                        byte(1)
                                        string(input)
                                    }
                                }.toReader(),
                            )
                            val some = out.bool()
                            val value = if (some) out.string() else null
                            assertEquals(input, value)
                            if (iter == 0) observed += value

                            val payload = byteArrayOf(threadId.toByte(), iter.toByte(), 3, 4)
                            val bytesOut = backend.invoke(echoBytes, WitWriter().apply { bytes(payload) }.toReader())
                            assertEquals(payload.toList(), bytesOut.bytes().toList())

                            val blobOut = backend.invoke(
                                echoBlob,
                                WitWriter().apply {
                                    string("tag-$threadId-$iter")
                                    bytes(byteArrayOf(1, 2, 3, 4))
                                    byte(1)
                                    int(iter)
                                }.toReader(),
                            )
                            assertEquals("tag-$threadId-$iter", blobOut.string())
                            assertEquals(4, blobOut.bytes().size)
                            assertTrue(blobOut.bool())
                            assertEquals(iter, blobOut.int())
                        }
                        Triple(echoName, echoBytes, echoBlob) to observed
                    }
                }
            }
            val indices = futures.map { f: Future<Pair<Triple<Int, Int, Int>, List<String?>>> ->
                f.get(15, TimeUnit.SECONDS).first
            }
            assertEquals(1, indices.toSet().size)
            assertEquals(3, indices.first().toList().distinct().size)
            assertNull(
                factory.instantiate(null).use { backend ->
                    val r = backend.invoke(backend.resolve("echo-name"), WitWriter().apply { byte(0) }.toReader())
                    if (r.bool()) r.string() else null
                },
            )
        } finally {
            pool.shutdownNow()
        }
    }
}
