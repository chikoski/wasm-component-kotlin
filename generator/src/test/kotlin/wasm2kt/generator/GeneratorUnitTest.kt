package wasm2kt.generator

import org.junit.jupiter.api.Test
import wasm2kt.ast.WitResolve
import java.nio.file.Files
import java.nio.file.Paths
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Generator checks that need neither wasm-tools nor the native bridge, so they run in every build
 * (the compile-and-run E2E tests live in integration-tests). Inputs are the WIT JSON fixtures
 * (`wasm-tools component wit <name>.wit --json`, see fixtures/README.md).
 */
class GeneratorUnitTest {
    private fun resolve(name: String): WitResolve {
        val dir = Paths.get(requireNotNull(System.getProperty("wasm2kt.fixtures")) { "wasm2kt.fixtures is not set" })
        return WitResolve.parse(Files.readString(dir.resolve("$name.json")))
    }

    /** Generated files keyed by their path relative to `com.example.gen` (`TypesWorld`, `example/host_res/store/Store`). */
    private fun generate(name: String, emitWasmtimeSessions: Boolean = true): Map<String, String> =
        WitToKotlinPoetConverter(resolve(name), "com.example.gen", emitWasmtimeSessions = emitWasmtimeSessions)
            .generate()
            .associate { file ->
                val relativePackage = file.packageName.removePrefix("com.example.gen").removePrefix(".").replace('.', '/')
                (if (relativePackage.isEmpty()) "" else "$relativePackage/") + file.name to file.content
            }

    @Test
    fun `world names follow ADR-0006`() {
        val files = generate("types")
        assertTrue("TypesWorld" in files, "files: ${files.keys}")
        assertFalse(files.keys.any { it.endsWith("WorldWorld") }, "files: ${files.keys}")
    }

    @Test
    fun `option maps to a nullable type unless the payload is nullable`() {
        val world = generate("types").getValue("TypesWorld")
        assertTrue(Regex("""fun echoName\(v: String\?\): String\?""").containsMatchIn(world), "echoName signature")
        assertTrue(Regex("""fun nested\(v: WitOption<String\?>\): WitOption<String\?>""").containsMatchIn(world), "nested signature")
        assertTrue(Regex("""fun echoBytes\(v: ByteArray\): ByteArray""").containsMatchIn(world), "list<u8> maps to ByteArray")
    }

    @Test
    fun `host import keys are fully qualified and match the backends`() {
        val envProvider = generate("roundtrip").getValue("example/roundtrip/env_provider/EnvProvider")
        assertTrue("define(\"example:roundtrip/env-provider@0.1.0#format-tag\")" in envProvider, envProvider)
        assertTrue("define(\"example:roundtrip/env-provider@0.1.0#get-multiplier\")" in envProvider, envProvider)

        val files = generate("host-res")
        val store = files.getValue("example/host_res/store/Store")
        for (fn in listOf("[constructor]blob", "[method]blob.read", "[static]blob.merge", "[resource-drop]blob")) {
            assertTrue("define(\"example:host-res/store@0.1.0#$fn\")" in store, "missing host import $fn")
        }
        assertTrue("define(\"[resource-drop]ticket\")" in files.getValue("HostResWorld"), "world-level keys stay bare")
    }

    @Test
    fun `exported interface calls use fully qualified keys`() {
        val mathApi = generate("roundtrip").getValue("exports/example/roundtrip/math_api/MathApi")
        assertTrue("\"example:roundtrip/math-api@0.1.0#scale\"" in mathApi, mathApi)
        val guestApi = generate("host-res").getValue("exports/example/host_res/guest_api/GuestApi")
        assertTrue("\"example:host-res/guest-api@0.1.0#[method]counter.poke\"" in guestApi, guestApi)
        assertTrue("\"example:host-res/guest-api@0.1.0#[constructor]counter\"" in guestApi, guestApi)
    }

    @Test
    fun `interfaces map to packages and worlds take typed imports`() {
        val files = generate("host-res")
        assertTrue(files.getValue("example/host_res/store/Store").startsWith("package com.example.gen.example.host_res.store\n"))
        val world = files.getValue("HostResWorld")
        assertTrue(Regex("""fun imports\(exampleHostResStore: \(\) -> Store, world: \(\) -> Imports\): ImportsFactory""").containsMatchIn(world), world)
    }

    @Test
    fun `interfaces with the same short name get their own packages, keys and parameters`() {
        val files = generate("same-name")
        val http = files.getValue("example/http/types/Types")
        val fs = files.getValue("example/fs/types/Types")
        assertTrue("define(\"example:http/types@0.1.0#describe\")" in http, http)
        assertTrue("define(\"example:fs/types@0.1.0#describe\")" in fs, fs)
        // The import copy of `tally` is a host resource, the export copy a component-defined one.
        assertTrue("interface Tally : WitHostResource" in http, http)
        val guestHttp = files.getValue("exports/example/http/types/Types")
        assertTrue("class Tally internal constructor(" in guestHttp, guestHttp)
        assertTrue("\"example:http/types@0.1.0#[constructor]tally\"" in guestHttp, guestHttp)
        assertTrue("exports/example/fs/types/Types" in files)
        val world = files.getValue("SameNameWorld")
        // KotlinPoet aliases the two `Types` imports; the parameter names come from the qualified names.
        assertTrue(Regex("""fun imports\(exampleHttpTypes: \(\) -> \w+, exampleFsTypes: \(\) -> \w+\): ImportsFactory""").containsMatchIn(world), world)
    }

    @Test
    fun `bindings without Wasmtime sessions do not reference the bridge`() {
        val files = generate("roundtrip", emitWasmtimeSessions = false)
        for ((name, content) in files) {
            for (forbidden in listOf("FfmWasmtimeSession", "JniWasmtimeSession", "FfmWasmtimeBridge", "java.lang.foreign")) {
                assertFalse(forbidden in content, "$name mentions $forbidden")
            }
        }
        val withSessions = generate("roundtrip").values.joinToString("\n")
        assertTrue("FfmWasmtimeSession" in withSessions && "JniWasmtimeSession" in withSessions)
    }

    @Test
    fun `generation is deterministic`() {
        for (name in listOf("calculator", "types", "host-res", "roundtrip", "same-name")) {
            assertEquals(generate(name), generate(name), "$name generated differently on a second run")
        }
    }

    @Test
    fun `records with multiple option and list fields use distinct local variable names in writeTo`() {
        val world = generate("roundtrip").getValue("RoundtripWorld")
        // Verify that a generated writeTo never declares duplicate __o0 or __l0 in the same function scope.
        assertFalse(Regex("""val __l0 =[^\n]*\n(?:.*\n)*?\s*val __l0 =""").containsMatchIn(world), world)
        assertTrue("writer.reset()" in generate("roundtrip").getValue("WitSupport"))
    }

