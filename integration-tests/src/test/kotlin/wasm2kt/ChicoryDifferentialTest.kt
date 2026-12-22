package wasm2kt

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Test
import wasm2kt.runtime.ComponentBackend
import wasm2kt.runtime.FfmWasmtimeBridge
import wasm2kt.runtime.JniWasmtimeBridge
import wasm2kt.runtime.WitHostImportDispatcher
import wasm2kt.runtime.WitReader
import wasm2kt.runtime.WitWriter
import wasm2kt.testing.JsonBackend
import wasm2kt.testing.JsonHostImports
import wasm2kt.testing.JsonWitType
import wasm2kt.testing.PlanTypes
import wasm2kt.runtime.chicory.ChicoryComponent
import java.nio.file.Path
import java.nio.file.Paths
import kotlin.test.assertEquals

internal typealias JsonImports = (String, JsonArray) -> JsonElement

/**
 * Runs identical call sequences against the Wasmtime bridge (the reference implementation) and the
 * Chicory backend, and requires identical results, including errors. Values are written as JSON and
 * converted to the binary format by the test's codec (`test-support`).
 *
 * [TypedBridgeDifferentialTest] runs the same sequences with Wasmtime's typed bridge (ADR-0016).
 */
open class ChicoryDifferentialTest {
    /** Open the Wasmtime sessions as the typed component named like the fixture (ADR-0016). */
    protected open val typedBridge: Boolean = false

    /** Drive Wasmtime through the JNI bridge instead of FFM. */
    protected open val jni: Boolean = false

    /**
     * Also run each sequence on the generic path of the same bridge library and require the very same
     * results, error messages included (the typed bridge must behave like the generic one).
     */
    protected open val compareWithGenericBridge: Boolean = false

    protected fun fixture(name: String): Path = Paths.get(requireNotNull(javaClass.getResource("/fixtures/$name.wasm")).toURI())

    private fun chicoryPlanDir(name: String): Path =
        Paths.get("runtime-chicory/src/test/resources/components/$name").toAbsolutePath()

    /** Adapts a Wasmtime FFM bridge session to [ComponentBackend] so both can be driven alike. */
    /** Adapts a Wasmtime bridge session (FFM or JNI) to [ComponentBackend] so both can be driven alike. */
    protected class WasmtimeBackend(wasm: Path, imports: WitHostImportDispatcher?, componentId: String?, private val jni: Boolean) : ComponentBackend {
        private val ffm = if (jni) null else FfmWasmtimeBridge.getDefault()
        private val session = ffm?.openSession(wasm, imports, componentId) ?: JniWasmtimeBridge.openSession(wasm, imports, componentId)

        override fun resolve(functionName: String): Int = ffm?.resolve(session, functionName) ?: JniWasmtimeBridge.resolve(session, functionName)

        override fun invoke(function: Int, args: WitReader): WitReader {
            val writer = WitWriter()
            val n = args.remaining
            if (n > 0) args.region(n) { a, off -> writer.raw(a, off, n) }
            return ffm?.invoke(session, function, writer) ?: JniWasmtimeBridge.invoke(session, function, writer)
        }

        override fun dropResource(handle: Int) = ffm?.dropResource(session, handle) ?: JniWasmtimeBridge.dropResource(session, handle)

        override fun close() = ffm?.sessionClose(session) ?: JniWasmtimeBridge.nativeSessionClose(session)
    }

    /** Host imports answered with JSON-written values (typed by the component's plan). */
    protected fun types(name: String) = PlanTypes.fromDirectory(chicoryPlanDir(name))

    protected fun wasmtime(name: String, imports: JsonImports?, typed: Boolean = typedBridge): JsonBackend {
        val types = types(name)
        val id = if (typed) name else null
        return JsonBackend(WasmtimeBackend(fixture(name), imports?.let { JsonHostImports(types, it) }, id, jni), types)
    }

    private fun chicory(name: String, imports: JsonImports?): JsonBackend {
        val types = types(name)
        return JsonBackend(ChicoryComponent.fromDirectory(chicoryPlanDir(name)).instantiate(imports?.let { JsonHostImports(types, it) }), types)
    }

