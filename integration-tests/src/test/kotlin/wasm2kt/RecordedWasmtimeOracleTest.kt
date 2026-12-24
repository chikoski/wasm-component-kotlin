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
import kotlinx.serialization.json.long
import org.jetbrains.kotlin.cli.common.ExitCode
import org.jetbrains.kotlin.cli.jvm.K2JVMCompiler
import org.junit.jupiter.api.Test
import wasm2kt.runtime.ComponentBackend
import wasm2kt.runtime.ComponentBackendFactory
import wasm2kt.runtime.ComponentTrapException
import wasm2kt.runtime.HostFunction
import wasm2kt.runtime.WitHostImportDispatcher
import wasm2kt.runtime.WitReader
import wasm2kt.runtime.WitWriter
import wasm2kt.testing.JsonFuncType
import wasm2kt.testing.JsonWire
import wasm2kt.testing.JsonWitType
import wasm2kt.testing.PlanTypes
import wasm2kt.tooling.ComponentCodegen
import wasm2kt.tooling.Decomposer
import wasm2kt.tooling.aot.AotComponentCodegen
import wasm2kt.tooling.aot.AotComponentCompiler
import java.io.File
import java.net.URLClassLoader
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.name
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * Executes the declarative input scenarios in `oracle/scenarios` against the AOT backend
 * and compares normalized results, host event traces, resource lifecycles, and error kinds
 * against the committed Wasmtime 48 golden outputs in `oracle/golden` (ADR-0027 Phase 1).
 *
 * Also verifies 100,000+ character host import exception message integrity on AOT and unit-tests
 * the Phase 1 normalization rules (digests, typed canonical map keys, u64 strings, signed zero / NaN).
 */
class RecordedWasmtimeOracleTest {
    private val json = Json { ignoreUnknownKeys = false }

    @Test
    fun `all recorded Wasmtime oracle scenarios match AOT`() {
        val scenariosDir = Paths.get("oracle/scenarios").toAbsolutePath()
        val goldenDir = Paths.get("oracle/golden").toAbsolutePath()
        val scenarioFiles = scenariosDir.listDirectoryEntries("*.json").sortedBy { it.name }
        assertTrue(scenarioFiles.isNotEmpty(), "Expected scenario files in $scenariosDir")

        for (scenarioFile in scenarioFiles) {
            val scenario = json.parseToJsonElement(Files.readString(scenarioFile)).jsonObject
            val goldenFile = goldenDir.resolve(scenarioFile.name)
            assertTrue(Files.exists(goldenFile), "Missing golden file $goldenFile for ${scenarioFile.name}")
            val golden = json.parseToJsonElement(Files.readString(goldenFile)).jsonObject

            val fixture = scenario.getValue("fixture").jsonPrimitive.content
            assertEquals(fixture, golden.getValue("fixture").jsonPrimitive.content, "Fixture mismatch in ${scenarioFile.name}")
            assertEquals(1, golden.getValue("schema_version").jsonPrimitive.int)

            val compiled = compileFixture(fixture)
            val expectedSessions = golden.getValue("sessions").jsonArray
            val scenarioSessions = scenario.getValue("sessions").jsonArray
            assertEquals(expectedSessions.size, scenarioSessions.size, "Session count mismatch in ${scenarioFile.name}")

            for (i in scenarioSessions.indices) {
                val spec = scenarioSessions[i].jsonObject
                val expectedSession = expectedSessions[i].jsonObject
                val sessionName = spec.getValue("name").jsonPrimitive.content
                assertEquals(sessionName, expectedSession.getValue("name").jsonPrimitive.content)

                val actualSteps = runSession(compiled, spec)
                val expectedSteps = expectedSession.getValue("steps").jsonArray
                assertEquals(
                    expectedSteps.size,
                    actualSteps.size,
                    "Step count mismatch in ${scenarioFile.name} session '$sessionName'",
                )

                for (s in expectedSteps.indices) {
                    val expectedStep = expectedSteps[s].jsonObject
                    val actualStep = actualSteps[s].jsonObject
                    val excludeReason = expectedStep["exclude_reason"]?.jsonPrimitive?.content
                    if (excludeReason == ADR_0007_POST_LIFT_TRAP_POISON) {
                        // Known ADR-0007 difference: Wasmtime 48 does not poison after a lift trap,
                        // whereas AOT follows the spec `trap_if` and poisons the instance.
                        assertEquals(
                            "guest_trap",
                            actualStep.getValue("kind").jsonPrimitive.content,
                            "Expected AOT to stay poisoned after lift trap in ${scenarioFile.name}/$sessionName step $s",
                        )
                        assertEquals(
                            true,
                            actualStep.getValue("poisoned").jsonPrimitive.boolean,
                            "Expected poisoned=true on AOT in ${scenarioFile.name}/$sessionName step $s",
                        )
                        continue
                    }
                    if (expectedStep.getValue("kind").jsonPrimitive.content == "guest_trap" &&
                        expectedStep["poisoned"]?.jsonPrimitive?.boolean == false &&
                        actualStep.getValue("kind").jsonPrimitive.content == "guest_trap" &&
                        actualStep["poisoned"]?.jsonPrimitive?.boolean == true
                    ) {
                        // Known ADR-0007 difference: Wasmtime 48 reports poisoned=false for lift-time
                        // traps, whereas AOT follows the spec `trap_if` and always poisons on traps.
                        assertEquals(
                            JsonObject(expectedStep - "poisoned"),
                            JsonObject(actualStep - "poisoned"),
                            "Oracle mismatch (excluding ADR-0007 lift-trap poison flag) in ${scenarioFile.name} session '$sessionName' step $s",
                        )
                        continue
                    }
                    assertEquals(
                        expectedStep,
                        actualStep,
                        "Oracle mismatch in ${scenarioFile.name} session '$sessionName' step $s",
                    )
                }
            }
        }
    }