    @Test
    fun `host imports support streams, futures, and nested async values with interfacesOnly`() {
        val fixturesDir = Paths.get(requireNotNull(System.getProperty("wasm2kt.fixtures")) { "wasm2kt.fixtures is not set" })
        val wasiResolve = WitResolve.parse(Files.readString(fixturesDir.parent.resolve("runtime-wasi/wit.json")))
        val converter = WitToKotlinPoetConverter(wasiResolve, "wasm2kt.wasi", interfacesOnly = true)
        val files = converter.generate().associate { file ->
            val rel = file.packageName.removePrefix("wasm2kt.wasi").removePrefix(".").replace('.', '/')
            (if (rel.isEmpty()) "" else "$rel/") + file.name to file.content
        }
        val stdin = files.getValue("wasi/cli/stdin/Stdin")
        assertTrue("ComponentBackend.current().newStream(" in stdin, stdin)
        assertTrue("ComponentBackend.current().newFuture(" in stdin, stdin)
        val stdout = files.getValue("wasi/cli/stdout/Stdout")
        assertTrue("witStream(ComponentBackend.current()," in stdout, stdout)
        assertTrue("ComponentBackend.current().newFuture(" in stdout, stdout)
        assertTrue("wasi:cli/types@0.3.0" in converter.manifest!!.interfaces)
    }

    @Test
    fun `mapped worlds keep primary imports required and add base ImportsFactory overload`() {
        val unmappedWorld = generate("host-res").getValue("HostResWorld")
        assertFalse("base: ImportsFactory" in unmappedWorld, unmappedWorld)

        val resolve = resolve("host-res")
        val mappedFiles = WitToKotlinPoetConverter(
            resolve,
            "com.example.gen",
            interfaceMappings = mapOf("example:host-res/store@0.1.0" to "com.example.hostlib"),
        ).generate().associate { it.name to it.content }
        val world = mappedFiles.getValue("HostResWorld")

        // Primary overload stays non-nullable (ADR-0014 compatibility).
        assertTrue(
            Regex("""fun imports\(exampleHostResStore: \(\) -> Store, world: \(\) -> Imports\): ImportsFactory""").containsMatchIn(world),
            world,
        )
        // Secondary base overload keeps unmapped `world` required and makes mapped `store` optional.
        assertTrue(
            Regex("""fun imports\(\s*base: ImportsFactory,\s*exampleHostResStore: \(\(\) -> Store\)\? = null,\s*world: \(\) -> Imports,?\s*\): ImportsFactory""").containsMatchIn(world),
            world,
        )
        assertTrue("Linker().addAll(base.newLinker()).addAll(__overrides, overwrite = true)" in world, world)
    }

    @Test
    fun `base ImportsFactory overload avoids parameter collision when an import is named base`() {
        val wit = WitResolve(
            worlds = listOf(
                wasm2kt.ast.WitWorld(
                    name = "app",
                    imports = mapOf(
                        "example:lib/api@0.1.0" to wasm2kt.ast.WitWorldItem.InterfaceRef(0),
                        "base" to wasm2kt.ast.WitWorldItem.InterfaceRef(1),
                    ),
                ),
            ),
            interfaces = listOf(
                wasm2kt.ast.WitInterface(
                    name = "api",
                    `package` = 0,
                    functions = mapOf(
                        "ping" to wasm2kt.ast.WitFunction(name = "ping", kind = wasm2kt.ast.WitFunctionKind.Freestanding()),
                    ),
                ),
                wasm2kt.ast.WitInterface(
                    name = null,
                    `package` = null,
                    functions = mapOf(
                        "log" to wasm2kt.ast.WitFunction(name = "log", kind = wasm2kt.ast.WitFunctionKind.Freestanding()),
                    ),
                ),
            ),
            packages = listOf(wasm2kt.ast.WitPackage(name = "example:lib@0.1.0")),
        )
        val manifest = InterfaceManifest("com.example.lib", mapOf("example:lib/api@0.1.0" to "com.example.lib.api"))
        val world = WitToKotlinPoetConverter(wit, "com.example.app", libraryManifests = listOf(manifest))
            .generate()
            .first { it.name == "AppWorld" }
            .content
        assertTrue(
            Regex("""fun imports\(\s*baseImports: ImportsFactory,\s*exampleLibApi: \(\(\) -> Api\)\? = null,\s*base: \(\) -> Base,?\s*\): ImportsFactory""").containsMatchIn(world),
            world,
        )
        assertTrue("Linker().addAll(baseImports.newLinker()).addAll(__overrides, overwrite = true)" in world, world)

        val doubleCollisionWit = wit.copy(
            worlds = listOf(
                wasm2kt.ast.WitWorld(
                    name = "app",
                    imports = mapOf(
                        "example:lib/api@0.1.0" to wasm2kt.ast.WitWorldItem.InterfaceRef(0),
                        "base" to wasm2kt.ast.WitWorldItem.InterfaceRef(1),
                        "base-imports" to wasm2kt.ast.WitWorldItem.InterfaceRef(2),
                    ),
                ),
            ),
            interfaces = wit.interfaces + wasm2kt.ast.WitInterface(
                name = null,
                `package` = null,
                functions = mapOf(
                    "trace" to wasm2kt.ast.WitFunction(name = "trace", kind = wasm2kt.ast.WitFunctionKind.Freestanding()),
                ),
            ),
        )
        val doubleCollisionWorld = WitToKotlinPoetConverter(doubleCollisionWit, "com.example.app", libraryManifests = listOf(manifest))
            .generate()
            .first { it.name == "AppWorld" }
            .content
        assertTrue("baseImports_: ImportsFactory" in doubleCollisionWorld, doubleCollisionWorld)
        assertTrue("Linker().addAll(baseImports_.newLinker()).addAll(__overrides, overwrite = true)" in doubleCollisionWorld, doubleCollisionWorld)
    }

    @Test
    fun `WitResult implements WitResultValue and moves core helpers onto the interface`() {
        val support = generate("types").getValue("WitSupport")
        assertTrue("sealed interface WitResult<out T, out E> : WitResultValue<T, E>" in support, support)
        assertTrue("override val isOk: Boolean" in support, support)
        assertTrue("override val isErr: Boolean" in support, support)
        assertTrue("override fun getOrNull(): T?" in support, support)
        assertTrue("override fun errorOrNull(): E?" in support, support)
        assertTrue("override fun getOrThrow(): T" in support, support)
        assertFalse("val WitResult<*, *>.isOk: Boolean" in support, support)
        assertFalse("fun <T, E> WitResult<T, E>.getOrNull(): T?" in support, support)
        assertTrue("fun <T, E, R> WitResult<T, E>.fold(" in support, support)
    }

    @Test
    fun `withSessionBlocking overloads are generated and reserved as a world export name`() {
        val world = generate("calculator").getValue("CalculatorWorld")
        assertTrue(Regex("""fun <R> withSessionBlocking\(\s*wasmPath: Path,""").containsMatchIn(world), world)
        assertTrue(Regex("""fun <R> withSessionBlocking\(\s*component: ComponentBackendFactory,""").containsMatchIn(world), world)
        assertTrue(Regex("""fun <R> withSessionBlocking\(\s*wasmBytes: ByteArray,""").containsMatchIn(world), world)
        assertTrue("runBlocking { context(session) { block() } }" in world, world)
        assertTrue(Regex("""fun <R> withPrecompiledSessionBlocking\(\s*cwasmPath: Path,""").containsMatchIn(world), world)
        assertTrue(Regex("""fun <R> withPrecompiledSessionBlocking\(\s*cwasmBytes: ByteArray,""").containsMatchIn(world), world)

        val chicoryOnlyWorld = generate("calculator", emitWasmtimeSessions = false).getValue("CalculatorWorld")
        assertFalse("withPrecompiledSessionBlocking" in chicoryOnlyWorld, chicoryOnlyWorld)
        assertTrue("withSessionBlocking" in chicoryOnlyWorld, chicoryOnlyWorld)

        for (reservedName in listOf("with-session-blocking", "with-precompiled-session-blocking")) {
            val collidingWit = WitResolve(
                worlds = listOf(
                    wasm2kt.ast.WitWorld(
                        name = "app",
                        exports = mapOf(
                            reservedName to wasm2kt.ast.WitWorldItem.FunctionItem(
                                wasm2kt.ast.WitFunction(
                                    name = reservedName,
                                    kind = wasm2kt.ast.WitFunctionKind.Freestanding(),
                                ),
                            ),
                        ),
                    ),
                ),
            )
            val err = assertFailsWith<IllegalArgumentException> {
                WitToKotlinPoetConverter(collidingWit, "com.example.app").generate()
            }
            assertTrue(reservedName in err.message.orEmpty(), err.message)
        }
    }

