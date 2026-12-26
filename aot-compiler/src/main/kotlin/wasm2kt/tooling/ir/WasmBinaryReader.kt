package wasm2kt.tooling.ir

import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.nio.charset.StandardCharsets

/**
 * Shared Core WebAssembly binary decoding primitives used by both the strict [CoreWasmParser]
 * and the lightweight best-effort [CoreWasmFeatureScanner] (ADR-0030).
 */
internal object WasmBinaryReader {
    val WASM_HEADER = byteArrayOf(0x00, 0x61, 0x73, 0x6D, 0x01, 0x00, 0x00, 0x00)

    const val VALTYPE_V128 = 0x7B
    const val RELAXED_SIMD_FIRST = 0x100
    const val RELAXED_SIMD_LAST = 0x113

    /**
     * Exact 20 unassigned sub-opcodes within the Fixed-Width SIMD128 range `0xFD 0x00..0xFF`
     * (leaving the 236 assigned WebAssembly 2.0 SIMD128 instructions).
     */
    private val UNASSIGNED_SIMD128_SUBOPS = BooleanArray(256).apply {
        for (hole in intArrayOf(
            154, 162, 165, 166, 175, 176, 178, 179, 180, 187,
            194, 197, 198, 207, 208, 210, 211, 212, 226, 238,
        )) {
            this[hole] = true
        }
    }

    fun hasValidHeader(bytes: ByteArray): Boolean =
        bytes.size >= WASM_HEADER.size &&
            (0 until WASM_HEADER.size).all { bytes[it] == WASM_HEADER[it] }

    fun isValidFixedSimd128SubOp(subOp: Int): Boolean =
        subOp in 0..255 && !UNASSIGNED_SIMD128_SUBOPS[subOp]

    fun isRelaxedSimdSubOp(subOp: Int): Boolean =
        subOp in RELAXED_SIMD_FIRST..RELAXED_SIMD_LAST

    enum class SimdImmediateKind {
        NONE,
        MEMARG,
        BYTES_16,
        LANE_IDX,
        MEMARG_AND_LANE_IDX,
    }

    fun simdImmediateKind(subOp: Int): SimdImmediateKind = when (subOp) {
        in 0..11, 92, 93 -> SimdImmediateKind.MEMARG
        12, 13 -> SimdImmediateKind.BYTES_16
        in 21..34 -> SimdImmediateKind.LANE_IDX
        in 84..91 -> SimdImmediateKind.MEMARG_AND_LANE_IDX
        else -> SimdImmediateKind.NONE
    }

    fun simdDiagnosticName(subOp: Int): String = when (subOp) {
        0 -> "V128_LOAD"
        11 -> "V128_STORE"
        12 -> "V128_CONST"
        13 -> "I8X16_SHUFFLE"
        14 -> "I8X16_SWIZZLE"
        in RELAXED_SIMD_FIRST..RELAXED_SIMD_LAST -> "RELAXED_SIMD_0X${subOp.toString(16).uppercase()}"
        else -> "SIMD_0X${subOp.toString(16).uppercase()}"
    }
}