    @Test
    fun `a long error message from a host import is reported in full on AOT`() {
        val message = "x".repeat(100_000) + "-end"
        val compiled = compileFixture("roundtrip")
        val dispatcher = object : WitHostImportDispatcher {
            override fun hostFunction(key: String): HostFunction? = HostFunction { _, _ ->
                throw IllegalStateException(message)
            }
        }
        val thrown = assertFailsWith<IllegalStateException> {
            compiled.factory.instantiate(dispatcher).use { backend ->
                val fn = backend.resolve("describe-code")
                val writer = WitWriter().apply {
                    string("p")
                    int(1)
                }
                backend.invoke(fn, writer.toReader())
            }
        }
        assertEquals(message, thrown.message, "The host exception message was truncated or altered on AOT")
    }

    @Test
    fun `normalization rules match Rust oracle specification`() {
        // Signed zero and canonical NaN rules.
        assertEquals("0x00000000", OracleNormalizer.formatF32(0.0f).getValue("bits").jsonPrimitive.content)
        assertEquals("0x80000000", OracleNormalizer.formatF32(-0.0f).getValue("bits").jsonPrimitive.content)
        assertEquals("0x7f800000", OracleNormalizer.formatF32(Float.POSITIVE_INFINITY).getValue("bits").jsonPrimitive.content)
        assertEquals("0xff800000", OracleNormalizer.formatF32(Float.NEGATIVE_INFINITY).getValue("bits").jsonPrimitive.content)
        assertEquals(
            "0x7fc00000",
            OracleNormalizer.formatF32(Float.fromBits(0x7fc0_1234)).getValue("bits").jsonPrimitive.content,
        )
        assertEquals(
            "0x7fc00000",
            OracleNormalizer.formatF32(Float.fromBits(0xffc0_9999.toInt())).getValue("bits").jsonPrimitive.content,
        )

        assertEquals("0x0000000000000000", OracleNormalizer.formatF64(0.0).getValue("bits").jsonPrimitive.content)
        assertEquals("0x8000000000000000", OracleNormalizer.formatF64(-0.0).getValue("bits").jsonPrimitive.content)
        assertEquals("0x7ff0000000000000", OracleNormalizer.formatF64(Double.POSITIVE_INFINITY).getValue("bits").jsonPrimitive.content)
        assertEquals("0xfff0000000000000", OracleNormalizer.formatF64(Double.NEGATIVE_INFINITY).getValue("bits").jsonPrimitive.content)
        assertEquals(
            "0x7ff8000000000000",
            OracleNormalizer.formatF64(Double.fromBits(0x7ff8_1234_5678_9abcL)).getValue("bits").jsonPrimitive.content,
        )
        assertEquals(
            "0x7ff8000000000000",
            OracleNormalizer.formatF64(Double.fromBits(0xfff8_0000_0000_0001uL.toLong())).getValue("bits").jsonPrimitive.content,
        )

        // Large bytes digest threshold (1024 inline, 1025 digested).
        val smallBytes = ByteArray(1024) { (it and 0xFF).toByte() }
        assertTrue(OracleNormalizer.normalizeBytes(smallBytes) is JsonArray)
        val largeBytes = ByteArray(1025) { (it and 0xFF).toByte() }
        val digest = OracleNormalizer.normalizeBytes(largeBytes).jsonObject.getValue("\$digest").jsonObject
        assertEquals("bytes", digest.getValue("kind").jsonPrimitive.content)
        assertEquals(1025, digest.getValue("length").jsonPrimitive.int)
        assertEquals(16, digest.getValue("head").jsonArray.size)
        assertEquals(16, digest.getValue("tail").jsonArray.size)
        assertEquals(OracleNormalizer.sha256Hex(largeBytes), digest.getValue("sha256").jsonPrimitive.content)

        // Typed canonical map keys sort stably and preserve duplicate keys in wire order.
        val mapType = JsonWitType.MapOf(JsonWitType.Primitive("string"), JsonWitType.Primitive("u32"))
        val writer = WitWriter().apply {
            length(3)
            string("a"); int(1)
            string("b"); int(2)
            string("a"); int(99)
        }
        val normalizedMap = OracleNormalizer.readAndNormalize(mapType, writer.toReader()).jsonObject.getValue("\$map").jsonArray
        assertEquals(3, normalizedMap.size)
        assertEquals("string:0100000061", normalizedMap[0].jsonObject.getValue("key_id").jsonPrimitive.content)
        assertEquals(1, normalizedMap[0].jsonObject.getValue("value").jsonPrimitive.int)
        assertEquals("string:0100000061", normalizedMap[1].jsonObject.getValue("key_id").jsonPrimitive.content)
        assertEquals(99, normalizedMap[1].jsonObject.getValue("value").jsonPrimitive.int)
        assertEquals("string:0100000062", normalizedMap[2].jsonObject.getValue("key_id").jsonPrimitive.content)
        assertEquals(2, normalizedMap[2].jsonObject.getValue("value").jsonPrimitive.int)

        // u64 is always formatted as decimal string.
        val u64Writer = WitWriter().apply { long(ULong.MAX_VALUE.toLong()) }
        val u64Json = OracleNormalizer.readAndNormalize(JsonWitType.Primitive("u64"), u64Writer.toReader()).jsonPrimitive
        assertTrue(u64Json.isString)
        assertEquals("18446744073709551615", u64Json.content)
    }

    private fun runSession(compiled: CompiledFixture, spec: JsonObject): List<JsonObject> {
        val mock = HostMock(spec.getValue("host_mock").jsonObject, compiled.types)
        val steps = spec.getValue("steps").jsonArray
        val results = ArrayList<JsonObject>(steps.size)
        val backend = compiled.factory.instantiate(mock.dispatcher())
        backend.use { b ->
            for (stepEl in steps) {
                mock.resetStep()
                val step = stepEl.jsonObject
                val op = step.getValue("op").jsonPrimitive.content
                val excludeReason = step["exclude_reason"]?.jsonPrimitive?.content
                val record = when (op) {
                    "resolve" -> runResolve(b, step.getValue("fn").jsonPrimitive.content)
                    "drop-resource" -> runDropResource(b, step.getValue("handle").jsonPrimitive.int, mock, excludeReason)
                    "invoke" -> runInvoke(
                        b,
                        compiled.types,
                        step.getValue("fn").jsonPrimitive.content,
                        step["args"]?.jsonArray ?: JsonArray(emptyList()),
                        mock,
                        excludeReason,
                    )
                    else -> error("Unknown step op '$op'")
                }
                results += record
            }
        }
        return results
    }