    @Test
    fun `resource handle type aliases emit handleFor, markMoved, WitBorrowed, and wrapper construction`() {
        val wit = WitResolve(
            packages = listOf(wasm2kt.ast.WitPackage("example:alias@0.1.0", mapOf("types" to 0, "api" to 1))),
            interfaces = listOf(
                wasm2kt.ast.WitInterface(
                    name = "types",
                    types = mapOf("blob" to 0),
                    functions = mapOf(
                        "[constructor]blob" to wasm2kt.ast.WitFunction(
                            name = "[constructor]blob",
                            kind = wasm2kt.ast.WitFunctionKind.Constructor(0),
                            result = wasm2kt.ast.WitTypeRef.Id(1),
                        ),
                    ),
                    `package` = 0,
                ),
                wasm2kt.ast.WitInterface(
                    name = "api",
                    types = mapOf("counter" to 2, "my-own" to 3, "my-borrow" to 4, "blob" to 9),
                    functions = mapOf(
                        "[constructor]counter" to wasm2kt.ast.WitFunction(
                            name = "[constructor]counter",
                            kind = wasm2kt.ast.WitFunctionKind.Constructor(2),
                            result = wasm2kt.ast.WitTypeRef.Id(5),
                        ),
                        "exchange" to wasm2kt.ast.WitFunction(
                            name = "exchange",
                            kind = wasm2kt.ast.WitFunctionKind.Freestanding(),
                            params = listOf(
                                wasm2kt.ast.WitParam("a", wasm2kt.ast.WitTypeRef.Id(3)),
                                wasm2kt.ast.WitParam("b", wasm2kt.ast.WitTypeRef.Id(4)),
                                wasm2kt.ast.WitParam("h", wasm2kt.ast.WitTypeRef.Id(6)),
                            ),
                            result = wasm2kt.ast.WitTypeRef.Id(3),
                        ),
                    ),
                    `package` = 0,
                ),
            ),
            types = listOf(
                // 0: host resource blob
                wasm2kt.ast.WitTypeDef("blob", wasm2kt.ast.WitTypeDefKind.Resource, wasm2kt.ast.WitTypeOwner(`interface` = 0)),
                // 1: own<blob>
                wasm2kt.ast.WitTypeDef(null, wasm2kt.ast.WitTypeDefKind.Handle(wasm2kt.ast.HandleKind.OWN, 0), null),
                // 2: guest resource counter
                wasm2kt.ast.WitTypeDef("counter", wasm2kt.ast.WitTypeDefKind.Resource, wasm2kt.ast.WitTypeOwner(`interface` = 1)),
                // 3: type my-own = own<counter>
                wasm2kt.ast.WitTypeDef("my-own", wasm2kt.ast.WitTypeDefKind.TypeAlias(wasm2kt.ast.WitTypeRef.Id(5)), wasm2kt.ast.WitTypeOwner(`interface` = 1)),
                // 4: type my-borrow = borrow<counter>
                wasm2kt.ast.WitTypeDef("my-borrow", wasm2kt.ast.WitTypeDefKind.TypeAlias(wasm2kt.ast.WitTypeRef.Id(7)), wasm2kt.ast.WitTypeOwner(`interface` = 1)),
                // 5: own<counter>
                wasm2kt.ast.WitTypeDef(null, wasm2kt.ast.WitTypeDefKind.Handle(wasm2kt.ast.HandleKind.OWN, 2), null),
                // 6: type blob-borrow = borrow<blob> (where handle targets api's `use` alias 9 -> resource 0)
                wasm2kt.ast.WitTypeDef("blob-borrow", wasm2kt.ast.WitTypeDefKind.TypeAlias(wasm2kt.ast.WitTypeRef.Id(8)), wasm2kt.ast.WitTypeOwner(`interface` = 1)),
                // 7: borrow<counter>
                wasm2kt.ast.WitTypeDef(null, wasm2kt.ast.WitTypeDefKind.Handle(wasm2kt.ast.HandleKind.BORROW, 2), null),
                // 8: borrow<blob> pointing to TypeAlias 9 (matching wasm-tools `use` output)
                wasm2kt.ast.WitTypeDef(null, wasm2kt.ast.WitTypeDefKind.Handle(wasm2kt.ast.HandleKind.BORROW, 9), null),
                // 9: imported type alias in api: type blob = types.blob
                wasm2kt.ast.WitTypeDef("blob", wasm2kt.ast.WitTypeDefKind.TypeAlias(wasm2kt.ast.WitTypeRef.Id(0)), wasm2kt.ast.WitTypeOwner(`interface` = 1)),
            ),
            worlds = listOf(
                wasm2kt.ast.WitWorld(
                    name = "app",
                    imports = mapOf("example:alias/types@0.1.0" to wasm2kt.ast.WitWorldItem.InterfaceRef(0)),
                    exports = mapOf("example:alias/api@0.1.0" to wasm2kt.ast.WitWorldItem.InterfaceRef(1)),
                ),
            ),
        )
        val files = WitToKotlinPoetConverter(wit, "com.example.alias").generate()
            .associate { "${it.packageName}.${it.name}" to it.content }
        val api = files.getValue("com.example.alias.exports.example.alias.api.Api")
        assertTrue("a.handleFor(session)" in api, api)
        assertTrue("b.handleFor(session)" in api, api)
        assertTrue("a.markMoved()" in api, api)
        assertFalse("b.markMoved()" in api, api)
        assertTrue("WitBorrowed(h)" in api, api)
        assertTrue("__w.borrowHostResource(h)" in api, api)
        assertTrue("return MyOwn(session, resultHandle)" in api, api)
    }

