package wasm2kt.bench

import bench.overhead.overhead_rust.OverheadRustComponent
import bench.overhead.overhead_rust_bump.OverheadRustBumpComponent
import bench.overhead.overhead_rust_lolalloc.OverheadRustLolallocComponent
import bench.overhead.overhead_rust_stack64k.OverheadRustStack64kComponent
import bench.overhead.overhead_rust_talc.OverheadRustTalcComponent
import bench.overhead.overhead_wat.OverheadWatComponent
import kotlin.random.Random

private object KotlinOverheadRef {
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
        for (i in data.indices) h = (h xor (data[i].toInt() and 0xFF)) * 0x01000193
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

private class OverheadTarget(
    val label: String,
    val openSession: () -> AutoCloseable,
    val add: (Int, Int) -> Int,
    val lcgSum: (UInt, UInt) -> ULong,
    val checksumBytes: (ByteArray) -> UInt,
    val transformBytes: (ByteArray) -> ByteArray,
    val uppercaseAscii: (String) -> String,
)

fun main(@Suppress("UNUSED_PARAMETER") args: Array<String>) {
    println(environment())
    val h = Harness()

    val bytes16 = Random(16).nextBytes(16)
    val bytes1024 = Random(1024).nextBytes(1024)
    val bytes65536 = Random(65536).nextBytes(65536)
    val text16 = "Hello, Wasm 123!"
    val text4096 = "The quick brown fox jumps over 123 lazy dogs! AbCdEfGhIjKlMnOp.\n".repeat(64)

    h.run("overhead", "add", "kotlin") { KotlinOverheadRef.add(1, 2) }
    h.run("overhead", "lcg-sum(1e6)", "kotlin") { KotlinOverheadRef.lcgSum(1u, 1_000_000u) }
    h.run("overhead", "checksum-bytes(16B)", "kotlin") { KotlinOverheadRef.checksumBytes(bytes16) }
    h.run("overhead", "checksum-bytes(1KiB)", "kotlin") { KotlinOverheadRef.checksumBytes(bytes1024) }
    h.run("overhead", "checksum-bytes(64KiB)", "kotlin") { KotlinOverheadRef.checksumBytes(bytes65536) }
    h.run("overhead", "transform-bytes(16B)", "kotlin") { KotlinOverheadRef.transformBytes(bytes16) }
    h.run("overhead", "transform-bytes(1KiB)", "kotlin") { KotlinOverheadRef.transformBytes(bytes1024) }
    h.run("overhead", "transform-bytes(64KiB)", "kotlin") { KotlinOverheadRef.transformBytes(bytes65536) }
    h.run("overhead", "uppercase-ascii(16B)", "kotlin") { KotlinOverheadRef.uppercaseAscii(text16) }
    h.run("overhead", "uppercase-ascii(4KiB)", "kotlin") { KotlinOverheadRef.uppercaseAscii(text4096) }

    val watS = bench.overhead.overhead_wat.openSession(OverheadWatComponent)
    val rustS = bench.overhead.overhead_rust.openSession(OverheadRustComponent)
    val stack64kS = bench.overhead.overhead_rust_stack64k.openSession(OverheadRustStack64kComponent)
    val talcS = bench.overhead.overhead_rust_talc.openSession(OverheadRustTalcComponent)
    val lolS = bench.overhead.overhead_rust_lolalloc.openSession(OverheadRustLolallocComponent)
    val bumpS = bench.overhead.overhead_rust_bump.openSession(OverheadRustBumpComponent)

    val targets = listOf(
        OverheadTarget(
            "wat-aot",
            openSession = { bench.overhead.overhead_wat.openSession(OverheadWatComponent) },
            add = { a, b -> context(watS) { bench.overhead.overhead_wat.add(a, b) } },
            lcgSum = { s, n -> context(watS) { bench.overhead.overhead_wat.lcgSum(s, n) } },
            checksumBytes = { d -> context(watS) { bench.overhead.overhead_wat.checksumBytes(d) } },
            transformBytes = { d -> context(watS) { bench.overhead.overhead_wat.transformBytes(d) } },
            uppercaseAscii = { s -> context(watS) { bench.overhead.overhead_wat.uppercaseAscii(s) } },
        ),
        OverheadTarget(
            "rust-aot",
            openSession = { bench.overhead.overhead_rust.openSession(OverheadRustComponent) },
            add = { a, b -> context(rustS) { bench.overhead.overhead_rust.add(a, b) } },
            lcgSum = { s, n -> context(rustS) { bench.overhead.overhead_rust.lcgSum(s, n) } },
            checksumBytes = { d -> context(rustS) { bench.overhead.overhead_rust.checksumBytes(d) } },
            transformBytes = { d -> context(rustS) { bench.overhead.overhead_rust.transformBytes(d) } },
            uppercaseAscii = { s -> context(rustS) { bench.overhead.overhead_rust.uppercaseAscii(s) } },
        ),
        OverheadTarget(
            "rust-stack64k-aot",
            openSession = { bench.overhead.overhead_rust_stack64k.openSession(OverheadRustStack64kComponent) },
            add = { a, b -> context(stack64kS) { bench.overhead.overhead_rust_stack64k.add(a, b) } },
            lcgSum = { s, n -> context(stack64kS) { bench.overhead.overhead_rust_stack64k.lcgSum(s, n) } },
            checksumBytes = { d -> context(stack64kS) { bench.overhead.overhead_rust_stack64k.checksumBytes(d) } },
            transformBytes = { d -> context(stack64kS) { bench.overhead.overhead_rust_stack64k.transformBytes(d) } },
            uppercaseAscii = { s -> context(stack64kS) { bench.overhead.overhead_rust_stack64k.uppercaseAscii(s) } },
        ),
        OverheadTarget(
            "rust-talc-aot",
            openSession = { bench.overhead.overhead_rust_talc.openSession(OverheadRustTalcComponent) },
            add = { a, b -> context(talcS) { bench.overhead.overhead_rust_talc.add(a, b) } },
            lcgSum = { s, n -> context(talcS) { bench.overhead.overhead_rust_talc.lcgSum(s, n) } },
            checksumBytes = { d -> context(talcS) { bench.overhead.overhead_rust_talc.checksumBytes(d) } },
            transformBytes = { d -> context(talcS) { bench.overhead.overhead_rust_talc.transformBytes(d) } },
            uppercaseAscii = { s -> context(talcS) { bench.overhead.overhead_rust_talc.uppercaseAscii(s) } },
        ),
        OverheadTarget(
            "rust-lolalloc-aot",
            openSession = { bench.overhead.overhead_rust_lolalloc.openSession(OverheadRustLolallocComponent) },
            add = { a, b -> context(lolS) { bench.overhead.overhead_rust_lolalloc.add(a, b) } },
            lcgSum = { s, n -> context(lolS) { bench.overhead.overhead_rust_lolalloc.lcgSum(s, n) } },
            checksumBytes = { d -> context(lolS) { bench.overhead.overhead_rust_lolalloc.checksumBytes(d) } },
            transformBytes = { d -> context(lolS) { bench.overhead.overhead_rust_lolalloc.transformBytes(d) } },
            uppercaseAscii = { s -> context(lolS) { bench.overhead.overhead_rust_lolalloc.uppercaseAscii(s) } },
        ),
        OverheadTarget(
            "rust-bump-aot",
            openSession = { bench.overhead.overhead_rust_bump.openSession(OverheadRustBumpComponent) },
            add = { a, b -> context(bumpS) { bench.overhead.overhead_rust_bump.add(a, b) } },
            lcgSum = { s, n -> context(bumpS) { bench.overhead.overhead_rust_bump.lcgSum(s, n) } },
            checksumBytes = { d -> context(bumpS) { bench.overhead.overhead_rust_bump.checksumBytes(d) } },
            transformBytes = { d -> context(bumpS) { bench.overhead.overhead_rust_bump.transformBytes(d) } },
            uppercaseAscii = { s -> context(bumpS) { bench.overhead.overhead_rust_bump.uppercaseAscii(s) } },
        ),
    )

    try {
        for (t in targets) {
            h.run("overhead", "add", t.label) { t.add(1, 2) }
            h.run("overhead", "lcg-sum(1e6)", t.label) { t.lcgSum(1u, 1_000_000u) }
            h.run("overhead", "checksum-bytes(16B)", t.label) { t.checksumBytes(bytes16) }
            h.run("overhead", "checksum-bytes(1KiB)", t.label) { t.checksumBytes(bytes1024) }
            h.run("overhead", "checksum-bytes(64KiB)", t.label) { t.checksumBytes(bytes65536) }
            h.run("overhead", "transform-bytes(16B)", t.label) { t.transformBytes(bytes16) }
            h.run("overhead", "transform-bytes(1KiB)", t.label) { t.transformBytes(bytes1024) }
            h.run("overhead", "transform-bytes(64KiB)", t.label) { t.transformBytes(bytes65536) }
            h.run("overhead", "uppercase-ascii(16B)", t.label) { t.uppercaseAscii(text16) }
            h.run("overhead", "uppercase-ascii(4KiB)", t.label) { t.uppercaseAscii(text4096) }
            h.run("overhead", "open-close-session", t.label) { t.openSession().close() }
        }
    } finally {
        listOf(watS, rustS, stack64kS, talcS, lolS, bumpS).forEach { it.close() }
    }

    h.write(System.getProperty("wasm2kt.bench.outFile") ?: "overhead-calls.tsv")
}
