@file:OptIn(InternalWasm2KtApi::class)

package wasm2kt.runtime.canonical

/** A string transcode a fused adapter performs, named as in wasmtime-environ (`Transcode::desc`). */
@InternalWasm2KtApi
enum class TranscodeOp(val desc: String) {
    UTF8_TO_UTF8("utf8-to-utf8"),
    UTF16_TO_UTF16("utf16-to-utf16"),
    LATIN1_TO_LATIN1("latin1-to-latin1"),
    LATIN1_TO_UTF16("latin1-to-utf16"),
    LATIN1_TO_UTF8("latin1-to-utf8"),
    UTF16_TO_COMPACT_PROBABLY_UTF16("utf16-to-compact-probably-utf16"),
    UTF16_TO_COMPACT_UTF16("utf16-to-compact-utf16"),
    UTF16_TO_LATIN1("utf16-to-latin1"),
    UTF16_TO_UTF8("utf16-to-utf8"),
    UTF8_TO_COMPACT_UTF16("utf8-to-compact-utf16"),
    UTF8_TO_LATIN1("utf8-to-latin1"),
    UTF8_TO_UTF16("utf8-to-utf16"),
    ;

    companion object {
        fun fromPlan(desc: String): TranscodeOp? = values().firstOrNull { it.desc == desc }
    }
}

/**
 * The string transcoders that wasmtime-environ's fused adapters call to copy a string from one
 * child component's linear memory to another's (#47), with the same semantics as Wasmtime 48's
 * libcalls (`wasmtime/src/runtime/vm/component/libcalls.rs`): arguments and results, the partial
 * transcodes that report how much was read and written, and traps on invalid encodings.
 *
 * Pointers and lengths are unsigned 32-bit values. The adapter has already checked that each
 * buffer is aligned and inside its memory; an access outside it still traps here.
 */
@InternalWasm2KtApi
class Transcoder(private val op: TranscodeOp, private val from: CanonicalMemory, private val to: CanonicalMemory) {
    /** Runs the transcode on the core arguments and returns its core results. */
    fun apply(a: LongArray): LongArray? = when (op) {
        TranscodeOp.UTF8_TO_UTF8 -> {
            val len = u(a[1])
            val bytes = read(from, u(a[0]), len)
            checkUtf8(bytes)
            write(to, u(a[2]), bytes)
            null
        }
        TranscodeOp.UTF16_TO_UTF16 -> {
            val bytes = read(from, u(a[0]), 2 * u(a[1]))
            checkUtf16Le(bytes)
            write(to, u(a[2]), bytes)
            null
        }
        TranscodeOp.LATIN1_TO_LATIN1 -> {
            write(to, u(a[2]), read(from, u(a[0]), u(a[1])))
            null
        }
        TranscodeOp.LATIN1_TO_UTF16 -> {
            val bytes = read(from, u(a[0]), u(a[1]))
            write(to, u(a[2]), widenLatin1Bytes(bytes))
            null
        }
        TranscodeOp.UTF8_TO_UTF16 -> {
            // The destination has room for len units; returns how many were written.
            val text = decodeUtf8(read(from, u(a[0]), u(a[1])))
            writeUtf16(u(a[2]), text, text.length)
            longArrayOf(text.length.toLong())
        }
        TranscodeOp.UTF16_TO_UTF8 -> utf16ToUtf8(u(a[0]), u(a[1]), u(a[2]), u(a[3]), firstPass = a[4].toInt() != 0)
        TranscodeOp.LATIN1_TO_UTF8 -> latin1ToUtf8(u(a[0]), u(a[1]), u(a[2]), u(a[3]), firstPass = a[4].toInt() != 0)
        TranscodeOp.UTF16_TO_COMPACT_PROBABLY_UTF16 -> {
            val len = u(a[1])
            val bytes = read(from, u(a[0]), 2 * len)
            checkUtf16Le(bytes)
            val count = len.toInt()
            var allLatin1 = true
            for (i in 0 until count) {
                if (bytes[2 * i + 1].toInt() != 0) {
                    allLatin1 = false
                    break
                }
            }
            if (allLatin1) {
                val narrow = ByteArray(count)
                for (i in 0 until count) narrow[i] = bytes[2 * i]
                write(to, u(a[2]), narrow)
                longArrayOf(len)
            } else {
                write(to, u(a[2]), bytes)
                longArrayOf(len or UTF16_TAG)
            }
        }
        TranscodeOp.UTF8_TO_LATIN1 -> {
            // The longest prefix that is valid UTF-8 made only of code points up to U+00FF.
            val bytes = read(from, u(a[0]), u(a[1]))
            val out = if (bytes.isEmpty()) EMPTY_BYTES else ByteArray(bytes.size)
            var i = 0
            var written = 0
            while (i < bytes.size) {
                val b0 = bytes[i].toInt() and 0xFF
                if (b0 < 0x80) {
                    out[written++] = b0.toByte()
                    i += 1
                } else if ((b0 == 0xC2 || b0 == 0xC3) && i + 1 < bytes.size && (bytes[i + 1].toInt() and 0xC0) == 0x80) {
                    out[written++] = (((b0 and 0x1F) shl 6) or (bytes[i + 1].toInt() and 0x3F)).toByte()
                    i += 2
                } else {
                    break
                }
            }
            write(to, u(a[2]), out, written)
            longArrayOf(i.toLong(), written.toLong())
        }
        TranscodeOp.UTF16_TO_LATIN1 -> {
            // Stops at the first code unit above U+00FF.
            val len = u(a[1])
            val bytes = read(from, u(a[0]), 2 * len)
            val count = len.toInt()
            var n = 0
            while (n < count && bytes[2 * n + 1].toInt() == 0) n++
            val narrow = if (n == 0) EMPTY_BYTES else ByteArray(n)
            for (i in 0 until n) narrow[i] = bytes[2 * i]
            write(to, u(a[2]), narrow)
            longArrayOf(n.toLong(), n.toLong())
        }
        TranscodeOp.UTF8_TO_COMPACT_UTF16 -> {
            // Inflate the latin1 bytes already written, then transcode the rest of the source after them.
            val dst = u(a[2])
            val latin1 = u(a[4])
            inflateLatin1(dst, latin1)
            // Like Wasmtime, only as many units as fit in the rest of the destination are written.
            val text = decodeUtf8(read(from, u(a[0]), u(a[1])))
            val written = minOf(text.length.toLong(), u(a[3]) - latin1).toInt()
            writeUtf16(dst + 2 * latin1, text, written)
            longArrayOf(written + latin1)
        }
        TranscodeOp.UTF16_TO_COMPACT_UTF16 -> {
            val dst = u(a[2])
            val latin1 = u(a[4])
            inflateLatin1(dst, latin1)
            val len = u(a[1])
            val bytes = read(from, u(a[0]), 2 * len)
            checkUtf16Le(bytes)
            write(to, dst + 2 * latin1, bytes)
            longArrayOf(len + latin1)
        }
    }