    @Test
    fun `world TypeRef and transitive host resources emit host contracts and check versions`() {
        val wit = WitResolve(
            packages = listOf(
                wasm2kt.ast.WitPackage("example:res@0.1.0", mapOf("types" to 0)),
                wasm2kt.ast.WitPackage("example:res@0.2.0", mapOf("types" to 2)),
                wasm2kt.ast.WitPackage("example:mid@0.1.0", mapOf("mid" to 1)),
                wasm2kt.ast.WitPackage("example:mid2@0.1.0", mapOf("mid-v2" to 3)),
            ),
            interfaces = listOf(
                wasm2kt.ast.WitInterface(
                    name = "types",
                    types = mapOf("blob" to 0, "hidden" to 1),
                    functions = mapOf(
                        "[constructor]blob" to wasm2kt.ast.WitFunction(
                            name = "[constructor]blob",
                            kind = wasm2kt.ast.WitFunctionKind.Constructor(0),
                            result = wasm2kt.ast.WitTypeRef.Id(2),
                        ),
                    ),
                    `package` = 0,
                ),
                wasm2kt.ast.WitInterface(
                    name = "mid",
                    types = mapOf("hidden" to 3),
                    functions = mapOf(
                        "use-hidden" to wasm2kt.ast.WitFunction(
                            name = "use-hidden",
                            kind = wasm2kt.ast.WitFunctionKind.Freestanding(),
                            params = listOf(wasm2kt.ast.WitParam("h", wasm2kt.ast.WitTypeRef.Id(4))),
                        ),
                    ),
                    `package` = 2,
                ),
                wasm2kt.ast.WitInterface(
                    name = "types",
                    types = mapOf("blob" to 5),
                    `package` = 1,
                ),
                wasm2kt.ast.WitInterface(
                    name = "mid-v2",
                    types = mapOf("blob" to 7),
                    functions = mapOf(
                        "use-blob" to wasm2kt.ast.WitFunction(
                            name = "use-blob",
                            kind = wasm2kt.ast.WitFunctionKind.Freestanding(),
                            params = listOf(wasm2kt.ast.WitParam("b", wasm2kt.ast.WitTypeRef.Id(8))),
                        ),
                    ),
                    `package` = 3,
                ),
            ),
            types = listOf(
                wasm2kt.ast.WitTypeDef("blob", wasm2kt.ast.WitTypeDefKind.Resource, wasm2kt.ast.WitTypeOwner(`interface` = 0)),
                wasm2kt.ast.WitTypeDef("hidden", wasm2kt.ast.WitTypeDefKind.Resource, wasm2kt.ast.WitTypeOwner(`interface` = 0)),
                wasm2kt.ast.WitTypeDef(null, wasm2kt.ast.WitTypeDefKind.Handle(wasm2kt.ast.HandleKind.OWN, 0), null),
                wasm2kt.ast.WitTypeDef("hidden", wasm2kt.ast.WitTypeDefKind.TypeAlias(wasm2kt.ast.WitTypeRef.Id(1)), wasm2kt.ast.WitTypeOwner(`interface` = 1)),
                wasm2kt.ast.WitTypeDef(null, wasm2kt.ast.WitTypeDefKind.Handle(wasm2kt.ast.HandleKind.BORROW, 1), null),
                wasm2kt.ast.WitTypeDef("blob", wasm2kt.ast.WitTypeDefKind.Resource, wasm2kt.ast.WitTypeOwner(`interface` = 2)),
                // 6: world-level use of v0.1.0 blob
                wasm2kt.ast.WitTypeDef("blob", wasm2kt.ast.WitTypeDefKind.TypeAlias(wasm2kt.ast.WitTypeRef.Id(0)), wasm2kt.ast.WitTypeOwner(world = 0)),
                // 7: mid-v2's use of v0.2.0 blob
                wasm2kt.ast.WitTypeDef("blob", wasm2kt.ast.WitTypeDefKind.TypeAlias(wasm2kt.ast.WitTypeRef.Id(5)), wasm2kt.ast.WitTypeOwner(`interface` = 3)),
                wasm2kt.ast.WitTypeDef(null, wasm2kt.ast.WitTypeDefKind.Handle(wasm2kt.ast.HandleKind.BORROW, 7), null),
            ),
            worlds = listOf(
                wasm2kt.ast.WitWorld(
                    name = "type-ref-only",
                    imports = mapOf("blob" to wasm2kt.ast.WitWorldItem.TypeRef(6)),
                ),
                wasm2kt.ast.WitWorld(
                    name = "transitive-conflict",
                    imports = mapOf(
                        "mid" to wasm2kt.ast.WitWorldItem.InterfaceRef(1),
                        "mid-v2" to wasm2kt.ast.WitWorldItem.InterfaceRef(3),
                    ),
                ),
            ),
        )
        val typeRefFiles = WitToKotlinPoetConverter(wit, "com.example.tr", targetWorldName = "type-ref-only")
            .generate()
            .associate { "${it.packageName}.${it.name}" to it.content }
        val worldFile = typeRefFiles.getValue("com.example.tr.TypeRefOnlyWorld")
        assertTrue("fun imports(exampleResTypes: () -> Types): ImportsFactory" in worldFile, worldFile)
        assertTrue("\"example:res/types@0.1.0#[resource-drop]blob\"" in worldFile, worldFile)
        assertTrue("com.example.tr.example.res.types.Types" in typeRefFiles.keys, "keys=${typeRefFiles.keys}")

        val conflictErr = assertFailsWith<IllegalArgumentException> {
            WitToKotlinPoetConverter(wit, "com.example.conflict", targetWorldName = "transitive-conflict").generate()
        }
        assertTrue("example:res" in conflictErr.message.orEmpty(), conflictErr.message)
    }

    private fun generateAot(name: String): Pair<Map<String, String>, AotWorldModel> {
        val converter = WitToKotlinPoetConverter(resolve(name), "com.example.aot", aotDirectMode = true)
        val files = converter.generate().associate { file ->
            val rel = file.packageName.removePrefix("com.example.aot").removePrefix(".").replace('.', '/')
            (if (rel.isEmpty()) "" else "$rel/") + file.name to file.content
        }
        return files to requireNotNull(converter.aotModel) { "aotModel must be populated in aotDirectMode" }
    }

    @Test
    fun `aotDirectMode omits wire codecs, Linker, WasmtimeSession, and uses AotComponentFactory`() {
        val (files, model) = generateAot("roundtrip")
        val allText = files.values.joinToString("\n")
        for (forbidden in listOf("WitWriter", "WitReader", "WasmtimeSession", "BackendWasmtimeSession", "HostResourceBoundSession", "ComponentBackendFactory", "Linker", "ImportsFactory")) {
            assertFalse(forbidden in allText, "Unmapped AOT mode must not reference $forbidden")
        }
        val world = files.getValue("RoundtripWorld")
        assertTrue("AotComponentFactory<AotImports, Session>" in world, world)
        assertTrue("internal abstract fun __export_" in world, world)
        assertTrue("fun imports(exampleRoundtripEnvProvider: () -> EnvProvider): AotImports" in world, world)
        assertFalse(model.hasMappedImports)
        assertFalse(model.hasHostResources)
        assertTrue("example:roundtrip/math-api@0.1.0#scale" in model.exports, "exports=${model.exports.keys}")
        assertTrue("example:roundtrip/env-provider@0.1.0#get-multiplier" in model.imports, "imports=${model.imports.keys}")

        val (hostResFiles, hostResModel) = generateAot("host-res")
        assertTrue(hostResModel.hasHostResources)
        assertTrue(hostResModel.hasGuestResources)
        val hostResWorld = hostResFiles.getValue("HostResWorld")
        assertTrue("internal abstract fun __dropResource(handle: Int)" in hostResWorld, hostResWorld)
        assertTrue("session?.__dropResource(handle)" in hostResFiles.getValue("exports/example/host_res/guest_api/GuestApi"), "missing __dropResource in guest resource close()")

        val (typesFiles, typesModel) = generateAot("types")
        assertFalse(typesModel.hasImports)
        assertTrue("imports: AotImports = AotImports.EMPTY" in typesFiles.getValue("TypesWorld"), typesFiles.getValue("TypesWorld"))
    }