    protected open fun pureJvmBackend(name: String, imports: JsonImports?): JsonBackend = chicory(name, imports)

    private class Call(val fn: String, vararg val args: JsonElement)

    private fun runBoth(name: String, imports: () -> JsonImports?, calls: List<Call>) {
        /** Each call's result, or `error: <type>: <message>`. */
        fun run(backend: JsonBackend, canonicalizeMaps: Boolean = typedBridge): List<String> = backend.use { b ->
            calls.map { c ->
                try {
                    val resultType = b.types.exportType(c.fn)?.results?.let { results ->
                        when (results.size) {
                            0 -> null
                            1 -> results[0]
                            else -> JsonWitType.Tuple(results)
                        }
                    }
                    normalize(b.invoke(c.fn, JsonArray(c.args.toList())), resultType, canonicalizeMaps).toString()
                } catch (e: Exception) {
                    System.err.println("DIFF ${b.backend.javaClass.simpleName} ${c.fn}(${c.args.joinToString()}): ${e.message}")
                    "error: ${e.javaClass.name}: ${e.message}"
                }
            }
        }
        fun outcome(r: String) = if (r.startsWith("error: ")) "error" else r
        val expected = run(wasmtime(name, imports()))
        val actual = run(pureJvmBackend(name, imports()))
        calls.forEachIndexed { i, c ->
            assertEquals(outcome(expected[i]), outcome(actual[i]), "Mismatch for ${c.fn}(${c.args.joinToString()})")
        }
        if (compareWithGenericBridge) {
            // Errors raised inside Wasmtime's call (lifting the guest's results, traps) are worded by
            // Wasmtime, differently for its dynamic (`Val`) and typed lifts; only their kind must match.
            // Everything else (results, the bridge's own errors) must be the same.
            fun comparable(r: String) = r.replace(Regex("(Wasmtime call to '[^']*' failed): .*", RegexOption.DOT_MATCHES_ALL), "$1: <Wasmtime's message>")
            val generic = run(wasmtime(name, imports(), typed = false), canonicalizeMaps = true)
            calls.forEachIndexed { i, c ->
                assertEquals(comparable(generic[i]), comparable(expected[i]), "The typed bridge differs from the generic one for ${c.fn}(${c.args.joinToString()})")
            }
        }
    }

    /**
     * Compare semantically: key order and number-vs-string spelling of large u64s may differ.
     * When [canonicalizeMaps] is true (comparing against the Rust typed bridge's `HashMap`),
     * `map<K, V>` entry arrays are reduced with last-key-wins semantics and sorted by key.
     */
    private fun normalize(e: JsonElement, type: JsonWitType? = null, canonicalizeMaps: Boolean = false): JsonElement = when {
        canonicalizeMaps && type is JsonWitType.MapOf && e is JsonArray -> {
            val collapsed = LinkedHashMap<String, Pair<JsonElement, JsonElement>>()
            for (entry in e) {
                val pair = entry.jsonArray
                val k = normalize(pair[0], type.key, true)
                val v = normalize(pair[1], type.value, true)
                collapsed[k.toString()] = k to v
            }
            JsonArray(collapsed.entries.sortedBy { it.key }.map { JsonArray(listOf(it.value.first, it.value.second)) })
        }
        type is JsonWitType.ListOf && e is JsonArray ->
            JsonArray(e.map { normalize(it, type.element, canonicalizeMaps) })
        type is JsonWitType.Tuple && e is JsonArray ->
            JsonArray(e.mapIndexed { i, el -> normalize(el, type.types.getOrNull(i), canonicalizeMaps) })
        type is JsonWitType.Record && e is JsonObject -> {
            val fieldTypes = type.fields.toMap()
            JsonObject(e.mapValues { (k, v) -> normalize(v, fieldTypes[k], canonicalizeMaps) }.toSortedMap())
        }
        type is JsonWitType.Option && e is JsonObject && e["option"]?.jsonPrimitive?.content == "some" ->
            JsonObject(
                e.mapValues { (k, v) ->
                    if (k == "value") normalize(v, type.type, canonicalizeMaps) else normalize(v, null, canonicalizeMaps)
                }.toSortedMap(),
            )
        type is JsonWitType.Option && e !is JsonNull ->
            normalize(e, type.type, canonicalizeMaps)
        type is JsonWitType.Result && e is JsonObject -> {
            val tag = e["result"]?.jsonPrimitive?.content
            val payloadType = if (tag == "ok") type.ok else type.err
            JsonObject(
                e.mapValues { (k, v) ->
                    if (k == "value") normalize(v, payloadType, canonicalizeMaps) else normalize(v, null, canonicalizeMaps)
                }.toSortedMap(),
            )
        }
        type is JsonWitType.Variant && e is JsonObject -> {
            val caseName = e["case"]?.jsonPrimitive?.content
            val payloadType = type.cases.firstOrNull { it.first == caseName }?.second
            JsonObject(
                e.mapValues { (k, v) ->
                    if (k == "value") normalize(v, payloadType, canonicalizeMaps) else normalize(v, null, canonicalizeMaps)
                }.toSortedMap(),
            )
        }
        e is JsonObject -> JsonObject(e.mapValues { normalize(it.value, null, canonicalizeMaps) }.toSortedMap())
        e is JsonArray -> JsonArray(e.map { normalize(it, null, canonicalizeMaps) })
        e is JsonPrimitive -> if (e is JsonNull) e else JsonPrimitive(e.content)
        else -> e
    }