    private fun runResolve(backend: ComponentBackend, funcSpec: String): JsonObject =
        try {
            backend.resolve(funcSpec)
            // Return canonicalized export name? Resolve in AOT returns an Int index only.
            // Confirm canonical string via PlanTypes matching ADR-0011.
            error("Unexpected resolve success for '$funcSpec'")
        } catch (e: IllegalArgumentException) {
            val reason = if ("ambiguous" in (e.message ?: "")) "ambiguous" else "not_found"
            makeStepResult(
                op = "resolve",
                func = funcSpec,
                kind = "resolve_error",
                poisoned = false,
                extra = mapOf("reason" to JsonPrimitive(reason)),
                hostEvents = emptyList(),
                excludeReason = null,
            )
        }

    private fun runDropResource(
        backend: ComponentBackend,
        handle: Int,
        mock: HostMock,
        excludeReason: String?,
    ): JsonObject =
        try {
            backend.dropResource(handle)
            makeStepResult(
                op = "drop-resource",
                func = null,
                kind = "ok",
                poisoned = false,
                extra = mapOf("handle" to JsonPrimitive(handle), "value" to JsonNull),
                hostEvents = mock.drainEvents(),
                excludeReason = excludeReason,
            )
        } catch (e: ComponentTrapException) {
            makeStepResult(
                op = "drop-resource",
                func = null,
                kind = "guest_trap",
                poisoned = true,
                extra = mapOf("handle" to JsonPrimitive(handle)),
                hostEvents = mock.drainEvents(),
                excludeReason = excludeReason,
            )
        } catch (_: IllegalArgumentException) {
            makeStepResult(
                op = "drop-resource",
                func = null,
                kind = "host_arg_error",
                poisoned = false,
                extra = mapOf("handle" to JsonPrimitive(handle)),
                hostEvents = mock.drainEvents(),
                excludeReason = excludeReason,
            )
        } catch (_: IllegalStateException) {
            makeStepResult(
                op = "drop-resource",
                func = null,
                kind = "host_arg_error",
                poisoned = false,
                extra = mapOf("handle" to JsonPrimitive(handle)),
                hostEvents = mock.drainEvents(),
                excludeReason = excludeReason,
            )
        }

    private fun runInvoke(
        backend: ComponentBackend,
        types: PlanTypes,
        funcSpec: String,
        rawArgs: JsonArray,
        mock: HostMock,
        excludeReason: String?,
    ): JsonObject {
        val fnIndex = try {
            backend.resolve(funcSpec)
        } catch (_: ComponentTrapException) {
            return makeStepResult(
                op = "invoke",
                func = funcSpec,
                kind = "guest_trap",
                poisoned = true,
                extra = emptyMap(),
                hostEvents = emptyList(),
                excludeReason = excludeReason,
            )
        } catch (e: IllegalArgumentException) {
            val reason = if ("ambiguous" in (e.message ?: "")) "ambiguous" else "not_found"
            return makeStepResult(
                op = "invoke",
                func = funcSpec,
                kind = "resolve_error",
                poisoned = false,
                extra = mapOf("reason" to JsonPrimitive(reason)),
                hostEvents = emptyList(),
                excludeReason = excludeReason,
            )
        }

        val funcType = types.exportType(funcSpec)
            ?: error("Missing export type for '$funcSpec' in plan.json")

        if (rawArgs.size != funcType.params.size) {
            return makeStepResult(
                op = "invoke",
                func = funcSpec,
                kind = "arg_count_mismatch",
                poisoned = false,
                extra = emptyMap(),
                hostEvents = emptyList(),
                excludeReason = excludeReason,
            )
        }

        val argsWriter = try {
            val expanded = JsonArray(rawArgs.map { expandValue(it) })
            JsonWire.writeArgs(expanded, funcType)
        } catch (_: IllegalArgumentException) {
            return makeStepResult(
                op = "invoke",
                func = funcSpec,
                kind = "host_arg_error",
                poisoned = false,
                extra = emptyMap(),
                hostEvents = emptyList(),
                excludeReason = excludeReason,
            )
        }

        return try {
            val reader = backend.invoke(fnIndex, argsWriter.toReader())
            val value = OracleNormalizer.readResults(funcType, reader)
            makeStepResult(
                op = "invoke",
                func = funcSpec,
                kind = "ok",
                poisoned = false,
                extra = mapOf("value" to value),
                hostEvents = mock.drainEvents(),
                excludeReason = excludeReason,
            )
        } catch (e: ComponentTrapException) {
            makeStepResult(
                op = "invoke",
                func = funcSpec,
                kind = "guest_trap",
                poisoned = true,
                extra = emptyMap(),
                hostEvents = mock.drainEvents(),
                excludeReason = excludeReason,
            )
        } catch (e: IllegalArgumentException) {
            makeStepResult(
                op = "invoke",
                func = funcSpec,
                kind = "host_arg_error",
                poisoned = false,
                extra = emptyMap(),
                hostEvents = mock.drainEvents(),
                excludeReason = excludeReason,
            )
        } catch (e: IllegalStateException) {
            val msg = e.message.orEmpty()
            val lastExc = mock.consumeLastException()
            when {
                lastExc != null -> makeStepResult(
                    op = "invoke",
                    func = funcSpec,
                    kind = "host_import_exception",
                    poisoned = true,
                    extra = mapOf("exception_type" to JsonPrimitive(lastExc)),
                    hostEvents = mock.drainEvents(),
                    excludeReason = excludeReason,
                )
                "is moved in this call" in msg || "while it is borrowed by the same call" in msg -> makeStepResult(
                    op = "invoke",
                    func = funcSpec,
                    kind = "duplicate_borrow_own",
                    poisoned = false,
                    extra = emptyMap(),
                    hostEvents = mock.drainEvents(),
                    excludeReason = excludeReason,
                )
                else -> makeStepResult(
                    op = "invoke",
                    func = funcSpec,
                    kind = "host_arg_error",
                    poisoned = false,
                    extra = emptyMap(),
                    hostEvents = mock.drainEvents(),
                    excludeReason = excludeReason,
                )
            }
        } catch (e: Throwable) {
            val lastExc = mock.consumeLastException()
            if (lastExc != null) {
                makeStepResult(
                    op = "invoke",
                    func = funcSpec,
                    kind = "host_import_exception",
                    poisoned = true,
                    extra = mapOf("exception_type" to JsonPrimitive(lastExc)),
                    hostEvents = mock.drainEvents(),
                    excludeReason = excludeReason,
                )
            } else {
                throw e
            }
        }
    }