    @Test
    fun `aotDirectMode keeps Linker only for mapped ADR-0014 library interfaces`() {
        val resolve = resolve("host-res")
        val converter = WitToKotlinPoetConverter(
            resolve,
            "com.example.mappedaot",
            interfaceMappings = mapOf("example:host-res/store@0.1.0" to "com.example.hostlib"),
            aotDirectMode = true,
        )
        val files = converter.generate().associate { it.name to it.content }
        val world = files.getValue("HostResWorld")
        val model = converter.aotModel!!
        assertTrue(model.hasMappedImports)
        assertTrue("example:host-res/store@0.1.0#[resource-drop]blob" in model.mappedResourceDropKeys)
        assertTrue("base: ImportsFactory" in world, world)
        assertTrue("internal val mappedLinker: ImportsFactory" in world, world)
        assertTrue("internal val world: () -> Imports" in world, world)
        assertFalse("exampleHostResStore: () -> Store" in world.substringAfter("class AotImports").substringBefore("companion").substringBefore("fun imports"))
    }

    @Test
    fun `guest resource close keeps isClosed false only when borrowed`() {
        val (aotFiles, _) = generateAot("host-res")
        val aotClose = aotFiles.getValue("exports/example/host_res/guest_api/GuestApi")
            .substringAfter("override fun close()")
            .substringBefore("companion object")
        assertTrue("session?.__dropResource(handle)" in aotClose, aotClose)
        assertTrue("\"borrowed by a call in progress\"" in aotClose, aotClose)
        assertTrue(Regex("""finally\s*\{\s*if\s*\(!keepOpen\)\s*\{\s*isClosed\s*=\s*true""").containsMatchIn(aotClose), aotClose)

        val stdFiles = generate("host-res")
        val stdClose = stdFiles.getValue("exports/example/host_res/guest_api/GuestApi")
            .substringAfter("override fun close()")
            .substringBefore("companion object")
        assertTrue("session?.runtimeSession?.dropResource(handle)" in stdClose, stdClose)
        assertTrue("\"borrowed by a call in progress\"" in stdClose, stdClose)
        assertTrue(Regex("""finally\s*\{\s*if\s*\(!keepOpen\)\s*\{\s*isClosed\s*=\s*true""").containsMatchIn(stdClose), stdClose)
    }

    @Test
    fun `empty flags encode zero bytes and more than 64 flags are rejected`() {
        val emptyFlagsWit = WitResolve(
            types = listOf(
                wasm2kt.ast.WitTypeDef("empty-flags", wasm2kt.ast.WitTypeDefKind.Flags(emptyList()), wasm2kt.ast.WitTypeOwner(world = 0)),
            ),
            worlds = listOf(
                wasm2kt.ast.WitWorld(
                    name = "app",
                    exports = mapOf(
                        "f" to wasm2kt.ast.WitWorldItem.FunctionItem(
                            wasm2kt.ast.WitFunction(
                                name = "f",
                                kind = wasm2kt.ast.WitFunctionKind.Freestanding(),
                                params = listOf(wasm2kt.ast.WitParam("x", wasm2kt.ast.WitTypeRef.Id(0))),
                                result = wasm2kt.ast.WitTypeRef.Id(0),
                            ),
                        ),
                    ),
                ),
            ),
        )
        val world = WitToKotlinPoetConverter(emptyFlagsWit, "com.example.flags").generate().associate { it.name to it.content }.getValue("AppWorld")
        assertTrue("fun read(reader: WitReader): EmptyFlags = EmptyFlags(0u)" in world, world)
        assertFalse("writer.byte(raw.toInt())" in world, world)

        val tooManyFlagsWit = WitResolve(
            types = listOf(
                wasm2kt.ast.WitTypeDef(
                    "huge-flags",
                    wasm2kt.ast.WitTypeDefKind.Flags(List(65) { wasm2kt.ast.WitFlag("f$it") }),
                    wasm2kt.ast.WitTypeOwner(world = 0),
                ),
            ),
            worlds = listOf(wasm2kt.ast.WitWorld(name = "app")),
        )
        val err = assertFailsWith<IllegalArgumentException> {
            WitToKotlinPoetConverter(tooManyFlagsWit, "com.example.flags").generate()
        }
        assertTrue("64" in err.message.orEmpty(), err.message)
    }

    @Test
    fun `33 and 64 flags generate ULong backing type and canonical wire codec`() {
        fun buildFlagsWit(count: Int): WitResolve = WitResolve(
            types = listOf(
                wasm2kt.ast.WitTypeDef(
                    "wide-flags",
                    wasm2kt.ast.WitTypeDefKind.Flags(List(count) { wasm2kt.ast.WitFlag("f$it") }),
                    wasm2kt.ast.WitTypeOwner(world = 0),
                ),
            ),
            worlds = listOf(
                wasm2kt.ast.WitWorld(
                    name = "app",
                    exports = mapOf(
                        "echo" to wasm2kt.ast.WitWorldItem.FunctionItem(
                            wasm2kt.ast.WitFunction(
                                name = "echo",
                                kind = wasm2kt.ast.WitFunctionKind.Freestanding(),
                                params = listOf(wasm2kt.ast.WitParam("x", wasm2kt.ast.WitTypeRef.Id(0))),
                                result = wasm2kt.ast.WitTypeRef.Id(0),
                            ),
                        ),
                    ),
                ),
            ),
        )

        val world33 = WitToKotlinPoetConverter(buildFlagsWit(33), "com.example.flags")
            .generate().associate { it.name to it.content }.getValue("AppWorld")
        assertTrue("val raw: ULong = 0uL" in world33, world33)
        assertTrue("(1uL shl 32)" in world33, world33)
        val lowWrite33 = world33.indexOf("writer.int(raw.toInt())")
        val highWrite33 = world33.indexOf("writer.int((raw shr 32).toInt())")
        assertTrue(lowWrite33 >= 0 && highWrite33 > lowWrite33, world33)
        assertTrue("((reader.int().toULong() and 0xFFFF_FFFFuL) or (reader.int().toULong() shl 32))" in world33, world33)

        val world64 = WitToKotlinPoetConverter(buildFlagsWit(64), "com.example.flags")
            .generate().associate { it.name to it.content }.getValue("AppWorld")
        assertTrue("val raw: ULong = 0uL" in world64, world64)
        assertTrue("(1uL shl 63)" in world64, world64)
        val lowWrite64 = world64.indexOf("writer.int(raw.toInt())")
        val highWrite64 = world64.indexOf("writer.int((raw shr 32).toInt())")
        assertTrue(lowWrite64 >= 0 && highWrite64 > lowWrite64, world64)
        assertTrue("((reader.int().toULong() and 0xFFFF_FFFFuL) or (reader.int().toULong() shl 32))" in world64, world64)

        val aotConverter = WitToKotlinPoetConverter(buildFlagsWit(64), "com.example.flags", aotDirectMode = true)
        val aotWorld64 = aotConverter.generate().associate { it.name to it.content }.getValue("AppWorld")
        assertTrue("val raw: ULong = 0uL" in aotWorld64, aotWorld64)
        assertFalse("fun writeTo" in aotWorld64, aotWorld64)
        assertFalse("fun read(" in aotWorld64, aotWorld64)
        val flagsInfo = aotConverter.aotModel!!.typeCatalog.get(0, exportContext = true)
        assertEquals(
            wasm2kt.generator.AotTypeInfo.FlagsInfo(
                className = com.squareup.kotlinpoet.ClassName("com.example.flags", "WideFlags"),
                useULong = true,
                flagCount = 64,
            ),
            flagsInfo,
        )

        val aotConverter33 = WitToKotlinPoetConverter(buildFlagsWit(33), "com.example.flags", aotDirectMode = true)
        val aotWorld33 = aotConverter33.generate().associate { it.name to it.content }.getValue("AppWorld")
        assertTrue("val raw: ULong = 0uL" in aotWorld33, aotWorld33)
        assertFalse("fun writeTo" in aotWorld33, aotWorld33)
        assertFalse("fun read(" in aotWorld33, aotWorld33)
        assertEquals(
            wasm2kt.generator.AotTypeInfo.FlagsInfo(
                className = com.squareup.kotlinpoet.ClassName("com.example.flags", "WideFlags"),
                useULong = true,
                flagCount = 33,
            ),
            aotConverter33.aotModel!!.typeCatalog.get(0, exportContext = true),
        )
    }