    private fun j(text: String): JsonElement = Json.parseToJsonElement(text)

    private val envProvider: () -> JsonImports? = {
        { importSpec, args ->
            when (importSpec) {
                "example:roundtrip/env-provider@0.1.0#get-multiplier" -> JsonPrimitive(3)
                "example:roundtrip/env-provider@0.1.0#format-tag" -> JsonPrimitive("${args[0].jsonPrimitive.content}-${args[1].jsonPrimitive.content}")
                else -> error("Unexpected import: $importSpec")
            }
        }
    }

    @Test
    fun `roundtrip of records, flags, enums, variants, options, results, u64 and strings matches Wasmtime`() {
        val summaries = listOf(
            """{"count":0,"perms":0,"prio":"low"}""",
            """{"count":7,"perms":5,"prio":"medium"}""",
            """{"count":4294967295,"perms":7,"prio":"high"}""",
        )
        val actions = listOf(
            """{"case":"reset"}""",
            """{"case":"add-count","value":10}""",
            """{"case":"set-priority","value":"high"}""",
        )
        val calls = buildList {
            for (s in summaries) for (a in actions) add(Call("transform-summary", j(s), j(a)))
            for (v in listOf(0, 1, -2, -3, Int.MAX_VALUE, Int.MIN_VALUE)) add(Call("check-even", JsonPrimitive(v)))
            add(Call("ping-result", JsonPrimitive(true)))
            add(Call("ping-result", JsonPrimitive(false)))
            for (o in listOf("""{"option":"none"}""", """{"option":"some","value":{"option":"none"}}""", """{"option":"some","value":{"option":"some","value":-5}}""", "null")) {
                add(Call("nested-option", j(o)))
            }
            for (u in listOf("0", "1", "9223372036854775807", "9223372036854775813", "18446744073709551615")) add(Call("echo-u64", JsonPrimitive(u)))
            for ((p, c) in listOf("tag" to 0L, "" to 42L, "日本語🎌" to 4294967295L)) add(Call("describe-code", JsonPrimitive(p), JsonPrimitive(c)))
            for (v in listOf(0, 14, -7)) add(Call("example:roundtrip/math-api@0.1.0#scale", JsonPrimitive(v)))
            // Short and unversioned interface names stay accepted while they are unambiguous (ADR-0011).
            add(Call("math-api#scale", JsonPrimitive(3)))
            add(Call("example:roundtrip/math-api#scale", JsonPrimitive(4)))
            add(Call("scale", JsonPrimitive(5)))
            add(Call("check-even", JsonPrimitive(1), JsonPrimitive(2))) // arity error on both sides
        }
        runBoth("roundtrip", envProvider, calls)
    }

