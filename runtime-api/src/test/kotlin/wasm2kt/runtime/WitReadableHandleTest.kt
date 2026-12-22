package wasm2kt.runtime

import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class WitReadableHandleTest {
    private class StubBackend(
        private val streamValue: Int = 42,
        private val futureValue: Int = 99,
    ) : ComponentBackend {
        val dropped = AtomicInteger()
        var streamReads = 0

        override fun resolve(functionName: String): Int = 0
        override fun invoke(function: Int, args: WitReader): WitReader = WitReader(ByteArray(0))
        override fun dropResource(handle: Int) {}
        override fun readStream(handle: Int, maxCount: Int): WitReader? =
            if (streamReads++ == 0) WitWriter().apply { length(1); int(streamValue) }.toReader() else null
        override fun readFuture(handle: Int): WitReader? = WitWriter().apply { int(futureValue) }.toReader()
        override fun dropReadable(handle: Int) { dropped.incrementAndGet() }
        override fun close() {}
    }

    @Test
    fun `witStream direct transfer peeks, commits without dropping, and rejects reuse`() = runBlocking {
        val b1 = StubBackend()
        val b2 = StubBackend()

        val s = witStream(b1, 7) { r -> List(r.length()) { r.int() } }
        val rh = WitReadableHandle.find(s)
        assertNotNull(rh)
        assertNull(rh.peekHandleFor(b2), "different backend must not accept direct transfer")
        assertEquals(7, rh.peekHandleFor(b1))
        // Peeking does not commit; can still peek again if a call rolled back before committing.
        assertEquals(7, rh.peekHandleFor(b1))
        rh.commitTransfer()
        assertNull(rh.peekHandleFor(b1))
        // Closing after transfer must not drop the handle on the backend.
        (s as AutoCloseable).close()
        assertEquals(0, b1.dropped.get())
        assertThrows<IllegalStateException> { s.toList() }

        // Already-collected stream cannot be transferred.
        val s2 = witStream(b1, 8) { r -> List(r.length()) { r.int() } }
        assertEquals(listOf(42), s2.toList())
        assertNull(WitReadableHandle.find(s2)!!.peekHandleFor(b1))
    }

    @Test
    fun `witFuture direct transfer peeks, commits without dropping, and falls back after await`() = runBlocking {
        val b1 = StubBackend()
        val b2 = StubBackend()

        val f = witFuture(b1, 11) { r -> r.int() }
        val rh = WitReadableHandle.find(f)
        assertNotNull(rh)
        assertNull(rh.peekHandleFor(b2))
        assertEquals(11, rh.peekHandleFor(b1))
        rh.commitTransfer()
        assertNull(WitReadableHandle.find(f))
        assertEquals(0, b1.dropped.get())

        // Already-awaited future is no longer transferable.
        val f2 = witFuture(b1, 12) { r -> r.int() }
        assertEquals(99, f2.await())
        assertNull(WitReadableHandle.find(f2))

        // takeHandleFor transfers atomically without dropping.
        val f3 = witFuture(b1, 13) { r -> r.int() }
        assertEquals(13, WitReadableHandle.find(f3)!!.takeHandleFor(b1))
        assertNull(WitReadableHandle.find(f3))
        assertEquals(0, b1.dropped.get())
    }
}
