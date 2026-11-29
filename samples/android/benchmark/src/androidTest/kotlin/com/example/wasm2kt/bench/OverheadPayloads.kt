package com.example.wasm2kt.bench

import kotlin.random.Random

/** Fixed inputs shared across pure Kotlin, WAT AOT, and Rust AOT overhead benchmarks (#212). */
object OverheadPayloads {
    val bytes16: ByteArray = Random(16).nextBytes(16)
    val bytes1024: ByteArray = Random(1024).nextBytes(1024)
    val bytes65536: ByteArray = Random(65536).nextBytes(65536)
    const val text16: String = "Hello, Wasm 123!"
    val text4096: String = "The quick brown fox jumps over 123 lazy dogs! AbCdEfGhIjKlMnOp.\n".repeat(64)
}