    @Test
    fun `boundary values match Wasmtime`() {
        fun bytes(n: Int) = JsonArray(List(n) { JsonPrimitive(it % 256) })
        fun str(s: String) = JsonPrimitive(s)
        val calls = buildList {
            // Empty and large lists, which the backends copy in bulk.
            for (n in listOf(0, 1, 65_536, 262_144)) {
                add(Call("echo-bytes", bytes(n)))
                add(Call("reverse-bytes", bytes(n)))
            }
            // Strings: empty, multi-byte, surrogate pairs (UTF-16 and UTF-8 lengths differ).
            for (s in listOf("", "a", "日本語", "🎌🎌", "a\u0000b", "é".repeat(10_000))) {
                add(Call("echo-name", str(s)))
                add(Call("maybe-len", str(s)))
            }
            // Chars at the edges of the scalar values; next-char of U+D7FF and U+10FFFF is not a char.
            for (cp in listOf(0, 0x7F, 0x80, 0xD7FF, 0xE000, 0xFFFF, 0x10000, 0x10FFFF)) {
                add(Call("echo-char", str(String(Character.toChars(cp)))))
                add(Call("next-char", str(String(Character.toChars(cp)))))
            }
            // Lists of options, empty and long.
            for (n in listOf(0, 1, 10_000)) {
                val v = JsonArray(List(n) { if (it % 3 == 0) JsonNull else JsonPrimitive(it - 5000) })
                add(Call("compact", v))
                add(Call("echo-optional-list", v))
            }
            add(Call("nested", j("""{"option":"some","value":{"option":"some","value":""}}""")))
            add(Call("echo-packet", j("""{"case":"bytes","value":[]}""")))
            add(Call("echo-packet", j("""{"case":"text","value":""}""")))
        }
        runBoth("types", { null }, calls)
    }

    @Test
    fun `resource lifecycle matches Wasmtime`() {
        // Both backends number host handles from 1 in creation order, so handles line up.
        val calls = listOf(
            Call("[constructor]counter", JsonPrimitive(10)), // handle 1
            Call("[method]counter.increment", JsonPrimitive(1)),
            Call("[method]counter.add", JsonPrimitive(1), JsonPrimitive(-3)),
            Call("[method]counter.get-value", JsonPrimitive(1)),
            Call("[constructor]counter", JsonPrimitive(100)), // handle 2
            Call("[static]counter.merge", JsonPrimitive(1), JsonPrimitive(2)), // consumes 2, returns 3
            Call("[method]counter.get-value", JsonPrimitive(3)),
            Call("[method]counter.get-value", JsonPrimitive(2)), // moved: error
            Call("[method]counter.get-value", JsonPrimitive(1)),
        )
        runBoth("counter", { null }, calls)
    }

    @Test
    fun `borrowing and moving the same handle in one call matches Wasmtime`() {
        val calls = listOf(
            Call("[constructor]counter", JsonPrimitive(10)), // handle 1
            // borrow + own of one handle: refused before the call starts; handle 1 stays usable
            Call("[static]counter.merge", JsonPrimitive(1), JsonPrimitive(1)),
            Call("[method]counter.get-value", JsonPrimitive(1)),
            Call("[constructor]counter", JsonPrimitive(5)),
            Call("[method]counter.get-value", JsonPrimitive(1)),
        )
        runBoth("counter", { null }, calls)
        // Matching is not enough (both could fail): the refused call must leave handle 1 usable.
        val backends = listOf(wasmtime("counter", null), pureJvmBackend("counter", null))
        for (b in backends) b.use {
            val one = JsonArray(listOf(JsonPrimitive(1)))
            assertEquals(1, it.invoke("[constructor]counter", JsonArray(listOf(JsonPrimitive(10)))).jsonPrimitive.int)
            kotlin.test.assertFailsWith<IllegalStateException> {
                it.invoke("[static]counter.merge", JsonArray(listOf(JsonPrimitive(1), JsonPrimitive(1))))
            }
            assertEquals(10, it.invoke("[method]counter.get-value", one).jsonPrimitive.int, "${it.backend.javaClass.simpleName} lost the handle")
            it.dropResource(1)
        }
    }