    @Test
    fun `nested own guest resources are tracked and marked moved while borrows are not`() {
        val wit = WitResolve(
            packages = listOf(wasm2kt.ast.WitPackage("example:nested@0.1.0", mapOf("api" to 0))),
            interfaces = listOf(
                wasm2kt.ast.WitInterface(
                    name = "api",
                    types = mapOf("item" to 0, "holder" to 3, "choice" to 4),
                    functions = mapOf(
                        "consume-holder" to wasm2kt.ast.WitFunction(
                            name = "consume-holder",
                            kind = wasm2kt.ast.WitFunctionKind.Freestanding(),
                            params = listOf(wasm2kt.ast.WitParam("h", wasm2kt.ast.WitTypeRef.Id(3))),
                        ),
                        "consume-choice" to wasm2kt.ast.WitFunction(
                            name = "consume-choice",
                            kind = wasm2kt.ast.WitFunctionKind.Freestanding(),
                            params = listOf(wasm2kt.ast.WitParam("c", wasm2kt.ast.WitTypeRef.Id(4))),
                        ),
                        "consume-list" to wasm2kt.ast.WitFunction(
                            name = "consume-list",
                            kind = wasm2kt.ast.WitFunctionKind.Freestanding(),
                            params = listOf(wasm2kt.ast.WitParam("items", wasm2kt.ast.WitTypeRef.Id(5))),
                        ),
                    ),
                    `package` = 0,
                ),
            ),
            types = listOf(
                wasm2kt.ast.WitTypeDef("item", wasm2kt.ast.WitTypeDefKind.Resource, wasm2kt.ast.WitTypeOwner(`interface` = 0)),
                wasm2kt.ast.WitTypeDef(null, wasm2kt.ast.WitTypeDefKind.Handle(wasm2kt.ast.HandleKind.OWN, 0), null),
                wasm2kt.ast.WitTypeDef(null, wasm2kt.ast.WitTypeDefKind.Handle(wasm2kt.ast.HandleKind.BORROW, 0), null),
                wasm2kt.ast.WitTypeDef(
                    "holder",
                    wasm2kt.ast.WitTypeDefKind.Record(
                        listOf(
                            wasm2kt.ast.WitField("owned", wasm2kt.ast.WitTypeRef.Id(1)),
                            wasm2kt.ast.WitField("borrowed", wasm2kt.ast.WitTypeRef.Id(2)),
                        ),
                    ),
                    wasm2kt.ast.WitTypeOwner(`interface` = 0),
                ),
                wasm2kt.ast.WitTypeDef(
                    "choice",
                    wasm2kt.ast.WitTypeDefKind.Variant(
                        listOf(
                            wasm2kt.ast.WitVariantCase("none"),
                            wasm2kt.ast.WitVariantCase("some", wasm2kt.ast.WitTypeRef.Id(1)),
                        ),
                    ),
                    wasm2kt.ast.WitTypeOwner(`interface` = 0),
                ),
                wasm2kt.ast.WitTypeDef(null, wasm2kt.ast.WitTypeDefKind.ListType(wasm2kt.ast.WitTypeRef.Id(1)), null),
            ),
            worlds = listOf(
                wasm2kt.ast.WitWorld(
                    name = "app",
                    exports = mapOf("example:nested/api@0.1.0" to wasm2kt.ast.WitWorldItem.InterfaceRef(0)),
                ),
            ),
        )
        val api = WitToKotlinPoetConverter(wit, "com.example.nested").generate()
            .associate { it.name to it.content }
            .getValue("Api")
        assertTrue("internal fun writeTo(writer: WitWriter, __moved: MutableList<() -> Unit>?)" in api, api)
        assertTrue("`value`: Choice," in api || "value: Choice," in api, api)
        assertTrue("__moved?.add { __res" in api && ".markMoved() }" in api, api)
        assertTrue("writer.int((this.borrowed).handleFor(null))" in api, api)
        assertTrue("val __moved = ArrayList<() -> Unit>()" in api, api)
        assertTrue("for (__m in __moved) __m()" in api, api)
        assertTrue("(h).writeTo(__w, __moved)" in api, api)
        assertTrue("Choice.writeTo(c, __w, __moved)" in api, api)
    }

    @Test
    fun `BackendWasmtimeSession uses Volatile isClosed and guards suspending checks`() {
        val support = generate("roundtrip").getValue("WitSupport")
        val backend = support.substringAfter("class BackendWasmtimeSession").substringBefore("class InMemoryWasmtimeSession")
        assertTrue("@Volatile\n  var isClosed: Boolean = false" in backend || Regex("""@Volatile\s+var isClosed:\s*Boolean\s*=\s*false""").containsMatchIn(backend), backend)
        val invokeSusp = backend.substringAfter("override suspend fun <R> invokeSuspending").substringBefore("override suspend fun <R> invokeMethodSuspending")
        assertTrue("synchronized(this) { check(!isClosed)" in invokeSusp, invokeSusp)
        val withBackendSusp = backend.substringAfter("override suspend fun <R> withBackendSuspending").substringBefore("override fun <R> withBackend")
        assertTrue("synchronized(this) { check(!isClosed)" in withBackendSusp, withBackendSusp)
    }

