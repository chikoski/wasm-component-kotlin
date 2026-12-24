@file:OptIn(InternalWasm2KtApi::class)

package wasm2kt.runtime.canonical

import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import wasm2kt.runtime.ComponentTrapException
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Pure `:runtime-canonical` tests ported from `runtime-chicory`'s `ComposedComponentTest`:
 * task lender release on return/cancel and UTF-8/UTF-16 transcoder boundary rules.
 */
class ComposedCanonicalTest {
    private class ByteArrayCanonicalMemory(size: Int = 65_536) : CanonicalMemory {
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

    @Test
    fun `task return and cancel release lent resource handles`() {
        val state = ComponentInstanceState(0, AsyncStore())

        val h1 = ResourceHandle(0, 10, own = true).apply { numLends = 1 }
        val t1 = Task(state, ftAsync = false, optsAsync = false, hasCallback = false, checkReturn = { _, _ -> true }, onStart = { LongArray(0) }, onResolve = {})
        t1.state = Task.State.STARTED
        t1.lenders += h1
        t1.return_(LongArray(0))
        assertEquals(0, h1.numLends)
        assertTrue(t1.lenders.isEmpty())

        val h2 = ResourceHandle(0, 11, own = true).apply { numLends = 1 }
        val t2 = Task(state, ftAsync = false, optsAsync = false, hasCallback = false, checkReturn = { _, _ -> true }, onStart = { LongArray(0) }, onResolve = {})
        t2.state = Task.State.CANCEL_DELIVERED
        t2.lenders += h2
        t2.cancel()
        assertEquals(0, h2.numLends)
        assertTrue(t2.lenders.isEmpty())
    }

    @Test
    fun `transcoder handles UTF-8 byte-length boundaries, partial writes, and invalid encodings`() {
        val from = ByteArrayCanonicalMemory()
        val to = ByteArrayCanonicalMemory()

        fun writeUtf16Units(ptr: Int, units: CharArray) {
            for (i in units.indices) from.writeShort(ptr + i * 2, units[i].code.toShort())
        }

        val boundaryText = "\u007F\u0080\u07FF\u0800\uFFFF\uD800\uDC00\uDBFF\uDFFF"
        val boundaryUnits = boundaryText.toCharArray()
        val expectedUtf8 = boundaryText.encodeToByteArray()
        assertEquals(9, boundaryUnits.size)
        assertEquals(19, expectedUtf8.size)

        writeUtf16Units(0, boundaryUnits)
        val utf16ToUtf8 = Transcoder(TranscodeOp.UTF16_TO_UTF8, from, to)
        val full = utf16ToUtf8.apply(longArrayOf(0, boundaryUnits.size.toLong(), 0, expectedUtf8.size.toLong(), 0))!!
        assertEquals(9L, full[0])
        assertEquals(19L, full[1])
        assertArrayEquals(expectedUtf8, to.readBytes(0, expectedUtf8.size))

        // First pass stops at the first non-ASCII code point.
        val asciiPrefix = "a\u007F\u0080".toCharArray()
        writeUtf16Units(0, asciiPrefix)
        val pass1 = utf16ToUtf8.apply(longArrayOf(0, asciiPrefix.size.toLong(), 0, 10, 1))!!
        assertEquals(2L, pass1[0])
        assertEquals(2L, pass1[1])
        assertArrayEquals("a\u007F".encodeToByteArray(), to.readBytes(0, 2))

        // Partial write stops before a multi-byte character that would exceed dstLen.
        val splitText = "a\uD800\uDC00".toCharArray()
        writeUtf16Units(0, splitText)
        val partial = utf16ToUtf8.apply(longArrayOf(0, splitText.size.toLong(), 0, 3, 0))!!
        assertEquals(1L, partial[0])
        assertEquals(1L, partial[1])
        assertArrayEquals(byteArrayOf('a'.code.toByte()), to.readBytes(0, 1))

        // Lone surrogates and invalid UTF-8 trap across transcode operations.
        for (bad in listOf(charArrayOf('\uD800'), charArrayOf('\uDC00'))) {
            writeUtf16Units(0, bad)
            assertThrows<ComponentTrapException> {
                utf16ToUtf8.apply(longArrayOf(0, bad.size.toLong(), 0, 8, 0))
            }
            assertThrows<ComponentTrapException> {
                Transcoder(TranscodeOp.UTF16_TO_UTF16, from, to).apply(longArrayOf(0, bad.size.toLong(), 0))
            }
        }

        from.writeBytes(0, expectedUtf8)
        assertNull(Transcoder(TranscodeOp.UTF8_TO_UTF8, from, to).apply(longArrayOf(0, expectedUtf8.size.toLong(), 0)))
        assertArrayEquals(expectedUtf8, to.readBytes(0, expectedUtf8.size))

        val badUtf8Sequences = listOf(
            byteArrayOf(0xED.toByte(), 0xA0.toByte(), 0x80.toByte()), // surrogate
            byteArrayOf(0xC0.toByte(), 0x80.toByte()), // overlong 2-byte
            byteArrayOf(0xF4.toByte(), 0x90.toByte(), 0x80.toByte(), 0x80.toByte()), // above U+10FFFF
            byteArrayOf(0xE2.toByte(), 0x82.toByte()), // truncated 3-byte
            byteArrayOf(0xF0.toByte(), 0x9F.toByte(), 0x91.toByte()), // truncated 4-byte
        )
        for (badUtf8 in badUtf8Sequences) {
            from.writeBytes(0, badUtf8)
            val err = assertThrows<ComponentTrapException> {
                Transcoder(TranscodeOp.UTF8_TO_UTF8, from, to).apply(longArrayOf(0, badUtf8.size.toLong(), 0))
            }
            assertTrue("invalid utf8 encoding" in err.message!!, err.message)
        }
    }
}