    private fun makeStepResult(
        op: String,
        func: String?,
        kind: String,
        poisoned: Boolean?,
        extra: Map<String, JsonElement>,
        hostEvents: List<String>,
        excludeReason: String?,
    ): JsonObject = JsonObject(
        buildMap {
            put("op", JsonPrimitive(op))
            if (func != null) put("fn", JsonPrimitive(func))
            put("kind", JsonPrimitive(kind))
            if (poisoned != null) put("poisoned", JsonPrimitive(poisoned))
            putAll(extra)
            if (hostEvents.isNotEmpty()) {
                put("host_events", JsonArray(hostEvents.map { JsonPrimitive(it) }))
            }
            if (excludeReason != null) {
                put("exclude_reason", JsonPrimitive(excludeReason))
            }
        },
    )

    private fun expandValue(v: JsonElement): JsonElement = when (v) {
        is JsonObject -> {
            val gen = v["\$gen"]?.jsonPrimitive?.content
            if (gen != null) {
                when (gen) {
                    "byte-seq" -> {
                        val len = v.getValue("len").jsonPrimitive.int
                        val mul = v["mul"]?.jsonPrimitive?.int ?: 1
                        val add = v["add"]?.jsonPrimitive?.int ?: 0
                        JsonArray(List(len) { i -> JsonPrimitive(((i * mul) + add) and 0xFF) })
                    }
                    "opt-s32-seq" -> {
                        val len = v.getValue("len").jsonPrimitive.int
                        val noneEvery = v["noneEvery"]?.jsonPrimitive?.int ?: 3
                        val offset = v["offset"]?.jsonPrimitive?.int ?: 0
                        JsonArray(List(len) { i -> if (i % noneEvery == 0) JsonNull else JsonPrimitive(i + offset) })
                    }
                    "u32-seq" -> {
                        val len = v.getValue("len").jsonPrimitive.int
                        val mul = v["mul"]?.jsonPrimitive?.long ?: 1L
                        val add = v["add"]?.jsonPrimitive?.long ?: 0L
                        JsonArray(List(len) { i -> JsonPrimitive(i.toLong() * mul + add) })
                    }
                    "repeat-str" -> {
                        val text = v.getValue("text").jsonPrimitive.content
                        val count = v.getValue("count").jsonPrimitive.int
                        JsonPrimitive(text.repeat(count))
                    }
                    "char" -> {
                        val cp = v.getValue("cp").jsonPrimitive.int
                        JsonPrimitive(String(Character.toChars(cp)))
                    }
                    else -> error("Unknown \$gen kind '$gen'")
                }
            } else {
                JsonObject(v.mapValues { expandValue(it.value) })
            }
        }
        is JsonArray -> JsonArray(v.map { expandValue(it) })
        else -> v
    }

    /** Common mock protocol matching `oracle/src/runner.rs`. */
    private class HostMock(spec: JsonObject, private val types: PlanTypes) {
        private val kind = spec.getValue("kind").jsonPrimitive.content
        private val failExceptionType = spec["exception_type"]?.jsonPrimitive?.content
        private val failMessage = spec["message"]?.jsonPrimitive?.content

        private val events = mutableListOf<String>()
        private var lastException: String? = null
        private var nextHostObjId = 1
        private val blobs = HashMap<Int, ByteArray>()
        private val tickets = HashMap<Int, UInt>()
        private val tallies = HashMap<Int, UInt>()

        fun resetStep() {
            events.clear()
            lastException = null
        }

        fun drainEvents(): List<String> = events.toList().also { events.clear() }

        fun consumeLastException(): String? = lastException.also { lastException = null }

        fun dispatcher(): WitHostImportDispatcher? {
            if (kind == "none") return null
            return object : WitHostImportDispatcher {
                override fun hostFunction(key: String): HostFunction? = when (kind) {
                    "env-provider" -> HostFunction { args, results ->
                        when (key) {
                            "example:roundtrip/env-provider@0.1.0#get-multiplier" -> {
                                events += "get-multiplier"
                                results.int(3)
                            }
                            "example:roundtrip/env-provider@0.1.0#format-tag" -> {
                                val prefix = args.string()
                                val code = args.int().toUInt()
                                events += "format-tag($prefix,$code)"
                                results.string("$prefix-$code")
                            }
                            else -> error("Unexpected import in env-provider: $key")
                        }
                    }
                    "record-only" -> HostFunction { args, _ ->
                        val fnType = types.importType(key) ?: error("Missing import type for $key")
                        val formatted = fnType.params.map { p ->
                            when (val el = JsonWire.read(p, args)) {
                                is JsonPrimitive -> el.content
                                else -> el.toString()
                            }
                        }
                        events += "$key(${formatted.joinToString(", ")})"
                    }
                    "ping" -> HostFunction { _, _ ->
                        events += "ping"
                    }
                    "fail-import" -> HostFunction { _, _ ->
                        val excType = failExceptionType ?: "IllegalStateException"
                        val msg = failMessage ?: "simulated host import failure"
                        events += "import-exception:$key:$excType"
                        lastException = excType
                        when (excType) {
                            "IllegalStateException" -> throw IllegalStateException(msg)
                            "IllegalArgumentException" -> throw IllegalArgumentException(msg)
                            else -> throw RuntimeException(msg)
                        }
                    }
                    "host-res-store" -> hostResStoreFunction(key)
                    "same-name-host" -> sameNameHostFunction(key)
                    else -> error("Unknown host_mock kind '$kind'")
                }
            }
        }

