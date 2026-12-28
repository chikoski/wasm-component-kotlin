package wasm2kt.bench

import wasm2kt.runtime.WitWriter
import wasm2kt.runtime.aot.LinearMemory
import wasm2kt.runtime.canonical.InternalWasm2KtApi
import kotlin.random.Random

/**
 * Steady-state cost of one call on the AOT backend (Phase 2 direct DSL and Phase 1 wire layer).
 */
fun main(@Suppress("UNUSED_PARAMETER") args: Array<String>) {
    println(environment())
    val h = Harness()

    // ---- arithmetic: per-call overhead with almost no work or data
    run {
        val s = bench.arithmetic_aot.openSession(bench.arithmetic_aot.ArithmeticAotComponent)
        context(s) { h.run("call", "add(s32,s32)", "aot/dsl") { bench.arithmetic_aot.add(1, 2) } }
        s.close()
    }
    run {
        val aotBackend = bench.arithmetic.ArithmeticAotP1Component.instantiate(null)
        val args = WitWriter().apply { int(1); int(2) }
        val aotAdd = aotBackend.resolve("add")
        h.run("call", "add(s32,s32)", "aot-p1/backend") { aotBackend.invoke(aotAdd, args.toReader()) }
        aotBackend.close()
    }

    // ---- types: strings, bytes and records across the boundary
    val sizes = listOf(16, 1024, 65536)
    val payloads = sizes.associateWith { Random(it).nextBytes(it) }
    val blobAot = bench.types_aot.Blob(name = "sample", data = Random(7).nextBytes(1024), tag = 7u)
    run {
        val s = bench.types_aot.openSession(bench.types_aot.TypesAotComponent)
        context(s) {
            h.run("data", "echo-name(string 5)", "aot/dsl") { bench.types_aot.echoName("hello") }
            for (n in sizes) h.run("data", "echo-bytes(list<u8> $n)", "aot/dsl") { bench.types_aot.echoBytes(payloads.getValue(n)) }
            h.run("data", "echo-blob(record, 1 KiB)", "aot/dsl") { bench.types_aot.echoBlob(blobAot) }
        }
        s.close()
    }
    run {
        val aotBackend = bench.types.TypesAotP1Component.instantiate(null)
        val aotEchoBytes = aotBackend.resolve("echo-bytes")
        for (n in sizes) {
            val args = WitWriter().apply { bytes(payloads.getValue(n)) }
            h.run("data", "echo-bytes(list<u8> $n)", "aot-p1/backend") { aotBackend.invoke(aotEchoBytes, args.toReader()) }
        }
        aotBackend.close()
        // The value layer alone: what the wire layer does around each call.
        for (n in sizes) {
            val bytes = payloads.getValue(n)
            h.run("codec", "list<u8> $n", "wire") { WitWriter().apply { bytes(bytes) }.toReader().bytes() }
        }
    }

    // ---- heavy: real code (Rust std, regex, serde_json) where execution dominates
    val text = buildString { val r = Random(3); repeat(2000) { append(if (r.nextInt(4) == 0) "running " else "walked ") } }
    val json = buildString {
        append('[')
        repeat(200) { i -> if (i > 0) append(','); append("""{"id":$i,"name":"item-$i","tags":["a","b"],"score":${i * 0.5},"ok":${i % 2 == 0}}""") }
        append(']')
    }
    val sortInput = Random(11).nextBytes(65536)
    run {
        val s = bench.heavy_aot.openSession(bench.heavy_aot.HeavyAotComponent)
        context(s) {
            h.run("compute", "lcg-sum(n=1e6)", "aot/dsl") { bench.heavy_aot.lcgSum(1u, 1_000_000u) }
            h.run("compute", "regex-count(16 B)", "aot/dsl") { bench.heavy_aot.regexCount("[a-z]+ing", "running walking ") }
            h.run("compute", "regex-count(${text.length / 1024} KiB)", "aot/dsl") { bench.heavy_aot.regexCount("[a-z]+ing", text) }
            h.run("compute", "json-roundtrip(${json.length / 1024} KiB)", "aot/dsl") { bench.heavy_aot.jsonRoundtrip(json) }
            h.run("compute", "sort-bytes(64 KiB)", "aot/dsl") { bench.heavy_aot.sortBytes(sortInput) }
        }
        s.close()
    }

    // ---- linear-memory: 1-page sequential grow (1 -> 256 pages, 255 growths)
    run {
        @OptIn(InternalWasm2KtApi::class)
        h.run("memory", "grow(1->256,1px255)", "aot/linear-memory") {
            val mem = LinearMemory(1, 256)
            for (i in 0 until 255) {
                mem.grow(1)
            }
            mem.pages()
        }
    }

    h.write(System.getProperty("wasm2kt.bench.outFile") ?: "calls.tsv")
}