    private val ping: () -> JsonImports? = { { _, _ -> JsonNull } }

    private fun u(vararg v: Long) = v.map { JsonPrimitive(it) }.toTypedArray()

    /**
     * Canonical ABI validation (#18): the abi-edge fixture returns raw core values chosen by the
     * test, so each scenario makes the guest hand back something the ABI must reject. Each
     * scenario runs on a fresh instance because a trap poisons the instance (on Wasmtime 48 only
     * a core wasm trap does; see the scenario comments).
     */
    /**
     * Child components with their own memories passing strings and lists (#47): every pair of
     * string encodings goes through a fused adapter and a transcoder, including the partial
     * transcodes (a long mixed string outgrows the first destination buffer) and invalid strings.
     */
    @Test
    fun `composed components with multi-memory adapters match Wasmtime`() {
        val encodings = listOf("utf8", "utf16", "compact")
        val samples = listOf("", "hello", "é ü ÿ", "日本語", "a🎌é日", "x".repeat(3000), ("éa" + "日🎌").repeat(500))
        val strings = buildList {
            for (caller in encodings) for (callee in encodings) for (s in samples) add(Call("echo-$caller-$callee", JsonPrimitive(s)))
        }
        val lists = listOf(
            Call("sum", JsonArray((0 until 500).map { JsonPrimitive(it) })),
            Call("echo-list", JsonArray((0 until 500).map { JsonPrimitive(it * 3) })),
            Call("echo-list", JsonArray(emptyList())),
        )
        runBoth("composed-str", { null }, strings + lists)
        // An invalid string from the callee traps (and poisons, as a core trap does on both).
        for (bad in listOf("utf8", "utf16")) for (caller in encodings) {
            runBoth("composed-str", { null }, listOf(Call("bad-$bad-via-$caller"), Call("echo-utf8-utf8", JsonPrimitive("x"))))
        }
    }