        private fun hostResStoreFunction(key: String): HostFunction = HostFunction { args, results ->
            when (key) {
                "example:host-res/store@0.1.0#[constructor]blob" -> {
                    val data = args.readByteArray()
                    val id = nextHostObjId++
                    events += "new:$id:${data.size}"
                    blobs[id] = data
                    results.int(id)
                }
                "example:host-res/store@0.1.0#[method]blob.size" -> {
                    val rep = args.int()
                    val data = blobs.getValue(rep)
                    events += "size:$rep"
                    results.int(data.size)
                }
                "example:host-res/store@0.1.0#[method]blob.append" -> {
                    val rep = args.int()
                    val extra = args.readByteArray()
                    events += "append:$rep:${extra.size}"
                    blobs[rep] = blobs.getValue(rep) + extra
                }
                "example:host-res/store@0.1.0#[method]blob.read" -> {
                    val rep = args.int()
                    val data = blobs.getValue(rep)
                    events += "read:$rep:${data.size}"
                    results.bytes(data)
                }
                "example:host-res/store@0.1.0#[static]blob.merge" -> {
                    val aRep = args.int()
                    val bRep = args.int()
                    val aData = blobs.getValue(aRep)
                    val bData = blobs.remove(bRep) ?: error("Missing blob b=$bRep")
                    val newId = nextHostObjId++
                    events += "merge:$aRep+$bRep->$newId"
                    events += "drop:$bRep"
                    blobs[newId] = aData + bData
                    results.int(newId)
                }
                "example:host-res/store@0.1.0#[resource-drop]blob" -> {
                    val rep = args.int()
                    blobs.remove(rep)
                    events += "drop:$rep"
                }
                "example:host-res/store@0.1.0#log" -> {
                    val msg = args.string()
                    events += "log:$msg"
                }
                "example:host-res/store@0.1.0#find" -> {
                    val name = args.string()
                    if (name == "none") {
                        events += "find:none:miss"
                        results.bool(false)
                    } else {
                        val id = nextHostObjId++
                        events += "find:$name:hit:$id"
                        blobs[id] = name.toByteArray(Charsets.UTF_8)
                        results.bool(true)
                        results.int(id)
                    }
                }
                "[constructor]ticket" -> {
                    val value = args.int().toUInt()
                    val id = nextHostObjId++
                    events += "new-ticket:$id:$value"
                    tickets[id] = value
                    results.int(id)
                }
                "[method]ticket.id" -> {
                    val rep = args.int()
                    val value = tickets.getValue(rep)
                    events += "ticket-id:$rep:$value"
                    results.int(value.toInt())
                }
                "[resource-drop]ticket" -> {
                    val rep = args.int()
                    tickets.remove(rep)
                    events += "drop-ticket:$rep"
                }
                else -> error("Unexpected import in host-res-store: $key")
            }
        }

        private fun sameNameHostFunction(key: String): HostFunction = HostFunction { args, results ->
            when (key) {
                "example:http/types@0.1.0#[constructor]tally" -> {
                    val start = args.int().toUInt()
                    val id = nextHostObjId++
                    events += "new-tally:$id:$start"
                    tallies[id] = start
                    results.int(id)
                }
                "example:http/types@0.1.0#[method]tally.get" -> {
                    val rep = args.int()
                    val next = tallies.getValue(rep) + 10u
                    tallies[rep] = next
                    events += "tally-get:$rep:$next"
                    results.int(next.toInt())
                }
                "example:http/types@0.1.0#[resource-drop]tally" -> {
                    val rep = args.int()
                    tallies.remove(rep)
                    events += "drop-tally:$rep"
                }
                "example:http/types@0.1.0#describe" -> {
                    val code = args.int().toUInt()
                    events += "http-describe:$code"
                    results.string("host-http:$code")
                }
                "example:fs/types@0.1.0#describe" -> {
                    val tag = args.byte().toInt() and 0xFF
                    val text = when (tag) {
                        0 -> {
                            val s = args.string()
                            events += "fs-describe:missing:$s"
                            "host-fs:missing:$s"
                        }
                        1 -> {
                            events += "fs-describe:denied"
                            "host-fs:denied"
                        }
                        else -> error("Unexpected fs error-code discriminant $tag")
                    }
                    results.string(text)
                }
                else -> error("Unexpected import in same-name-host: $key")
            }
        }

        private fun WitReader.readByteArray(): ByteArray {
            val len = length()
            return ByteArray(len) { byte() }
        }

        private fun WitWriter.bytes(data: ByteArray) {
            length(data.size)
            raw(data, 0, data.size)
        }
    }

    /** Phase 1 normalization rules matching `oracle/src/normalize.rs` and `oracle/README.md`. */
    internal object OracleNormalizer {
        const val BYTES_DIGEST_THRESHOLD = 1024
        const val BYTES_SAMPLE_LEN = 16
        const val LIST_DIGEST_THRESHOLD = 256
        const val LIST_SAMPLE_LEN = 8
        const val STRING_DIGEST_THRESHOLD_BYTES = 1024
        const val STRING_SAMPLE_CHARS = 32
        const val CANONICAL_F32_NAN_BITS = 0x7FC0_0000
        const val CANONICAL_F64_NAN_BITS = 0x7FF8_0000_0000_0000L

        fun sha256Hex(bytes: ByteArray): String =
            MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

        fun canonicalF32Bits(v: Float): Int = if (v.isNaN()) CANONICAL_F32_NAN_BITS else v.toRawBits()

        fun canonicalF64Bits(v: Double): Long = if (v.isNaN()) CANONICAL_F64_NAN_BITS else v.toRawBits()

        fun formatF32(v: Float): JsonObject {
            val bits = canonicalF32Bits(v)
            val display = when {
                v.isNaN() -> "NaN"
                v.isInfinite() -> if (v < 0f) "-Infinity" else "Infinity"
                bits == 0x8000_0000.toInt() -> "-0.0"
                bits == 0x0000_0000 -> "0.0"
                else -> v.toString()
            }
            return JsonObject(
                mapOf(
                    "\$f32" to JsonPrimitive(display),
                    "bits" to JsonPrimitive("0x" + bits.toUInt().toString(16).padStart(8, '0')),
                ),
            )
        }

