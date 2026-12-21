package wasm2kt.runtime

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertSame
import kotlin.test.assertTrue

/** The binary value format (ADR-0015). */
class WitWireTest {
    @Test
    fun `numbers are little endian and round trip`() {
        val w = WitWriter(1)
        w.bool(true); w.byte(0xAB); w.short(-2); w.int(0x01020304); w.long(Long.MIN_VALUE + 5)
        w.float(1.5f); w.double(-0.25); w.codePoint(0x1F38C)
        val bytes = w.toByteArray()
        assertContentEquals(byteArrayOf(4, 3, 2, 1), bytes.copyOfRange(4, 8))
        val r = WitReader(bytes)
        assertEquals(true, r.bool()); assertEquals(0xAB.toByte(), r.byte()); assertEquals((-2).toShort(), r.short())
        assertEquals(0x01020304, r.int()); assertEquals(Long.MIN_VALUE + 5, r.long())
        assertEquals(1.5f, r.float()); assertEquals(-0.25, r.double()); assertEquals(0x1F38C, r.codePoint())
        r.requireEnd()
    }

    @Test
    fun `strings are UTF-8 with a byte length`() {
        val samples = listOf("", "a", "é ü ÿ", "日本語", "🎌", "a🎌é日", "x".repeat(10_000))
        for (s in samples) {
            val w = WitWriter()
            w.string(s)
            val expected = s.toByteArray(Charsets.UTF_8)
            val r = w.toReader()
            assertEquals(expected.size, r.int())
            assertContentEquals(expected, ByteArray(expected.size).also { r.readFully(it, 0, it.size) })
            assertEquals(s, WitReader(w.toByteArray()).string())
        }
    }

    @Test
    fun `host errors are reported while writing`() {
        assertThrows<IllegalArgumentException> { WitWriter().string("a\uD800b") }
        assertThrows<IllegalArgumentException> { WitWriter().string("\uDC00") }
        assertThrows<IllegalArgumentException> { WitWriter().codePoint(0xD800) }
        assertThrows<IllegalArgumentException> { WitWriter().codePoint(0x110000) }
    }

    @Test
    fun `byte lists are copied as is`() {
        val data = ByteArray(70_000) { it.toByte() }
        val w = WitWriter()
        w.bytes(data)
        assertContentEquals(data, w.toReader().bytes())
    }

    @Test
    fun `malformed input is an IllegalStateException`() {
        assertThrows<IllegalStateException> { WitReader(byteArrayOf(1, 2)).int() }
        assertThrows<IllegalStateException> { WitReader(byteArrayOf(2)).bool() }
        assertThrows<IllegalStateException> { WitReader(byteArrayOf(-1, -1, -1, -1)).bytes() }
        assertThrows<IllegalStateException> { WitReader(byteArrayOf(1)).requireEnd() }
    }

    @Test
    fun `reset and reserve reuse the backing buffer`() {
        val w = WitWriter(8)
        w.bytes(ByteArray(256) { it.toByte() })
        val backingBefore = w.buffer
        w.reset()
        assertEquals(0, w.size)
        w.int(5)
        val offset = w.reserve(5)
        for (i in 0 until 5) {
            w.buffer[offset + i] = (10 + i).toByte()
        }
        kotlin.test.assertSame(backingBefore, w.buffer)
        assertContentEquals(byteArrayOf(10, 11, 12, 13, 14), w.toReader().bytes())
        assertThrows<IllegalArgumentException> { w.reserve(-1) }
    }

    @Test
    fun `zero initial capacity starts empty and grows to minimum step`() {
        val w = WitWriter(0)
        assertEquals(0, w.buffer.size)
        assertEquals(0, w.size)
        w.byte(42)
        assertTrue(w.buffer.size >= 8)
        assertEquals(42, w.toReader().byte().toInt())
        assertThrows<IllegalArgumentException> { WitWriter(-1) }
    }

    @Test
    fun `empty byte array reads back as empty`() {
        val empty = WitWriter(0)
        empty.bytes(ByteArray(0))
        assertEquals(0, empty.toReader().bytes().size)
    }

    @Test
    fun `reset truncates visible slice and reserve guards integer overflow`() {
        val w = WitWriter(8)
        w.bytes(byteArrayOf(1, 2, 3, 4, 5, 6))
        w.reset()
        w.bytes(byteArrayOf(9, 8))
        assertContentEquals(byteArrayOf(9, 8), w.toReader().bytes())

        val small = WitWriter(8)
        small.byte(1)
        assertThrows<IllegalArgumentException> { small.reserve(Int.MAX_VALUE) }
    }

    @Test
    fun `reset shrinks backing array larger than 64 KiB`() {
        val w = WitWriter()
        w.raw(ByteArray(128 * 1024), 0, 128 * 1024)
        assertTrue(w.buffer.size > 64 * 1024)
        w.reset()
        assertEquals(0, w.size)
        assertEquals(64, w.buffer.size)
    }

    @Test
    fun `reset preserves explicit initial capacity larger than 64 KiB and shrinks excess growth back to it`() {
        val initial = 128 * 1024
        val w = WitWriter(initial)
        val initialBacking = w.buffer
        w.raw(ByteArray(initial), 0, initial)
        w.reset()
        assertEquals(0, w.size)
        kotlin.test.assertSame(initialBacking, w.buffer)

        w.raw(ByteArray(initial * 2), 0, initial * 2)
        assertTrue(w.buffer.size > initial)
        w.reset()
        assertEquals(0, w.size)
        assertEquals(initial, w.buffer.size)
    }

