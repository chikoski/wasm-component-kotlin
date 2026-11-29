package com.example.wasm2kt.bench

/**
 * Pure Kotlin reference implementation of `fixtures/overhead.wit` (#212),
 * matching the hand-written WAT and Rust Wasm components algorithm-for-algorithm.
 * Keep in sync with `Ref` in `tooling/.../AotOverheadParityTest.kt` (separate Gradle builds).
 */
object KotlinOverhead {
    fun add(a: Int, b: Int): Int = a + b

    fun lcgSum(seed: UInt, n: UInt): ULong {
        var x = seed.toInt()
        var sum = 0L
        var rem = n.toInt()
        while (rem != 0) {
            x = x * 1_664_525 + 1_013_904_223
            sum += (x ushr 8).toLong()
            rem--
        }
        return sum.toULong()
    }

    fun checksumBytes(data: ByteArray): UInt {
        var h = 0x811c9dc5.toInt()
        for (i in data.indices) {
            h = (h xor (data[i].toInt() and 0xFF)) * 0x01000193
        }
        return h.toUInt()
    }

    fun transformBytes(data: ByteArray): ByteArray {
        val out = ByteArray(data.size)
        for (i in data.indices) {
            val b = data[i].toInt() and 0xFF
            out[i] = ((b * 33 + 17) xor 0x5A).toByte()
        }
        return out
    }

    fun uppercaseAscii(text: String): String {
        val out = CharArray(text.length)
        for (i in 0 until text.length) {
            val c = text[i]
            out[i] = if (c in 'a'..'z') (c.code - 32).toChar() else c
        }
        return String(out)
    }
}