        fun formatF64(v: Double): JsonObject {
            val bits = canonicalF64Bits(v)
            val display = when {
                v.isNaN() -> "NaN"
                v.isInfinite() -> if (v < 0.0) "-Infinity" else "Infinity"
                bits == Long.MIN_VALUE -> "-0.0"
                bits == 0L -> "0.0"
                else -> v.toString()
            }
            return JsonObject(
                mapOf(
                    "\$f64" to JsonPrimitive(display),
                    "bits" to JsonPrimitive("0x" + bits.toULong().toString(16).padStart(16, '0')),
                ),
            )
        }

        fun readResults(type: JsonFuncType, r: WitReader): JsonElement {
            val values = type.results.map { readAndNormalize(it, r) }
            r.requireEnd()
            return when (values.size) {
                0 -> JsonNull
                1 -> values[0]
                else -> JsonArray(values)
            }
        }

        fun readAndNormalize(type: JsonWitType, r: WitReader): JsonElement = when (type) {
            is JsonWitType.Primitive -> when (type.name) {
                "bool" -> JsonPrimitive(r.bool())
                "s8" -> JsonPrimitive(r.byte().toInt())
                "u8" -> JsonPrimitive(r.byte().toInt() and 0xFF)
                "s16" -> JsonPrimitive(r.short().toInt())
                "u16" -> JsonPrimitive(r.short().toInt() and 0xFFFF)
                "s32" -> JsonPrimitive(r.int())
                "u32" -> JsonPrimitive(r.int().toLong() and 0xFFFF_FFFFL)
                "s64" -> JsonPrimitive(r.long())
                "u64" -> JsonPrimitive(r.long().toULong().toString())
                "f32" -> formatF32(r.float())
                "f64" -> formatF64(r.double())
                "char" -> JsonPrimitive(String(Character.toChars(r.codePoint())))
                "string" -> normalizeString(r.string())
                else -> error("Unsupported primitive '${type.name}'")
            }
            is JsonWitType.ListOf -> {
                val len = r.length()
                val elemType = type.element
                if (elemType is JsonWitType.Primitive && elemType.name == "u8") {
                    val raw = ByteArray(len) { r.byte() }
                    normalizeBytes(raw)
                } else if (len > LIST_DIGEST_THRESHOLD) {
                    val canonical = WitWriter()
                    canonical.length(len)
                    val head = ArrayList<JsonElement>(LIST_SAMPLE_LEN)
                    val tailRing = ArrayDeque<JsonElement>(LIST_SAMPLE_LEN)
                    repeat(len) { idx ->
                        val elem = readCopyAndNormalize(type.element, r, canonical)
                        if (idx < LIST_SAMPLE_LEN) head += elem
                        if (tailRing.size == LIST_SAMPLE_LEN) tailRing.removeFirst()
                        tailRing.addLast(elem)
                    }
                    JsonObject(
                        mapOf(
                            "\$digest" to JsonObject(
                                mapOf(
                                    "kind" to JsonPrimitive("list"),
                                    "length" to JsonPrimitive(len),
                                    "sha256" to JsonPrimitive(sha256Hex(canonical.toByteArray())),
                                    "head" to JsonArray(head),
                                    "tail" to JsonArray(tailRing.toList()),
                                ),
                            ),
                        ),
                    )
                } else {
                    JsonArray(List(len) { readAndNormalize(type.element, r) })
                }
            }
            is JsonWitType.MapOf -> {
                val len = r.length()
                val tag = typeTag(type.key)
                val keyed = ArrayList<Pair<String, JsonObject>>(len)
                repeat(len) {
                    val keyBuf = WitWriter()
                    val nk = readCopyAndNormalize(type.key, r, keyBuf)
                    val nv = readAndNormalize(type.value, r)
                    val keyHex = keyBuf.toByteArray().joinToString("") { "%02x".format(it) }
                    val keyId = "$tag:$keyHex"
                    keyed += keyId to JsonObject(
                        mapOf(
                            "key_id" to JsonPrimitive(keyId),
                            "key" to nk,
                            "value" to nv,
                        ),
                    )
                }
                // Stable sort preserves wire order of duplicate keys.
                keyed.sortBy { it.first }
                JsonObject(mapOf("\$map" to JsonArray(keyed.map { it.second })))
            }
            is JsonWitType.Record -> {
                val entries = type.fields.map { (name, ft) -> name to readAndNormalize(ft, r) }.sortedBy { it.first }
                JsonObject(entries.toMap(LinkedHashMap()))
            }
            is JsonWitType.Tuple -> JsonArray(type.types.map { readAndNormalize(it, r) })
            is JsonWitType.Enum -> JsonPrimitive(type.names[readDiscriminant(type.names.size, r)])
            is JsonWitType.Variant -> {
                val (name, payload) = type.cases[readDiscriminant(type.cases.size, r)]
                JsonObject(
                    mapOf(
                        "case" to JsonPrimitive(name),
                        "value" to (payload?.let { readAndNormalize(it, r) } ?: JsonNull),
                    ),
                )
            }
            is JsonWitType.Option ->
                if (r.bool()) {
                    JsonObject(mapOf("option" to JsonPrimitive("some"), "value" to readAndNormalize(type.type, r)))
                } else {
                    JsonObject(mapOf("option" to JsonPrimitive("none")))
                }
            is JsonWitType.Result ->
                if (r.bool()) {
                    JsonObject(
                        mapOf(
                            "result" to JsonPrimitive("err"),
                            "error" to (type.err?.let { readAndNormalize(it, r) } ?: JsonNull),
                        ),
                    )
                } else {
                    JsonObject(
                        mapOf(
                            "result" to JsonPrimitive("ok"),
                            "value" to (type.ok?.let { readAndNormalize(it, r) } ?: JsonNull),
                        ),
                    )
                }
            is JsonWitType.Flags -> {
                val count = type.names.size
                val words = when (count) {
                    0 -> IntArray(0)
                    in 1..8 -> intArrayOf(r.byte().toInt() and 0xFF)
                    in 9..16 -> intArrayOf(r.short().toInt() and 0xFFFF)
                    else -> IntArray((count + 31) / 32) { r.int() }
                }
                val active = type.names.filterIndexed { i, _ -> (words[i / 32] and (1 shl (i % 32))) != 0 }.sorted()
                JsonArray(active.map { JsonPrimitive(it) })
            }
            is JsonWitType.Handle -> JsonPrimitive(r.int())
        }