    @Test
    fun `canonical ABI traps match Wasmtime`() {
        val mem = 0x10000L
        val scenarios = listOf(
            // char: surrogates and values past U+10FFFF trap
            listOf(Call("char-from", *u(0x41)), Call("char-from", *u(0x10FFFF))),
            listOf(Call("char-from", *u(0xD800))),
            listOf(Call("char-from", *u(0xDFFF))),
            listOf(Call("char-from", *u(0x110000))),
            listOf(Call("char-from", *u(0xFFFF_FFFF))),
            // discriminants out of range trap (flat and in memory)
            listOf(Call("result-from", *u(0)), Call("result-from", *u(1))),
            listOf(Call("result-from", *u(2))),
            listOf(Call("option-from", *u(0)), Call("option-from", *u(1))),
            listOf(Call("option-from", *u(2))),
            listOf(Call("option-from", *u(255))),
            // strings: invalid encodings, bounds and the length limit
            listOf(Call("string-at", *u(0x200, 5)), Call("string-at", *u(0x200, 0)), Call("string-at", *u(mem, 0))),
            listOf(Call("string-at", *u(0x100, 3))),
            listOf(Call("string-at", *u(mem - 1, 2))),
            listOf(Call("string-at", *u(mem + 1, 0))),
            listOf(Call("string-at", *u(0x200, 1L shl 28))),
            listOf(Call("string-at", *u(0xFFFF_FFFF, 2))),
            listOf(Call("utf16-at", *u(0x310, 1)), Call("utf16-at", *u(0x300, 2))),
            listOf(Call("utf16-at", *u(0x310, 2))),
            listOf(Call("utf16-at", *u(0x311, 1))), // misaligned (Wasmtime checks this since 48)
            listOf(Call("utf16-at", *u(mem - 2, 2))),
            // lists: alignment, bounds, and length * size overflow
            listOf(Call("list-at", *u(0x300, 3)), Call("list-at", *u(0x300, 0)), Call("list-at", *u(mem, 0))),
            listOf(Call("list-at", *u(0x302, 1))),
            listOf(Call("list-at", *u(mem - 8, 4))),
            listOf(Call("list-at", *u(0x300, 0x4000_0001))),
            // return pointers: alignment and bounds
            listOf(Call("string-ret", *u(0x40))),
            listOf(Call("string-ret", *u(0x42))),
            listOf(Call("string-ret", *u(mem - 4))),
            // realloc results: misaligned, out of bounds, and leaving the instance during realloc
            listOf(Call("list-len", j("[1,2,3]")), Call("set-mode", *u(0)), Call("list-len", j("[]"))),
            listOf(Call("set-mode", *u(1)), Call("list-len", j("[1,2,3]"))),
            listOf(Call("set-mode", *u(2)), Call("list-len", j("[1,2,3]"))),
            listOf(Call("set-mode", *u(3)), Call("list-len", j("[1,2,3]"))),
            listOf(Call("call-ping")),
            // Whether a trap found while lifting poisons the instance differs: Wasmtime 48 only poisons
            // after a core wasm trap, Chicory after any spec trap (ADR-0007). See
            // CanonicalAbiStrictnessTest for the Chicory side; a core trap is compared here.
            listOf(Call("set-mode", *u(3)), Call("list-len", j("[1,2,3]")), Call("char-from", *u(0x41))),
            // host-side argument errors are not traps and leave the instance usable
            listOf(Call("char-from", JsonPrimitive("x")), Call("char-from", *u(0x41))),
            // integers out of range for the WIT type are rejected, not wrapped (the bridge since #34)
            listOf(Call("char-from", *u(0x1_0000_0041)), Call("char-from", JsonPrimitive(-1)), Call("char-from", *u(0x41))),
            listOf(Call("list-len", j("[4294967296]")), Call("list-len", j("[0, 4294967295]"))),
            listOf(Call("list-len", j("[1,\"x\"]")), Call("list-len", j("[1]"))),
        )
        for (calls in scenarios) runBoth("abi-edge", ping, calls)
    }

    @Test
    fun `host import responses larger than 64 KiB cross the boundary under both backends`() {
        // The FFM bridge used to copy responses into a fixed 64 KiB buffer (#35). merge-new makes two
        // host blobs, merges them and reads the result back through the `blob.read` import, whose
        // JSON response here is about 450 KB.
        fun blobs(): JsonImports {
            val data = HashMap<Int, ByteArray>()
            var next = 1
            fun bytes(e: JsonElement) = ByteArray(e.jsonArray.size) { e.jsonArray[it].jsonPrimitive.int.toByte() }
            fun store(b: ByteArray) = next++.also { data[it] = b }
            return { importSpec, args -> when (importSpec) {
                "example:host-res/store@0.1.0#[constructor]blob" -> JsonPrimitive(store(bytes(args[0])))
                "example:host-res/store@0.1.0#[static]blob.merge" -> JsonPrimitive(store(data.getValue(args[0].jsonPrimitive.int) + data.getValue(args[1].jsonPrimitive.int)))
                "example:host-res/store@0.1.0#[method]blob.read" -> JsonArray(data.getValue(args[0].jsonPrimitive.int).map { JsonPrimitive(it.toInt() and 0xFF) })
                "example:host-res/store@0.1.0#[resource-drop]blob" -> JsonNull.also { data.remove(args[0].jsonPrimitive.int) }
                else -> error("Unexpected import: $importSpec")
            } }
        }
        fun list(n: Int, seed: Int) = JsonArray(List(n) { JsonPrimitive((it * 31 + seed) and 0xFF) })
        runBoth("host-res", ::blobs, listOf(Call("merge-new", list(60_000, 1), list(60_000, 2))))
        wasmtime("host-res", blobs()).use { b ->
            val merged = b.invoke("merge-new", JsonArray(listOf(list(60_000, 1), list(60_000, 2)))).jsonArray
            assertEquals(120_000, merged.size, "the whole response must reach the component")
        }
    }

