package com.example.wasm2kt.bench

import kotlin.random.Random

/** Inputs shared by the benchmarks; the same as benchmarks/ on the JVM. */
object Payloads {
    val sizes = listOf(16, 1024, 65536)
    val bytes: Map<Int, ByteArray> = sizes.associateWith { Random(it).nextBytes(it) }
    val text: String = buildString { val r = Random(3); repeat(2000) { append(if (r.nextInt(4) == 0) "running " else "walked ") } }
    val json: String = buildString {
        append('[')
        repeat(200) { i -> if (i > 0) append(','); append("""{"id":$i,"name":"item-$i","tags":["a","b"],"score":${i * 0.5},"ok":${i % 2 == 0}}""") }
        append(']')
    }
    val sortInput: ByteArray = Random(11).nextBytes(65536)
}