        private fun readCopyAndNormalize(type: JsonWitType, r: WitReader, out: WitWriter): JsonElement = when (type) {
            is JsonWitType.Primitive -> when (type.name) {
                "bool" -> r.bool().also { out.bool(it) }.let { JsonPrimitive(it) }
                "s8" -> r.byte().also { out.byte(it.toInt()) }.let { JsonPrimitive(it.toInt()) }
                "u8" -> r.byte().also { out.byte(it.toInt()) }.let { JsonPrimitive(it.toInt() and 0xFF) }
                "s16" -> r.short().also { out.short(it.toInt()) }.let { JsonPrimitive(it.toInt()) }
                "u16" -> r.short().also { out.short(it.toInt()) }.let { JsonPrimitive(it.toInt() and 0xFFFF) }
                "s32" -> r.int().also { out.int(it) }.let { JsonPrimitive(it) }
                "u32" -> r.int().also { out.int(it) }.let { JsonPrimitive(it.toLong() and 0xFFFF_FFFFL) }
                "s64" -> r.long().also { out.long(it) }.let { JsonPrimitive(it) }
                "u64" -> r.long().also { out.long(it) }.let { JsonPrimitive(it.toULong().toString()) }
                "f32" -> r.float().let {
                    out.int(canonicalF32Bits(it))
                    formatF32(it)
                }
                "f64" -> r.double().let {
                    out.long(canonicalF64Bits(it))
                    formatF64(it)
                }
                "char" -> r.codePoint().also { out.codePoint(it) }.let { JsonPrimitive(String(Character.toChars(it))) }
                "string" -> r.string().also { out.string(it) }.let { normalizeString(it) }
                else -> error("Unsupported primitive '${type.name}'")
            }
            is JsonWitType.ListOf -> {
                val len = r.length()
                out.length(len)
                val elemType = type.element
                if (elemType is JsonWitType.Primitive && elemType.name == "u8") {
                    val raw = ByteArray(len) { r.byte() }
                    out.raw(raw, 0, raw.size)
                    normalizeBytes(raw)
                } else {
                    val elems = List(len) { readCopyAndNormalize(type.element, r, out) }
                    if (len > LIST_DIGEST_THRESHOLD) {
                        error("Nested large non-byte list hashing not implemented (unexpected in current fixtures)")
                    } else {
                        JsonArray(elems)
                    }
                }
            }
            is JsonWitType.MapOf -> {
                val len = r.length()
                val tag = typeTag(type.key)
                val keyed = ArrayList<Triple<String, ByteArray, Pair<ByteArray, JsonObject>>>(len)
                repeat(len) {
                    val kb = WitWriter()
                    val nk = readCopyAndNormalize(type.key, r, kb)
                    val vb = WitWriter()
                    val nv = readCopyAndNormalize(type.value, r, vb)
                    val kBytes = kb.toByteArray()
                    val keyId = "$tag:" + kBytes.joinToString("") { "%02x".format(it) }
                    keyed += Triple(
                        keyId,
                        kBytes,
                        vb.toByteArray() to JsonObject(
                            mapOf(
                                "key_id" to JsonPrimitive(keyId),
                                "key" to nk,
                                "value" to nv,
                            ),
                        ),
                    )
                }
                keyed.sortBy { it.first }
                out.length(keyed.size)
                for ((_, kBytes, pair) in keyed) {
                    out.raw(kBytes, 0, kBytes.size)
                    out.raw(pair.first, 0, pair.first.size)
                }
                JsonObject(mapOf("\$map" to JsonArray(keyed.map { it.third.second })))
            }
            is JsonWitType.Record -> {
                val entries = type.fields.map { (name, ft) -> name to readCopyAndNormalize(ft, r, out) }.sortedBy { it.first }
                JsonObject(entries.toMap(LinkedHashMap()))
            }
            is JsonWitType.Tuple -> JsonArray(type.types.map { readCopyAndNormalize(it, r, out) })
            is JsonWitType.Enum -> {
                val d = readDiscriminant(type.names.size, r)
                writeDiscriminant(type.names.size, d, out)
                JsonPrimitive(type.names[d])
            }
            is JsonWitType.Variant -> {
                val d = readDiscriminant(type.cases.size, r)
                writeDiscriminant(type.cases.size, d, out)
                val (name, payload) = type.cases[d]
                JsonObject(
                    mapOf(
                        "case" to JsonPrimitive(name),
                        "value" to (payload?.let { readCopyAndNormalize(it, r, out) } ?: JsonNull),
                    ),
                )
            }
            is JsonWitType.Option ->
                if (r.bool()) {
                    out.bool(true)
                    JsonObject(mapOf("option" to JsonPrimitive("some"), "value" to readCopyAndNormalize(type.type, r, out)))
                } else {
                    out.bool(false)
                    JsonObject(mapOf("option" to JsonPrimitive("none")))
                }
            is JsonWitType.Result ->
                if (r.bool()) {
                    out.bool(true)
                    JsonObject(
                        mapOf(
                            "result" to JsonPrimitive("err"),
                            "error" to (type.err?.let { readCopyAndNormalize(it, r, out) } ?: JsonNull),
                        ),
                    )
                } else {
                    out.bool(false)
                    JsonObject(
                        mapOf(
                            "result" to JsonPrimitive("ok"),
                            "value" to (type.ok?.let { readCopyAndNormalize(it, r, out) } ?: JsonNull),
                        ),
                    )
                }
            is JsonWitType.Flags -> {
                val count = type.names.size
                val words = when (count) {
                    0 -> IntArray(0)
                    in 1..8 -> intArrayOf((r.byte().toInt() and 0xFF).also { out.byte(it) })
                    in 9..16 -> intArrayOf((r.short().toInt() and 0xFFFF).also { out.short(it) })
                    else -> IntArray((count + 31) / 32) { r.int().also { out.int(it) } }
                }
                val active = type.names.filterIndexed { i, _ -> (words[i / 32] and (1 shl (i % 32))) != 0 }.sorted()
                JsonArray(active.map { JsonPrimitive(it) })
            }
            is JsonWitType.Handle -> {
                val h = r.int()
                out.int(h)
                JsonPrimitive(h)
            }
        }