    @Test
    fun `option payloads shaped like the tagged form and mistyped host values match Wasmtime`() {
        // #36: a bare `some` whose record has `option`/`value` fields is not a tag, and host values
        // must have the JSON type of their WIT type (no `null` or number for a string).
        val flagged = """{"option":"none","value":1,"note":"n"}"""
        runBoth(
            "types",
            { null },
            listOf(
                Call("echo-flagged", j(flagged)),
                Call("echo-flagged", j("""{"option":"some","value":$flagged}""")),
                Call("echo-flagged", j("""{"option":"none"}""")),
                Call("echo-flagged", JsonNull),
                Call("echo-name", JsonPrimitive(5)),
                Call("echo-name", j("""{"option":"some","value":null}""")),
                Call("echo-char", JsonPrimitive(65)),
                Call("echo-blob", j("""{"name":null,"data":[],"tag":null}""")),
                Call("echo-blob", j("""{"name":"ok","data":[1,2],"tag":7}""")),
            ),
        )
        pureJvmBackend("types", null).use { c ->
            val result = c.invoke("echo-flagged", JsonArray(listOf(j(flagged)))).jsonObject
            assertEquals("some", result.getValue("option").jsonPrimitive.content)
            assertEquals(j(flagged), result.getValue("value"))
        }
    }

    @Test
    fun `a long error message from a host import is reported in full`() {
        val message = "x".repeat(100_000) + "-end"
        val failing: JsonImports = { _, _ -> throw IllegalStateException(message) }
        val e = kotlin.test.assertFailsWith<IllegalStateException> {
            wasmtime("roundtrip", failing).use { b ->
                b.invoke("describe-code", JsonArray(listOf(JsonPrimitive("p"), JsonPrimitive(1))))
            }
        }
        kotlin.test.assertTrue(e.message!!.contains(message), "the host's message was cut short")
    }

    @Test
    fun `host imports see the same arguments under both backends`() {
        fun recorder(log: MutableList<String>): JsonImports = { importSpec, args ->
            log += "$importSpec(${args.joinToString { it.jsonPrimitive.int.toString() }})"
            JsonNull
        }
        val wasmtimeLog = mutableListOf<String>()
        val chicoryLog = mutableListOf<String>()
        val inputs = listOf(15 to 27, 6 to 7, Int.MAX_VALUE to 1)
        wasmtime("live_calc", recorder(wasmtimeLog)).use { b ->
            inputs.forEach { (a, c) -> b.invoke("add", JsonArray(listOf(JsonPrimitive(a), JsonPrimitive(c)))) }
        }
        pureJvmBackend("live_calc", recorder(chicoryLog)).use { b ->
            inputs.forEach { (a, c) -> b.invoke("add", JsonArray(listOf(JsonPrimitive(a), JsonPrimitive(c)))) }
        }
        assertEquals(wasmtimeLog, chicoryLog)
        assertEquals(3, chicoryLog.size)
    }

    @Test
    fun `map types match Wasmtime`() {
        val calls = listOf(
            Call("answer"),
            Call("size", j("[]")),
            Call("size", j("""[["one",1],["two",2],["three",3]]""")),
            Call("echo-str-u32", j("[]")),
            Call("echo-str-u32", j("""[["hello",1],["日本語🎌",4294967295],["",0]]""")),
            Call("echo-u32-str", j("[]")),
            Call("echo-u32-str", j("""[[0,"zero"],[42,"forty-two"],[4294967295,"max"]]""")),
            Call("echo-char-bool", j("[]")),
            Call("echo-char-bool", j("""[["a",true],["🎌",false]]""")),
            Call("echo-opt-val", j("[]")),
            Call("echo-opt-val", j("""[[-32768,null],[0,"mid"],[32767,"high"]]""")),
            Call("echo-nested", j("[]")),
            Call("echo-nested", j("""[["outer",[["b1",[1,2,255]],["empty",[]]]],["blank",[]]]""")),
            Call("dup-keys"),
        )
        runBoth("map-type", { null }, calls)
    }
}
