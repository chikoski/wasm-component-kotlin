package wasm2kt.tooling.ir

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import kotlin.test.assertEquals

class WasmBinaryReaderTest {
    private fun bytes(vararg values: Int): ByteArray = ByteArray(values.size) { values[it].toByte() }

    @Test
    fun `readUleb32AsLong and readUleb32 handle boundaries and reject overlong encodings`() {
        assertEquals(0L, WasmByteCursor(bytes(0x00)).readUleb32AsLong())
        assertEquals(Int.MAX_VALUE.toLong(), WasmByteCursor(bytes(0xFF, 0xFF, 0xFF, 0xFF, 0x07)).readUleb32AsLong())
        assertEquals(Int.MAX_VALUE, WasmByteCursor(bytes(0xFF, 0xFF, 0xFF, 0xFF, 0x07)).readUleb32())
        assertEquals(0xFFFF_FFFFL, WasmByteCursor(bytes(0xFF, 0xFF, 0xFF, 0xFF, 0x0F)).readUleb32AsLong())

        assertThrows<IllegalArgumentException> {
            WasmByteCursor(bytes(0x80, 0x80, 0x80, 0x80, 0x08)).readUleb32()
        }
        // Surplus bit 4 set in 5th byte (> u32)
        assertThrows<IllegalArgumentException> {
            WasmByteCursor(bytes(0x80, 0x80, 0x80, 0x80, 0x10)).readUleb32AsLong()
        }
        // 6-byte overlong u32
        assertThrows<IllegalArgumentException> {
            WasmByteCursor(bytes(0x80, 0x80, 0x80, 0x80, 0x80, 0x00)).readUleb32AsLong()
        }
    }

    @Test
    fun `readSleb32 handles Int boundaries and rejects invalid sign bits and overlong encodings`() {
        assertEquals(0, WasmByteCursor(bytes(0x00)).readSleb32())
        assertEquals(-1, WasmByteCursor(bytes(0x7F)).readSleb32())
        assertEquals(Int.MAX_VALUE, WasmByteCursor(bytes(0xFF, 0xFF, 0xFF, 0xFF, 0x07)).readSleb32())
        assertEquals(Int.MIN_VALUE, WasmByteCursor(bytes(0x80, 0x80, 0x80, 0x80, 0x78)).readSleb32())

        // Invalid sign bits in 5th byte (0x08..0x77)
        assertThrows<IllegalArgumentException> {
            WasmByteCursor(bytes(0x80, 0x80, 0x80, 0x80, 0x08)).readSleb32()
        }
        assertThrows<IllegalArgumentException> {
            WasmByteCursor(bytes(0x80, 0x80, 0x80, 0x80, 0x70)).readSleb32()
        }
        // 6-byte overlong s32
        assertThrows<IllegalArgumentException> {
            WasmByteCursor(bytes(0x80, 0x80, 0x80, 0x80, 0x80, 0x00)).readSleb32()
        }
    }

    @Test
    fun `readSleb64 handles Long boundaries and rejects invalid sign bits and overlong encodings`() {
        assertEquals(0L, WasmByteCursor(bytes(0x00)).readSleb64())
        assertEquals(-1L, WasmByteCursor(bytes(0x7F)).readSleb64())
        assertEquals(
            Long.MAX_VALUE,
            WasmByteCursor(bytes(0xFF, 0xFF, 0xFF, 0xFF, 0xFF, 0xFF, 0xFF, 0xFF, 0xFF, 0x00)).readSleb64(),
        )
        assertEquals(
            Long.MIN_VALUE,
            WasmByteCursor(bytes(0x80, 0x80, 0x80, 0x80, 0x80, 0x80, 0x80, 0x80, 0x80, 0x7F)).readSleb64(),
        )

        // Invalid 10th byte (neither 0x00 nor 0x7F)
        assertThrows<IllegalArgumentException> {
            WasmByteCursor(bytes(0x80, 0x80, 0x80, 0x80, 0x80, 0x80, 0x80, 0x80, 0x80, 0x01)).readSleb64()
        }
        assertThrows<IllegalArgumentException> {
            WasmByteCursor(bytes(0x80, 0x80, 0x80, 0x80, 0x80, 0x80, 0x80, 0x80, 0x80, 0x7E)).readSleb64()
        }
        // 11-byte overlong s64
        assertThrows<IllegalArgumentException> {
            WasmByteCursor(bytes(0x80, 0x80, 0x80, 0x80, 0x80, 0x80, 0x80, 0x80, 0x80, 0x80, 0x00)).readSleb64()
        }
    }
}