internal class WasmByteCursor(
    private val bytes: ByteArray,
    var pos: Int = 0,
    val limit: Int = bytes.size,
) {
    val remaining: Int get() = limit - pos

    fun hasRemaining(): Boolean = pos < limit

    fun peekByte(): Int {
        if (pos >= limit) throw IllegalArgumentException("Unexpected EOF at offset $pos")
        return bytes[pos].toInt() and 0xFF
    }

    fun readByte(): Int {
        if (pos >= limit) throw IllegalArgumentException("Unexpected EOF at offset $pos")
        return bytes[pos++].toInt() and 0xFF
    }

    fun readBytes(count: Int): ByteArray {
        if (count < 0 || count > limit - pos) {
            throw IllegalArgumentException("Unexpected EOF reading $count bytes at offset $pos")
        }
        val out = bytes.copyOfRange(pos, pos + count)
        pos += count
        return out
    }

    fun skipBytes(count: Int) {
        if (count < 0 || count > limit - pos) {
            throw IllegalArgumentException("Unexpected EOF skipping $count bytes at offset $pos")
        }
        pos += count
    }

    fun readUleb32AsLong(): Long {
        var result = 0L
        var shift = 0
        var count = 0
        while (true) {
            val b = readByte()
            count++
            if (count == 5 && (b and 0xF0) != 0) {
                // Rejects both bit 7 continuation (>5 bytes) and upper bits > 32-bit unsigned range.
                throw IllegalArgumentException("Integer representation too long or overflow in u32 LEB128 at offset ${pos - 1}")
            }
            result = result or ((b and 0x7F).toLong() shl shift)
            if ((b and 0x80) == 0) return result
            shift += 7
        }
    }

    fun readUleb32(): Int {
        val v = readUleb32AsLong()
        if (v > Int.MAX_VALUE.toLong()) {
            throw IllegalArgumentException("u32 value $v exceeds Int.MAX_VALUE at offset $pos")
        }
        return v.toInt()
    }

    fun readSleb32(): Int {
        var result = 0L
        var shift = 0
        var count = 0
        while (true) {
            val b = readByte()
            count++
            if (count == 5) {
                if ((b and 0x80) != 0) {
                    throw IllegalArgumentException("Integer representation too long in s32 LEB128 at offset ${pos - 1}")
                }
                val signBits = b and 0x78
                if (signBits != 0x00 && signBits != 0x78) {
                    throw IllegalArgumentException("Integer too large in s32 LEB128 at offset ${pos - 1}")
                }
            }
            result = result or ((b and 0x7F).toLong() shl shift)
            shift += 7
            if ((b and 0x80) == 0) {
                if (shift < 64 && (b and 0x40) != 0) {
                    result = result or (-1L shl shift)
                }
                return result.toInt()
            }
        }
    }

    fun readSleb33(): Long {
        var result = 0L
        var shift = 0
        var count = 0
        while (true) {
            val b = readByte()
            count++
            if (count == 5) {
                if ((b and 0x80) != 0) {
                    throw IllegalArgumentException("Integer representation too long in s33 LEB128 at offset ${pos - 1}")
                }
                val signBits = b and 0x70
                if (signBits != 0x00 && signBits != 0x70) {
                    throw IllegalArgumentException("Invalid s33 sign bits at offset ${pos - 1}")
                }
            }
            result = result or ((b and 0x7F).toLong() shl shift)
            shift += 7
            if ((b and 0x80) == 0) {
                if (shift < 64 && (b and 0x40) != 0) {
                    result = result or (-1L shl shift)
                }
                if (result < -(1L shl 32) || result >= (1L shl 32)) {
                    throw IllegalArgumentException("s33 value $result out of range at offset $pos")
                }
                return result
            }
        }
    }

    fun readSleb64(): Long {
        var result = 0L
        var shift = 0
        var count = 0
        while (true) {
            val b = readByte()
            count++
            if (count == 10) {
                if ((b and 0x80) != 0) {
                    throw IllegalArgumentException("Integer representation too long in s64 LEB128 at offset ${pos - 1}")
                }
                val signBits = b and 0x7F
                if (signBits != 0x00 && signBits != 0x7F) {
                    throw IllegalArgumentException("Integer too large in s64 LEB128 at offset ${pos - 1}")
                }
            }
            if (shift < 64) {
                result = result or ((b and 0x7F).toLong() shl shift)
            }
            shift += 7
            if ((b and 0x80) == 0) {
                if (shift < 64 && (b and 0x40) != 0) {
                    result = result or (-1L shl shift)
                }
                return result
            }
        }
    }

    fun readF32Bits(): Int {
        if (limit - pos < 4) throw IllegalArgumentException("Unexpected EOF reading f32 at offset $pos")
        val b0 = bytes[pos++].toInt() and 0xFF
        val b1 = bytes[pos++].toInt() and 0xFF
        val b2 = bytes[pos++].toInt() and 0xFF
        val b3 = bytes[pos++].toInt() and 0xFF
        return b0 or (b1 shl 8) or (b2 shl 16) or (b3 shl 24)
    }

    fun readF64Bits(): Long {
        if (limit - pos < 8) throw IllegalArgumentException("Unexpected EOF reading f64 at offset $pos")
        var v = 0L
        for (i in 0 until 8) {
            v = v or ((bytes[pos++].toLong() and 0xFFL) shl (i * 8))
        }
        return v
    }

    fun readI64LE(): Long = readF64Bits()

    fun readUtf8Name(): String {
        val len = readUleb32()
        if (len > limit - pos) {
            throw IllegalArgumentException("Unexpected EOF reading UTF-8 name of length $len at offset $pos")
        }
        val start = pos
        pos += len
        val decoder = StandardCharsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
        return try {
            decoder.decode(ByteBuffer.wrap(bytes, start, len)).toString()
        } catch (e: CharacterCodingException) {
            throw IllegalArgumentException("Malformed UTF-8 encoding at offset $start", e)
        }
    }

    fun skipUleb64() {
        var shift = 0
        while (true) {
            val b = readByte()
            if ((b and 0x80) == 0) return
            shift += 7
            require(shift < 70) { "ULEB64 too long" }
        }
    }

    fun skipSleb() {
        var shift = 0
        while (true) {
            val b = readByte()
            if ((b and 0x80) == 0) return
            shift += 7
            require(shift < 70) { "SLEB too long" }
        }
    }

    fun readValTypeFirstByte(): Int {
        val b = readByte()
        if (b == 0x63 || b == 0x64) {
            skipSleb()
        }
        return b
    }

    fun skipBlockType(): Int {
        val first = readByte()
        if (first == 0x40) return first
        if (first == 0x63 || first == 0x64) {
            skipSleb()
            return first
        }
        if ((first and 0x80) == 0) return first
        var shift = 7
        while (true) {
            val b = readByte()
            if ((b and 0x80) == 0) return first
            shift += 7
            require(shift < 35) { "blocktype SLEB33 too long" }
        }
    }

    fun skipMemArg() {
        val align = readUleb32()
        if ((align and 0x40) != 0) readUleb32()
        skipUleb64()
    }

    fun skipSimdImmediate(subOp: Int) {
        when (WasmBinaryReader.simdImmediateKind(subOp)) {
            WasmBinaryReader.SimdImmediateKind.MEMARG -> skipMemArg()
            WasmBinaryReader.SimdImmediateKind.BYTES_16 -> skipBytes(16)
            WasmBinaryReader.SimdImmediateKind.LANE_IDX -> skipBytes(1)
            WasmBinaryReader.SimdImmediateKind.MEMARG_AND_LANE_IDX -> {
                skipMemArg()
                skipBytes(1)
            }
            WasmBinaryReader.SimdImmediateKind.NONE -> Unit
        }
    }
}