    @Test
    fun `non-AOT generated code uses listLength and gates arg array allocation on usesArgArray`() {
        val wit = WitResolve(
            types = listOf(
                wasm2kt.ast.WitTypeDef("empty", wasm2kt.ast.WitTypeDefKind.Record(emptyList()), wasm2kt.ast.WitTypeOwner(world = 0)),
                wasm2kt.ast.WitTypeDef(null, wasm2kt.ast.WitTypeDefKind.ListType(wasm2kt.ast.WitTypeRef.Id(0)), null),
                wasm2kt.ast.WitTypeDef(null, wasm2kt.ast.WitTypeDefKind.ListType(wasm2kt.ast.WitTypeRef.Primitive("string")), null),
                wasm2kt.ast.WitTypeDef(null, wasm2kt.ast.WitTypeDefKind.StreamType(null, null), null),
            ),
            worlds = listOf(
                wasm2kt.ast.WitWorld(
                    name = "app",
                    exports = mapOf(
                        "echo" to wasm2kt.ast.WitWorldItem.FunctionItem(
                            wasm2kt.ast.WitFunction(
                                name = "echo",
                                kind = wasm2kt.ast.WitFunctionKind.Freestanding(),
                                params = listOf(
                                    wasm2kt.ast.WitParam("a", wasm2kt.ast.WitTypeRef.Id(1)),
                                    wasm2kt.ast.WitParam("b", wasm2kt.ast.WitTypeRef.Id(2)),
                                ),
                                result = wasm2kt.ast.WitTypeRef.Id(1),
                            ),
                        ),
                        "unit-stream" to wasm2kt.ast.WitWorldItem.FunctionItem(
                            wasm2kt.ast.WitFunction(
                                name = "unit-stream",
                                kind = wasm2kt.ast.WitFunctionKind.Freestanding(),
                                result = wasm2kt.ast.WitTypeRef.Id(3),
                            ),
                        ),
                    ),
                ),
            ),
        )
        val files = WitToKotlinPoetConverter(wit, "com.example.wire").generate().associate { it.name to it.content }
        val world = files.getValue("AppWorld")
        val support = files.getValue("WitSupport")
        assertTrue("__r.listLength(0)" in world, world)
        assertTrue("__sr0.listLength(0)" in world, world)
        assertTrue("if (session.runtimeSession.usesArgArray) arrayOf<Any?>(a, b) else emptyArray<Any?>()" in world, world)
        assertTrue("val usesArgArray: Boolean" in support, support)
        assertTrue("override val usesArgArray: Boolean\n    get() = delegate.usesArgArray" in support || Regex("""override val usesArgArray:\s*Boolean\s+get\(\)\s*=\s*delegate\.usesArgArray""").containsMatchIn(support), support)
        assertTrue("override val usesArgArray: Boolean = true" in support, support)
    }

    @Test
    fun `cyclic type aliases throw IllegalArgumentException in generator`() {
        val wit = WitResolve(
            types = listOf(
                wasm2kt.ast.WitTypeDef("a", wasm2kt.ast.WitTypeDefKind.TypeAlias(wasm2kt.ast.WitTypeRef.Id(1)), wasm2kt.ast.WitTypeOwner(world = 0)),
                wasm2kt.ast.WitTypeDef("b", wasm2kt.ast.WitTypeDefKind.TypeAlias(wasm2kt.ast.WitTypeRef.Id(0)), wasm2kt.ast.WitTypeOwner(world = 0)),
                wasm2kt.ast.WitTypeDef(null, wasm2kt.ast.WitTypeDefKind.ListType(wasm2kt.ast.WitTypeRef.Id(0)), null),
            ),
            worlds = listOf(
                wasm2kt.ast.WitWorld(
                    name = "cyclic",
                    exports = mapOf(
                        "f" to wasm2kt.ast.WitWorldItem.FunctionItem(
                            wasm2kt.ast.WitFunction(
                                name = "f",
                                kind = wasm2kt.ast.WitFunctionKind.Freestanding(),
                                params = listOf(wasm2kt.ast.WitParam("x", wasm2kt.ast.WitTypeRef.Id(2))),
                            ),
                        ),
                    ),
                ),
            ),
        )
        val err = assertFailsWith<IllegalArgumentException> {
            WitToKotlinPoetConverter(wit, "com.example.cyclic").generate()
        }
        assertTrue("Cyclic type alias" in err.message.orEmpty(), err.message)
    }