    /** Partial transcode: stops before a character that does not fit, or (first pass) at the first non-ASCII one. */
    private fun utf16ToUtf8(src: Long, srcLen: Long, dst: Long, dstLen: Long, firstPass: Boolean): LongArray {
        val bytes = read(from, src, 2 * srcLen)
        val maxPerUnit = if (firstPass) 1L else 3L
        val cap = minOf(dstLen, maxPerUnit * srcLen).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
        val out = if (cap == 0) EMPTY_BYTES else ByteArray(cap)
        var outSize = 0
        var read = 0
        var i = 0
        while (i < bytes.size) {
            val c = (bytes[i].toInt() and 0xFF) or ((bytes[i + 1].toInt() and 0xFF) shl 8)
            val cp: Int
            val byteStep: Int
            if (c in 0xD800..0xDBFF && i + 2 < bytes.size) {
                val low = (bytes[i + 2].toInt() and 0xFF) or ((bytes[i + 3].toInt() and 0xFF) shl 8)
                if (low in 0xDC00..0xDFFF) {
                    cp = 0x10000 + ((c - 0xD800) shl 10) + (low - 0xDC00)
                    byteStep = 4
                } else {
                    trap("invalid utf16 encoding")
                }
            } else if (c in 0xD800..0xDFFF) {
                trap("invalid utf16 encoding")
            } else {
                cp = c
                byteStep = 2
            }
            if (firstPass && cp >= 0x80) break
            val utf8Len = when {
                cp < 0x80 -> 1
                cp < 0x800 -> 2
                cp < 0x10000 -> 3
                else -> 4
            }
            val remaining = dstLen - outSize
            if (remaining < 4 && remaining < utf8Len) break
            when (utf8Len) {
                1 -> out[outSize++] = cp.toByte()
                2 -> {
                    out[outSize++] = (0xC0 or (cp shr 6)).toByte()
                    out[outSize++] = (0x80 or (cp and 0x3F)).toByte()
                }
                3 -> {
                    out[outSize++] = (0xE0 or (cp shr 12)).toByte()
                    out[outSize++] = (0x80 or ((cp shr 6) and 0x3F)).toByte()
                    out[outSize++] = (0x80 or (cp and 0x3F)).toByte()
                }
                else -> {
                    out[outSize++] = (0xF0 or (cp shr 18)).toByte()
                    out[outSize++] = (0x80 or ((cp shr 12) and 0x3F)).toByte()
                    out[outSize++] = (0x80 or ((cp shr 6) and 0x3F)).toByte()
                    out[outSize++] = (0x80 or (cp and 0x3F)).toByte()
                }
            }
            i += byteStep
            read = i ushr 1
        }
        write(to, dst, out, outSize)
        return longArrayOf(read.toLong(), outSize.toLong())
    }