        fun normalizeBytes(raw: ByteArray): JsonElement =
            if (raw.size > BYTES_DIGEST_THRESHOLD) {
                val head = raw.take(BYTES_SAMPLE_LEN).map { JsonPrimitive(it.toInt() and 0xFF) }
                val tail = raw.takeLast(BYTES_SAMPLE_LEN).map { JsonPrimitive(it.toInt() and 0xFF) }
                JsonObject(
                    mapOf(
                        "\$digest" to JsonObject(
                            mapOf(
                                "kind" to JsonPrimitive("bytes"),
                                "length" to JsonPrimitive(raw.size),
                                "sha256" to JsonPrimitive(sha256Hex(raw)),
                                "head" to JsonArray(head),
                                "tail" to JsonArray(tail),
                            ),
                        ),
                    ),
                )
            } else {
                JsonArray(raw.map { JsonPrimitive(it.toInt() and 0xFF) })
            }

        fun normalizeString(s: String): JsonElement {
            val utf8 = s.toByteArray(Charsets.UTF_8)
            return if (utf8.size > STRING_DIGEST_THRESHOLD_BYTES) {
                val codePoints = s.codePoints().toArray()
                val head = String(codePoints, 0, minOf(STRING_SAMPLE_CHARS, codePoints.size))
                val tailCount = minOf(STRING_SAMPLE_CHARS, codePoints.size)
                val tail = String(codePoints, codePoints.size - tailCount, tailCount)
                JsonObject(
                    mapOf(
                        "\$digest" to JsonObject(
                            mapOf(
                                "kind" to JsonPrimitive("string"),
                                "byte_length" to JsonPrimitive(utf8.size),
                                "sha256" to JsonPrimitive(sha256Hex(utf8)),
                                "head" to JsonPrimitive(head),
                                "tail" to JsonPrimitive(tail),
                            ),
                        ),
                    ),
                )
            } else {
                JsonPrimitive(s)
            }
        }

        private fun typeTag(type: JsonWitType): String = when (type) {
            is JsonWitType.Primitive -> type.name
            is JsonWitType.ListOf -> "list"
            is JsonWitType.MapOf -> "map"
            is JsonWitType.Record -> "record"
            is JsonWitType.Tuple -> "tuple"
            is JsonWitType.Variant -> "variant"
            is JsonWitType.Enum -> "enum"
            is JsonWitType.Option -> "option"
            is JsonWitType.Result -> "result"
            is JsonWitType.Flags -> "flags"
            is JsonWitType.Handle -> if (type.own) "own" else "borrow"
        }

        private fun readDiscriminant(count: Int, r: WitReader): Int = when {
            count <= 256 -> r.byte().toInt() and 0xFF
            count <= 65536 -> r.short().toInt() and 0xFFFF
            else -> r.int()
        }

        private fun writeDiscriminant(count: Int, index: Int, out: WitWriter) = when {
            count <= 256 -> out.byte(index)
            count <= 65536 -> out.short(index)
            else -> out.int(index)
        }
    }

    private class CompiledFixture(val factory: ComponentBackendFactory, val types: PlanTypes)

    private companion object {
        const val ADR_0007_POST_LIFT_TRAP_POISON = "adr-0007-post-lift-trap-poison"
        val workRoot: Path = Paths.get("integration-tests/build/recorded-oracle").toAbsolutePath()
        val cache = ConcurrentHashMap<String, CompiledFixture>()

        fun compileFixture(name: String): CompiledFixture = cache.computeIfAbsent(name) {
            val wasm = Paths.get(requireNotNull(RecordedWasmtimeOracleTest::class.java.getResource("/fixtures/$name.wasm")).toURI())
            val base = workRoot.resolve(name)
            val decomposed = base.resolve("decomposed")
            val classesDir = base.resolve("classes")
            val resourcesDir = base.resolve("resources")
            val kotlinDir = base.resolve("kotlin")
            val compiledKtDir = base.resolve("compiled-kotlin")
            base.toFile().deleteRecursively()

            Decomposer.decompose(wasm, decomposed)
            val types = PlanTypes.fromDirectory(decomposed)

            val pkg = "wasm2kt.oracle.aot." + name.lowercase().replace(Regex("[^a-z0-9]+"), "_")
            val internalPkg = "$pkg.wasm2kt"
            val compiled = AotComponentCompiler.compile(decomposed, classesDir, resourcesDir, internalPkg)
            AotComponentCodegen.generateComponentOnly(kotlinDir, name, pkg, compiled, internalPkg)

            val sources = Files.walk(kotlinDir).use { s ->
                s.filter { Files.isRegularFile(it) && it.toString().endsWith(".kt") }.map { it.toString() }.toList()
            }
            Files.createDirectories(compiledKtDir)
            val cp = listOf(System.getProperty("java.class.path"), classesDir.toString()).joinToString(File.pathSeparator)
            val exit = K2JVMCompiler().exec(
                System.err,
                "-Xcontext-parameters", "-jvm-target", "17", "-no-stdlib",
                "-classpath", cp, "-d", compiledKtDir.toString(),
                *sources.toTypedArray(),
            )
            assertEquals(ExitCode.OK, exit, "Generated AOT component '$name' must compile")

            val urls = arrayOf(
                compiledKtDir.toUri().toURL(),
                classesDir.toUri().toURL(),
                resourcesDir.toUri().toURL(),
            )
            val loader = URLClassLoader(urls, RecordedWasmtimeOracleTest::class.java.classLoader)
            val factoryClassName = "$pkg.${ComponentCodegen.componentObjectName(name)}"
            val factory = loader.loadClass(factoryClassName).getField("INSTANCE").get(null) as ComponentBackendFactory
            CompiledFixture(factory, types)
        }
    }
}