    @Test
    fun `boolean false, writer size, and reader cursor properties round trip`() {
        val w = WitWriter()
        w.bool(false)
        w.bool(true)
        assertEquals(2, w.size)

        val r = w.toReader()
        assertEquals(0, r.position)
        assertEquals(2, r.remaining)
        assertFalse(r.bool())
        assertEquals(1, r.position)
        assertEquals(1, r.remaining)
        assertTrue(r.bool())
        assertEquals(2, r.position)
        assertEquals(0, r.remaining)
        r.requireEnd()
    }

    @Test
    fun `short grows zero-capacity writer`() {
        val w = WitWriter(0)
        w.short(0x1234)
        assertEquals(2, w.size)
        val r = w.toReader()
        assertEquals(0x1234.toShort(), r.short())
        r.requireEnd()
    }

    @Test
    fun `strings cover UTF-8 boundary code points and trailing lone surrogates`() {
        val boundarySamples = listOf(
            "\u007F",
            "\u0080",
            "\u07FF",
            "\u0800",
            "\uFFFF",
            "\uD800\uDC00",
            "\uDBFF\uDFFF",
        )
        for (s in boundarySamples) {
            val w = WitWriter()
            w.string(s)
            val expected = s.toByteArray(Charsets.UTF_8)
            val r = w.toReader()
            assertEquals(expected.size, r.int())
            assertContentEquals(expected, r.region(expected.size) { arr, off -> arr.copyOfRange(off, off + expected.size) })
            r.requireEnd()
            assertEquals(s, WitReader(w.toByteArray()).string())
        }

        assertThrows<IllegalArgumentException> { WitWriter().string("\uD800") }
        assertThrows<IllegalArgumentException> { WitWriter().string("a\uD800") }
        assertThrows<IllegalArgumentException> { WitWriter().string("\uDFFF") }
    }

    @Test
    fun `reader codePoint validates Unicode scalar boundaries`() {
        val valid = listOf(0, 0xD7FF, 0xE000, 0x10FFFF)
        for (cp in valid) {
            val w = WitWriter().apply { codePoint(cp) }
            val r = w.toReader()
            assertEquals(cp, r.codePoint())
            r.requireEnd()
        }

        val invalid = listOf(-1, 0xD800, 0xDFFF, 0x110000)
        for (cp in invalid) {
            val w = WitWriter().apply { int(cp) }
            assertThrows<IllegalStateException> { w.toReader().codePoint() }
        }
    }

    @Test
    fun `raw copies slice, reserve accepts zero length, and region reads slice`() {
        val w = WitWriter(0)
        assertEquals(0, w.reserve(0))
        val src = byteArrayOf(10, 20, 30, 40, 50)
        w.raw(src, 1, 3)
        assertEquals(3, w.size)
        assertContentEquals(byteArrayOf(20, 30, 40), w.toByteArray())

        val r = w.toReader()
        assertEquals(20, r.byte().toInt())
        val tail = r.region(2) { arr, off -> arr.copyOfRange(off, off + 2) }
        assertContentEquals(byteArrayOf(30, 40), tail)
        r.requireEnd()
    }

    @Test
    fun `truncated read after advancing position throws IllegalStateException`() {
        val r = WitReader(byteArrayOf(1, 2, 3, 4))
        assertEquals(1, r.byte().toInt())
        assertThrows<IllegalStateException> { r.int() }
    }

    @Test
    fun `listLength enforces remaining bytes and zero-sized cap`() {
        val huge = WitWriter().apply { int(Int.MAX_VALUE) }.toByteArray()
        assertThrows<IllegalStateException> { WitReader(huge).listLength(1) }
        assertThrows<IllegalStateException> { WitReader(huge).listLength(0) }

        val tooManyForWidth = WitWriter().apply {
            int(2)
            byte(1); byte(2); byte(3)
        }.toByteArray()
        assertThrows<IllegalStateException> { WitReader(tooManyForWidth).listLength(2) }
        assertEquals(2, WitReader(tooManyForWidth).listLength(1))

        val exactFit = WitWriter().apply {
            int(2)
            int(10); int(20)
        }.toByteArray()
        val r = WitReader(exactFit)
        assertEquals(2, r.listLength(4))
        assertEquals(10, r.int())
        assertEquals(20, r.int())
        r.requireEnd()

        val zeroSizedOk = WitWriter().apply { int(3) }.toByteArray()
        assertEquals(3, WitReader(zeroSizedOk).listLength(0))
        val zeroSizedOver = WitWriter().apply { int(WitReader.MAX_ZERO_SIZED_LIST_LENGTH + 1) }.toByteArray()
        assertThrows<IllegalStateException> { WitReader(zeroSizedOver).listLength(0) }
        assertThrows<IllegalArgumentException> { WitReader(zeroSizedOk).listLength(-1) }
    }

    @Test
    fun `ownHostResource and borrowHostResource write table reps`() {
        class TestRes : WitHostResource
        val borrowed = TestRes()
        val owned = TestRes()
        HostResourceTable().use { table ->
            val w = WitWriter()
            table.bind {
                w.borrowHostResource(borrowed)
                w.ownHostResource(owned)
            }
            val r = w.toReader()
            val borrowedRep = r.int()
            val ownedRep = r.int()
            r.requireEnd()
            assertSame(owned, table.take(ownedRep, TestRes::class.java))
            assertThrows<IllegalStateException> { table.borrow(borrowedRep, TestRes::class.java) }
        }
    }
}