    private fun latin1ToUtf8(src: Long, srcLen: Long, dst: Long, dstLen: Long, firstPass: Boolean): LongArray {
        val bytes = read(from, src, srcLen)
        val stop = if (firstPass) {
            var idx = bytes.size
            for (k in bytes.indices) {
                if ((bytes[k].toInt() and 0xFF) >= 0x80) {
                    idx = k
                    break
                }
            }
            idx
        } else {
            bytes.size
        }
        val maxPerByte = if (firstPass) 1L else 2L
        val cap = minOf(dstLen, maxPerByte * stop.toLong()).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
        val out = if (cap == 0) EMPTY_BYTES else ByteArray(cap)
        var outSize = 0
        var read = 0
        while (read < stop) {
            val b = bytes[read].toInt() and 0xFF
            val width = if (b < 0x80) 1 else 2
            if (dstLen - outSize < width) break
            if (b < 0x80) {
                out[outSize++] = b.toByte()
            } else {
                out[outSize++] = (0xC0 or (b shr 6)).toByte()
                out[outSize++] = (0x80 or (b and 0x3F)).toByte()
            }
            read++
        }
        write(to, dst, out, outSize)
        return longArrayOf(read.toLong(), outSize.toLong())
    }

    /** Widens the first [count] bytes at [dst] in the destination into UTF-16 code units, in place. */
    private fun inflateLatin1(dst: Long, count: Long) {
        val bytes = read(to, dst, count)
        write(to, dst, widenLatin1Bytes(bytes))
    }

    private fun widenLatin1Bytes(bytes: ByteArray): ByteArray {
        if (bytes.isEmpty()) return EMPTY_BYTES
        val out = ByteArray(2 * bytes.size)
        for (i in bytes.indices) {
            out[2 * i] = bytes[i]
            out[2 * i + 1] = 0
        }
        return out
    }

    private fun writeUtf16(ptr: Long, text: CharSequence, count: Int) {
        if (count == 0) {
            checkBounds(to, ptr, 0L)
            return
        }
        val byteLen = 2 * count
        checkBounds(to, ptr, byteLen.toLong())
        val backing = to.backingByteArrayOrNull()
        if (backing != null) {
            var p = ptr.toInt()
            for (i in 0 until count) {
                val c = text[i].code
                backing[p++] = c.toByte()
                backing[p++] = (c ushr 8).toByte()
            }
        } else {
            val bytes = ByteArray(byteLen)
            for (i in 0 until count) {
                val c = text[i].code
                bytes[2 * i] = c.toByte()
                bytes[2 * i + 1] = (c ushr 8).toByte()
            }
            to.writeBytes(ptr.toInt(), bytes)
        }
    }

    private fun read(memory: CanonicalMemory, ptr: Long, len: Long): ByteArray {
        checkBounds(memory, ptr, len)
        return if (len == 0L) EMPTY_BYTES else memory.readBytes(ptr.toInt(), len.toInt())
    }

    private fun write(memory: CanonicalMemory, ptr: Long, bytes: ByteArray, length: Int = bytes.size) {
        checkBounds(memory, ptr, length.toLong())
        if (length > 0) memory.writeBytes(ptr.toInt(), bytes, 0, length)
    }

    private fun checkBounds(memory: CanonicalMemory, ptr: Long, len: Long) {
        val size = memory.byteSize
        if (ptr + len > size) trap("${op.desc}: [$ptr, ${ptr + len}) is outside linear memory of $size bytes")
    }

    private fun checkUtf16Le(bytes: ByteArray) {
        if (!Utf8.isValidUtf16Le(bytes)) trap("invalid utf16 encoding")
    }

    private fun checkUtf8(bytes: ByteArray) {
        if (!Utf8.isValid(bytes, 0, bytes.size)) trap("invalid utf8 encoding")
    }

    private fun decodeUtf8(bytes: ByteArray): String {
        checkUtf8(bytes)
        return String(bytes, Charsets.UTF_8)
    }

    private fun u(v: Long): Long = v and 0xFFFF_FFFFL

    private companion object {
        const val UTF16_TAG = 1L shl 31
        val EMPTY_BYTES = ByteArray(0)
    }
}