    @Test
    fun `handle-bearing stream and future bindings track moved guest resources, pass session, and preserve direct passthrough`() {
        val wit = WitResolve(
            packages = listOf(wasm2kt.ast.WitPackage("example:handles@0.1.0")),
            interfaces = listOf(
                wasm2kt.ast.WitInterface(
                    name = "api",
                    `package` = 0,
                    types = mapOf(
                        "item" to 0,
                        "holder" to 5,
                        "payload" to 9,
                    ),
                    functions = mapOf(
                        "produce-items" to wasm2kt.ast.WitFunction(
                            name = "produce-items",
                            kind = wasm2kt.ast.WitFunctionKind.Freestanding(isAsync = true),
                            result = wasm2kt.ast.WitTypeRef.Id(2),
                        ),
                        "consume-items" to wasm2kt.ast.WitFunction(
                            name = "consume-items",
                            kind = wasm2kt.ast.WitFunctionKind.Freestanding(isAsync = true),
                            params = listOf(wasm2kt.ast.WitParam("xs", wasm2kt.ast.WitTypeRef.Id(2))),
                            result = wasm2kt.ast.WitTypeRef.Primitive("u32"),
                        ),
                        "produce-result-future" to wasm2kt.ast.WitFunction(
                            name = "produce-result-future",
                            kind = wasm2kt.ast.WitFunctionKind.Freestanding(isAsync = true),
                            result = wasm2kt.ast.WitTypeRef.Id(4),
                        ),
                        "consume-result-future" to wasm2kt.ast.WitFunction(
                            name = "consume-result-future",
                            kind = wasm2kt.ast.WitFunctionKind.Freestanding(isAsync = true),
                            params = listOf(wasm2kt.ast.WitParam("f", wasm2kt.ast.WitTypeRef.Id(4))),
                            result = wasm2kt.ast.WitTypeRef.Primitive("u32"),
                        ),
                        "get-holder" to wasm2kt.ast.WitFunction(
                            name = "get-holder",
                            kind = wasm2kt.ast.WitFunctionKind.Freestanding(isAsync = true),
                            result = wasm2kt.ast.WitTypeRef.Id(5),
                        ),
                        "pass-composite" to wasm2kt.ast.WitFunction(
                            name = "pass-composite",
                            kind = wasm2kt.ast.WitFunctionKind.Freestanding(isAsync = true),
                            params = listOf(
                                wasm2kt.ast.WitParam("h", wasm2kt.ast.WitTypeRef.Id(5)),
                                wasm2kt.ast.WitParam("p", wasm2kt.ast.WitTypeRef.Id(9)),
                            ),
                        ),
                        "nested-streams" to wasm2kt.ast.WitFunction(
                            name = "nested-streams",
                            kind = wasm2kt.ast.WitFunctionKind.Freestanding(isAsync = true),
                            params = listOf(wasm2kt.ast.WitParam("s", wasm2kt.ast.WitTypeRef.Id(7))),
                            result = wasm2kt.ast.WitTypeRef.Id(7),
                        ),
                    ),
                ),
            ),
            types = listOf(
                // 0: resource item (guest-defined in exported interface)
                wasm2kt.ast.WitTypeDef("item", wasm2kt.ast.WitTypeDefKind.Resource, wasm2kt.ast.WitTypeOwner(`interface` = 0)),
                // 1: own<item>
                wasm2kt.ast.WitTypeDef(null, wasm2kt.ast.WitTypeDefKind.Handle(kind = wasm2kt.ast.HandleKind.OWN, resourceId = 0), null),
                // 2: stream<own<item>>
                wasm2kt.ast.WitTypeDef(null, wasm2kt.ast.WitTypeDefKind.StreamType(wasm2kt.ast.WitTypeRef.Id(1), null), null),
                // 3: result<own<item>, u32>
                wasm2kt.ast.WitTypeDef(null, wasm2kt.ast.WitTypeDefKind.ResultType(wasm2kt.ast.WitTypeRef.Id(1), wasm2kt.ast.WitTypeRef.Primitive("u32")), null),
                // 4: future<result<own<item>, u32>>
                wasm2kt.ast.WitTypeDef(null, wasm2kt.ast.WitTypeDefKind.FutureType(wasm2kt.ast.WitTypeRef.Id(3)), null),
                // 5: record holder { items: stream<own<item>> }
                wasm2kt.ast.WitTypeDef(
                    "holder",
                    wasm2kt.ast.WitTypeDefKind.Record(listOf(wasm2kt.ast.WitField("items", wasm2kt.ast.WitTypeRef.Id(2)))),
                    wasm2kt.ast.WitTypeOwner(`interface` = 0),
                ),
                // 6: stream<u8>
                wasm2kt.ast.WitTypeDef(null, wasm2kt.ast.WitTypeDefKind.StreamType(wasm2kt.ast.WitTypeRef.Primitive("u8"), null), null),
                // 7: stream<stream<u8>>
                wasm2kt.ast.WitTypeDef(null, wasm2kt.ast.WitTypeDefKind.StreamType(wasm2kt.ast.WitTypeRef.Id(6), null), null),
                // 8: future<u32>
                wasm2kt.ast.WitTypeDef(null, wasm2kt.ast.WitTypeDefKind.FutureType(wasm2kt.ast.WitTypeRef.Primitive("u32")), null),
                // 9: variant payload { bytes(stream<u8>), fut(future<u32>) }
                wasm2kt.ast.WitTypeDef(
                    "payload",
                    wasm2kt.ast.WitTypeDefKind.Variant(
                        listOf(
                            wasm2kt.ast.WitVariantCase("bytes", wasm2kt.ast.WitTypeRef.Id(6)),
                            wasm2kt.ast.WitVariantCase("fut", wasm2kt.ast.WitTypeRef.Id(8)),
                        ),
                    ),
                    wasm2kt.ast.WitTypeOwner(`interface` = 0),
                ),
            ),
            worlds = listOf(
                wasm2kt.ast.WitWorld(
                    name = "app",
                    exports = mapOf("example:handles/api@0.1.0" to wasm2kt.ast.WitWorldItem.InterfaceRef(0)),
                ),
            ),
        )
        val api = WitToKotlinPoetConverter(wit, "com.example.handles").generate()
            .associate { it.name to it.content }
            .getValue("Api")
        // Decoder passes session into witStream/witFuture element decoders and Holder.read
        assertTrue("Item(session, __sr0.int())" in api, api)
        assertTrue("Item(session, __fr0.int())" in api, api)
        assertTrue("Holder.read(__r, session)" in api, api)
        // Direct passthrough via WitReadableHandle.find + peekHandleFor + commitTransfer
        assertTrue("WitReadableHandle.find(" in api, api)
        assertTrue(".peekHandleFor(ComponentBackend.current())" in api, api)
        assertTrue(".commitTransfer()" in api, api)
        // Chunk-local move tracking + session check for own<item> inside stream and future encoders
        assertTrue(".handleFor(session)" in api, api)
        assertTrue(".markMoved()" in api, api)
        // Nested stream<stream<u8>> uses distinct reader variables __sr0 and __sr1
        assertTrue("__sr0" in api && "__sr1" in api, api)
        // Record and Variant containing stream/future emit deferred writeTo(writer, __moved) and use peekHandleFor + commitTransfer
        assertTrue("(h).writeTo(__w, __moved)" in api, api)
        assertTrue("Payload.writeTo(p, __w, __moved)" in api, api)
        assertTrue("internal fun writeTo(writer: WitWriter, __moved: MutableList<() -> Unit>?)" in api, api)
        assertTrue("internal fun writeTo(\n      `value`: Payload," in api, api)
        assertTrue("__moved?.add { __rh0.commitTransfer() }" in api, api)
    }

    @Test
    fun `map AST parsing accepts 2-element arrays and rejects invalid shapes`() {
        val valid = WitResolve.parse(
            """
            {
              "worlds": [],
              "interfaces": [],
              "types": [
                {"name": null, "kind": {"map": ["string", "u32"]}, "owner": null},
                {"name": null, "kind": {"map": ["string", 0]}, "owner": null}
              ],
              "packages": []
            }
            """.trimIndent(),
        )
        val inner = valid.types[0].kind as wasm2kt.ast.WitTypeDefKind.MapType
        assertEquals(wasm2kt.ast.WitTypeRef.Primitive("string"), inner.key)
        assertEquals(wasm2kt.ast.WitTypeRef.Primitive("u32"), inner.value)
        val nested = valid.types[1].kind as wasm2kt.ast.WitTypeDefKind.MapType
        assertEquals(wasm2kt.ast.WitTypeRef.Primitive("string"), nested.key)
        assertEquals(wasm2kt.ast.WitTypeRef.Id(0), nested.value)

        for (badKind in listOf(
            """{"map": "string"}""",
            """{"map": ["string"]}""",
            """{"map": ["string", "u32", "bool"]}""",
        )) {
            assertFailsWith<kotlinx.serialization.SerializationException>("expected failure for $badKind") {
                WitResolve.parse("""{"worlds":[],"interfaces":[],"types":[{"name":null,"kind":$badKind,"owner":null}],"packages":[]}""")
            }
        }
    }

    @Test
    fun `map types generate Map signatures, KDoc, and JVM-17 LinkedHashMap wire codecs`() {
        val wit = WitResolve.parse(
            """
            {
              "worlds": [{
                "name": "map-demo",
                "imports": {},
                "exports": {
                  "echo-opt": {"function": {"name": "echo-opt", "kind": "freestanding", "params": [{"name": "m", "type": 1}], "result": 1}},
                  "echo-nested": {"function": {"name": "echo-nested", "kind": "freestanding", "params": [{"name": "m", "type": 4}], "result": 4}}
                }
              }],
              "interfaces": [],
              "types": [
                {"name": null, "kind": {"option": "string"}, "owner": null},
                {"name": null, "kind": {"map": ["s16", 0]}, "owner": null},
                {"name": null, "kind": {"list": "u8"}, "owner": null},
                {"name": null, "kind": {"map": ["string", 2]}, "owner": null},
                {"name": null, "kind": {"map": ["string", 3]}, "owner": null}
              ],
              "packages": []
            }
            """.trimIndent(),
        )
        val world = WitToKotlinPoetConverter(wit, "com.example.mapdemo")
            .generate()
            .associate { it.name to it.content }
            .getValue("MapDemoWorld")
        assertTrue("fun echoOpt(m: Map<Short, String?>): Map<Short, String?>" in world, world)
        assertTrue("fun echoNested(m: Map<String, Map<String, ByteArray>>): Map<String, Map<String, ByteArray>>" in world, world)
        assertTrue("map<s16, option<string>>" in world, world)
        assertTrue("map<string, map<string, list<u8>>>" in world, world)
        assertTrue("LinkedHashMap<" in world, world)
        assertFalse("newLinkedHashMap" in world, "must stay JVM 17 / Android API 26 compatible")
    }
}
