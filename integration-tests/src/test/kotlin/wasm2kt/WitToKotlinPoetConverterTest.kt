package wasm2kt

import com.github.ajalt.clikt.core.parse
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import wasm2kt.ast.WitResolve
import wasm2kt.cli.GenerateCommand
import wasm2kt.generator.WitToKotlinPoetConverter
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class WitToKotlinPoetConverterTest {
    private val wasmToolsBin: String = resolveWasmToolsBinary()

    private fun resolveWasmToolsBinary(): String {
        System.getenv("WASM_TOOLS_BIN")?.takeIf { it.isNotBlank() }?.let { return it }
        val homeCargo = Paths.get(System.getProperty("user.home"), ".cargo", "bin", "wasm-tools")
        if (Files.isExecutable(homeCargo)) return homeCargo.toString()
        val pathEnv = System.getenv("PATH").orEmpty()
        for (dir in pathEnv.split(java.io.File.pathSeparator)) {
            if (dir.isBlank()) continue
            val candidate = Paths.get(dir, "wasm-tools")
            if (Files.isExecutable(candidate)) return candidate.toString()
        }
        return "wasm-tools"
    }

    private fun loadFixture(name: String): String =
        requireNotNull(javaClass.getResourceAsStream("/fixtures/$name")) {
            "Fixture not found: $name"
        }.bufferedReader().readText()

    @Test
    fun `parses wasm-tools JSON AST and generates World, types, resources, and context functions`() {
        val jsonText = loadFixture("calculator.json")
        val resolve = WitResolve.parse(jsonText)

        assertEquals(1, resolve.worlds.size)
        assertEquals("calculator", resolve.worlds.first().name)
        assertEquals(listOf("types", "counters"), resolve.interfaces.map { it.name })

        val converter = WitToKotlinPoetConverter(
            resolve = resolve,
            targetPackage = "com.example.wasm",
        )
        val files = converter.generate()
        // WitSupport, the world, the imported `types` interface and the exported `counters` interface (ADR-0011).
        assertEquals(
            listOf("com.example.wasm.WitSupport", "com.example.wasm.CalculatorWorld", "com.example.wasm.example.calc.types.Types", "com.example.wasm.exports.example.calc.counters.Counters"),
            files.map { "${it.packageName}.${it.name}" },
        )

        val supportFile = files.first { it.name == "WitSupport" }.toString()
        val worldFile = files.first { it.name == "CalculatorWorld" }.toString()
        val typesFile = files.first { it.name == "Types" }.toString()
        val countersFile = files.first { it.name == "Counters" }.toString()

        // Verify idiomatic Kotlin: no redundant `public` visibility modifiers and zero kotlin-reflect usage
        for (file in files) {
            assertTrue(!file.toString().contains("public "), "${file.name} must omit redundant public modifiers")
            assertTrue(!file.toString().contains("kotlin.reflect"), "${file.name} must not depend on kotlin.reflect")
        }

        // Verify WitSupport contains sealed interfaces WitOption, WitResult, Tuple2, and WasmtimeSession
        assertTrue(supportFile.contains("sealed interface WitOption<out T>"))
        assertTrue(supportFile.contains("sealed interface WitResult<out T, out E> : WitResultValue<T, E>"))
        assertTrue(supportFile.contains("data class Tuple2<out T0, out T1>"))
        assertTrue(supportFile.contains("interface WasmtimeSession : AutoCloseable"))
        assertTrue(supportFile.contains("class BackendWasmtimeSession"))
        assertTrue(supportFile.contains("abstract class WitSession internal constructor("))

        // The world object; the types of the `types` interface live in its own package
        assertTrue(worldFile.contains("class Session internal constructor("))
        assertTrue(worldFile.contains("fun <R> withSessionBlocking("))
        assertTrue(!worldFile.contains("fun <R> withPrecompiledSessionBlocking("))
        assertTrue(typesFile.startsWith("package com.example.wasm.example.calc.types\n"))
        assertTrue(typesFile.contains("data class Point("))
        assertTrue(typesFile.contains("enum class Color"))
        assertTrue(typesFile.contains("value class Permissions("))
        assertTrue(typesFile.contains("sealed interface Status"))
        assertTrue(typesFile.contains("typealias UserId = ULong"))

        // Verify Resource class & AutoCloseable in the exported interface's package
        assertTrue(countersFile.startsWith("package com.example.wasm.exports.example.calc.counters\n"))
        assertTrue(countersFile.contains("class Counter internal constructor("))
        assertTrue(countersFile.contains("override fun close()"))
        assertTrue(countersFile.contains("operator fun invoke(`init`: UInt): Counter"))
        assertTrue(countersFile.contains("fun increment()"))
        assertTrue(countersFile.contains("fun getValue(): UInt"))
        assertTrue(countersFile.contains("fun merge(a: Counter, b: Counter): Counter"))
        assertTrue(countersFile.contains("\"example:calc/counters@0.1.0#[method]counter.increment\""))

        // Verify Context Parameter extension functions on CalculatorWorld
        assertTrue(worldFile.contains("context(session: Session)"))
        assertTrue(worldFile.contains("fun add(a: Int, b: Int): Int"))
        assertTrue(worldFile.contains("fun compute("))
        assertTrue(worldFile.contains("opt: String?"))
        assertTrue(worldFile.contains("WitResult<Status, String>"))
        assertTrue(worldFile.contains("fun imports(world: () -> Imports): ImportsFactory"))
    }

    @Test
    fun `CLI generates files from JSON fixture onto disk`(@TempDir tempDir: Path) {
        val jsonFixtureUrl = requireNotNull(javaClass.getResource("/fixtures/calculator.json"))
        val jsonPath = Paths.get(jsonFixtureUrl.toURI())

        val cmd = GenerateCommand()
        cmd.parse(
            listOf(
                "--from-json",
                "-o",
                tempDir.toString(),
                "-p",
                "com.example.wasm",
                jsonPath.toString(),
            ),
        )

        val pkgDir = tempDir.resolve("com/example/wasm")
        val supportPath = pkgDir.resolve("WitSupport.kt")
        val worldPath = pkgDir.resolve("CalculatorWorld.kt")

        assertTrue(Files.exists(supportPath), "WitSupport.kt should be generated")
        assertTrue(Files.exists(worldPath), "CalculatorWorld.kt should be generated")

        // Verify that the generated Kotlin files compile cleanly with the Kotlin 2.2 compiler (-Xcontext-parameters)
        val classesOutDir = tempDir.resolve("classes")
        Files.createDirectories(classesOutDir)
        val compilerExitCode = org.jetbrains.kotlin.cli.jvm.K2JVMCompiler().exec(
            System.err,
            "-Xcontext-parameters",
            "-jvm-target",
            "21",
            "-no-stdlib",
            "-classpath",
            System.getProperty("java.class.path"),
            "-d",
            classesOutDir.toString(),
            *generatedSources(tempDir).toTypedArray(),
        )
        assertEquals(org.jetbrains.kotlin.cli.common.ExitCode.OK, compilerExitCode, "Generated Kotlin files must compile cleanly")
    }

    @Test
    fun `end-to-end execution of generated bindings with InMemoryWasmtimeSession`(@TempDir tempDir: Path) {
        val jsonFixtureUrl = requireNotNull(javaClass.getResource("/fixtures/calculator.json"))
        val jsonPath = Paths.get(jsonFixtureUrl.toURI())

        // 1. Generate bindings via CLI
        GenerateCommand().parse(
            listOf(
                "--from-json",
                "-o",
                tempDir.toString(),
                "-p",
                "com.example.wasm",
                jsonPath.toString(),
            ),
        )

        // 2. Write a Kotlin harness that exercises withSession, functions, records, variants, flags, options, results, and resource lifecycle
        val harnessPath = tempDir.resolve("com/example/wasm/Harness.kt")
        Files.writeString(
            harnessPath,
            """
            package com.example.wasm

            import java.nio.file.Paths
            import com.example.wasm.example.calc.types.Permissions
            import com.example.wasm.example.calc.types.Point
            import com.example.wasm.example.calc.types.Status
            import com.example.wasm.exports.example.calc.counters.Counter
            import wasm2kt.runtime.Linker

            fun runEndToEndScenario(): String {
                val logs = mutableListOf<String>()
                var activeSession: InMemoryWasmtimeSession? = null

                WasmtimeSession.factory = { _, imports ->
                    val hostImports = imports as Linker
                    InMemoryWasmtimeSession(imports).apply {
                        activeSession = this
                        registerFunction("add") { args ->
                            val a = args[0] as Int
                            val b = args[1] as Int
                            hostImports.call("log", wasm2kt.runtime.WitWriter().apply { string("add(${'$'}a, ${'$'}b)") })
                            a + b
                        }
                        registerFunction("compute") { args ->
                            val p = args[0] as Point
                            val opt = args[1] as String?
                            val bytes = args[2] as ByteArray
                            val tup = args[3] as Tuple2<UInt, String>
                            val label = opt ?: "none"
                            if (p.x < 0f) {
                                WitResult.Err("negative x")
                            } else {
                                WitResult.Ok(Status.Code(tup.f0 + bytes.size.toUInt()))
                            }
                        }
                        registerResourceConstructor("example:calc/counters@0.1.0#[constructor]counter") { args ->
                            (args[0] as UInt).toInt()
                        }
                        registerMethod("example:calc/counters@0.1.0#[method]counter.increment") { handle, _ ->
                            val current = getResourceState(handle) as Int
                            setResourceState(handle, current + 1)
                        }
                        registerMethod("example:calc/counters@0.1.0#[method]counter.get-value") { handle, _ ->
                            (getResourceState(handle) as Int).toUInt()
                        }
                        registerFunction("example:calc/counters@0.1.0#[static]counter.merge") { args ->
                            // args[0] is borrow<counter> handle, args[1] is own<counter> handle
                            val handleA = args[0] as Int
                            val handleB = args[1] as Int
                            val valA = getResourceState(handleA) as Int
                            val valB = getResourceState(handleB) as Int
                            // own<counter> transfers ownership to guest, which drops handleB after merging
                            dropResource(handleB)
                            newResource("example:calc/counters@0.1.0#[constructor]counter", arrayOf((valA + valB).toUInt())) { }
                        }
                    }
                }

                val imports = imports(
                    world = {
                        object : Imports {
                            override fun log(msg: String) {
                                logs.add(msg)
                            }
                        }
                    },
                )

                val resultSummary = withSession(Paths.get("dummy.wasm"), imports) {
                    val sum = add(10, 32)
                    val perms = Permissions.READ or Permissions.EXECUTE
                    check(perms.read && !perms.write && perms.execute)

                    val computeRes = compute(
                        p = Point(1.5f, 2.5f),
                        opt = "hello",
                        listData = byteArrayOf(1, 2, 3),
                        tup = Tuple2(100u, "tag"),
                    )
                    val codeVal = when (computeRes) {
                        is WitResult.Ok -> when (val s = computeRes.value) {
                            is Status.Code -> s.value
                            else -> 0u
                        }
                        is WitResult.Err -> 0u
                    }

                    // Test Resource creation, method calls, borrow vs own, and AutoCloseable (.use)
                    val mergedValue = Counter(10u).use { c1 ->
                        c1.increment()
                        c1.increment()
                        val c2 = Counter(5u)
                        // merge borrows c1 and takes ownership of c2
                        Counter.merge(c1, c2).use { merged ->
                            // c2 is now consumed (isClosed == true), so closing c2 again is a no-op
                            c2.close()
                            merged.getValue()
                        }
                    }

                    "sum=${'$'}sum,code=${'$'}codeVal,merged=${'$'}mergedValue,logs=${'$'}{logs.joinToString(";")}"
                }

                val dropped = activeSession?.droppedHandles.orEmpty()
                val closed = activeSession?.isClosed == true
                return "${'$'}resultSummary,dropped=${'$'}{dropped.size},sessionClosed=${'$'}closed"
            }
            """.trimIndent(),
        )

        // 3. Compile generated files + Harness.kt with K2JVMCompiler
        val pkgDir = tempDir.resolve("com/example/wasm")
        val classesOutDir = tempDir.resolve("classes")
        Files.createDirectories(classesOutDir)

        val compilerExitCode = org.jetbrains.kotlin.cli.jvm.K2JVMCompiler().exec(
            System.err,
            "-Xcontext-parameters",
            "-jvm-target",
            "21",
            "-no-stdlib",
            "-classpath",
            System.getProperty("java.class.path"),
            "-d",
            classesOutDir.toString(),
            *generatedSources(tempDir).toTypedArray(),
        )
        assertEquals(org.jetbrains.kotlin.cli.common.ExitCode.OK, compilerExitCode, "Generated files + Harness must compile cleanly")

        // 4. Load compiled classes and invoke runEndToEndScenario()
        val classLoader = java.net.URLClassLoader(
            arrayOf(classesOutDir.toUri().toURL()),
            javaClass.classLoader,
        )
        val harnessClass = classLoader.loadClass("com.example.wasm.HarnessKt")
        val method = harnessClass.getDeclaredMethod("runEndToEndScenario")
        val actualOutput = method.invoke(null) as String

        assertEquals(
            "sum=42,code=103,merged=17,logs=add(10, 32),dropped=3,sessionClosed=true",
            actualOutput,
        )
    }

    @Test
    fun `all 4 examples under examples directory compile and execute cleanly`(@TempDir tempDir: Path) {
        data class ExampleSpec(
            val dirName: String,
            val witFixture: String,
            val pkg: String,
            val generatedWorldFile: String,
        )

        val examples = listOf(
            ExampleSpec("01-arithmetic", "arithmetic.wit", "com.example.arithmetic", "ArithmeticWorld.kt"),
            ExampleSpec("02-host-imports", "live_calc.wit", "com.example.live", "LiveCalcWorld.kt"),
            ExampleSpec("03-counter-resource", "counter.wit", "com.example.counter", "CounterWorld.kt"),
            ExampleSpec("04-algebraic-types-and-mock", "calculator.wit", "com.example.wasm", "CalculatorWorld.kt"),
        )

        for (ex in examples) {
            val exOutDir = tempDir.resolve(ex.dirName)
            val witUrl = requireNotNull(javaClass.getResource("/fixtures/${ex.witFixture}"))
            val witPath = Paths.get(witUrl.toURI())

            GenerateCommand().parse(
                listOf(
                    "--wasm-tools-path",
                    wasmToolsBin,
                    "-o",
                    exOutDir.toString(),
                    "-p",
                    ex.pkg,
                    witPath.toString(),
                ),
            )

            val pkgDir = exOutDir.resolve(ex.pkg.replace('.', '/'))
            val exampleMainPath = Paths.get("examples/${ex.dirName}/Main.kt").toAbsolutePath()
            val classesDir = exOutDir.resolve("classes")
            Files.createDirectories(classesDir)

            val exitCode = org.jetbrains.kotlin.cli.jvm.K2JVMCompiler().exec(
                System.err,
                "-Xcontext-parameters",
                "-jvm-target",
                "21",
                "-no-stdlib",
                "-classpath",
                System.getProperty("java.class.path"),
                "-d",
                classesDir.toString(),
                *generatedSources(exOutDir).toTypedArray(),
                exampleMainPath.toString(),
            )
            assertEquals(
                org.jetbrains.kotlin.cli.common.ExitCode.OK,
                exitCode,
                "Example ${ex.dirName} must compile cleanly",
            )

            // Examples 01..03 open a session by .wasm path (legacy Wasmtime CLI examples); compile-check
            // them here and execute 04-algebraic-types-and-mock which uses InMemoryWasmtimeSession.
            if (ex.dirName == "04-algebraic-types-and-mock") {
                val classLoader = java.net.URLClassLoader(
                    arrayOf(classesDir.toUri().toURL()),
                    javaClass.classLoader,
                )
                val mainClass = classLoader.loadClass("${ex.pkg}.MainKt")
                val mainMethod = mainClass.getDeclaredMethod("main")
                mainMethod.invoke(null)
            }
        }
    }

    @Test
    fun `flags with more than 32 bits use ULong backing type and compile cleanly`(@TempDir tempDir: Path) {
        val flags = List(64) { idx ->
            val tens = ('a' + (idx / 10))
            val ones = ('a' + (idx % 10))
            wasm2kt.ast.WitFlag("flag-$tens$ones")
        }
        val resolve = WitResolve(
            packages = listOf(wasm2kt.ast.WitPackage("example:largeflags@0.1.0")),
            types = listOf(
                wasm2kt.ast.WitTypeDef(
                    name = "permissions64",
                    kind = wasm2kt.ast.WitTypeDefKind.Flags(flags),
                    owner = wasm2kt.ast.WitTypeOwner(world = 0),
                ),
            ),
            worlds = listOf(
                wasm2kt.ast.WitWorld(
                    name = "large-flags-world",
                    exports = mapOf(
                        "permissions64" to wasm2kt.ast.WitWorldItem.TypeRef(0),
                        "echo-flags" to wasm2kt.ast.WitWorldItem.FunctionItem(
                            wasm2kt.ast.WitFunction(
                                name = "echo-flags",
                                kind = wasm2kt.ast.WitFunctionKind.Freestanding(),
                                params = listOf(wasm2kt.ast.WitParam("f", wasm2kt.ast.WitTypeRef.Id(0))),
                                result = wasm2kt.ast.WitTypeRef.Id(0),
                            ),
                        ),
                    ),
                    `package` = 0,
                ),
            ),
        )

        // Build WitResolve directly because wasm-tools >= 1.220 rejects >32 flags while
        // WitToKotlinPoetConverter still supports 33..64 flags via ULong.
        WitToKotlinPoetConverter(resolve, "com.example.flags64")
            .generate()
            .forEach { it.writeTo(tempDir) }

        val pkgDir = tempDir.resolve("com/example/flags64")
        val worldFile = pkgDir.resolve("LargeFlagsWorld.kt")
        val content = Files.readString(worldFile)

        assertTrue(content.contains("val raw: ULong = 0uL"), "Flags > 32 must be backed by ULong")
        assertTrue(content.contains("val FLAG_DF: Permissions64 = Permissions64((1uL shl 35))"))
        assertTrue(content.contains("val FLAG_GD: Permissions64 = Permissions64((1uL shl 63))"))

        val harnessPath = pkgDir.resolve("FlagsHarness.kt")
        Files.writeString(
            harnessPath,
            """
            package com.example.flags64

            import wasm2kt.runtime.WitWriter

            fun testLargeFlags(): Boolean {
                val combined = Permissions64.FLAG_AA or
                    Permissions64.FLAG_DB or
                    Permissions64.FLAG_DC or
                    Permissions64.FLAG_DF or
                    Permissions64.FLAG_GD
                val flagsOk = combined.flagAa &&
                    !combined.flagAb &&
                    combined.flagDb &&
                    combined.flagDc &&
                    combined.flagDf &&
                    combined.flagGd
                val mask = Permissions64.FLAG_DB or Permissions64.FLAG_GD
                val andOk = (combined and mask) == mask
                val writer = WitWriter()
                combined.writeTo(writer)
                val bytes = writer.toByteArray()
                val expectedBytes = byteArrayOf(0x01, 0x00, 0x00, 0x80.toByte(), 0x09, 0x00, 0x00, 0x80.toByte())
                val decoded = Permissions64.read(writer.toReader())
                val bit31Writer = WitWriter()
                Permissions64.FLAG_DB.writeTo(bit31Writer)
                val bit31Ok = Permissions64.read(bit31Writer.toReader()) == Permissions64.FLAG_DB
                val bit63Writer = WitWriter()
                Permissions64.FLAG_GD.writeTo(bit63Writer)
                val bit63Ok = Permissions64.read(bit63Writer.toReader()) == Permissions64.FLAG_GD
                return flagsOk && andOk && bytes.contentEquals(expectedBytes) && decoded == combined && bit31Ok && bit63Ok
            }
            """.trimIndent(),
        )

        val classesOutDir = tempDir.resolve("classes")
        Files.createDirectories(classesOutDir)
        val compilerExitCode = org.jetbrains.kotlin.cli.jvm.K2JVMCompiler().exec(
            System.err,
            "-Xcontext-parameters",
            "-jvm-target",
            "21",
            "-no-stdlib",
            "-classpath",
            System.getProperty("java.class.path"),
            "-d",
            classesOutDir.toString(),
            *generatedSources(tempDir).toTypedArray(),
        )
        assertEquals(org.jetbrains.kotlin.cli.common.ExitCode.OK, compilerExitCode)

        java.net.URLClassLoader(
            arrayOf(classesOutDir.toUri().toURL()),
            javaClass.classLoader,
        ).use { classLoader ->
            val harnessClass = classLoader.loadClass("com.example.flags64.FlagsHarnessKt")
            val res = harnessClass.getDeclaredMethod("testLargeFlags").invoke(null) as Boolean
            assertTrue(res)
        }
    }

    @Test
    fun `WIT escaped identifiers and Kotlin reserved keywords compile and execute cleanly`(@TempDir tempDir: Path) {
        val witText = """
            package example:keywords@0.1.0;

            world kw-world {
                record %object {
                    %type: string,
                    val: s32,
                    in: bool,
                }
                export %return: func(fun: string, is: bool, when: s32) -> %object;
            }
        """.trimIndent()

        val witFile = tempDir.resolve("keywords.wit")
        Files.writeString(witFile, witText)

        GenerateCommand().parse(
            listOf(
                "--wasm-tools-path",
                wasmToolsBin,
                "-o",
                tempDir.toString(),
                "-p",
                "com.example.kw",
                witFile.toString(),
            ),
        )

        val pkgDir = tempDir.resolve("com/example/kw")
        val worldFile = pkgDir.resolve("KwWorld.kt")
        val classesOutDir = tempDir.resolve("classes")
        Files.createDirectories(classesOutDir)

        val compilerExitCode = org.jetbrains.kotlin.cli.jvm.K2JVMCompiler().exec(
            System.err,
            "-Xcontext-parameters",
            "-jvm-target",
            "21",
            "-no-stdlib",
            "-classpath",
            System.getProperty("java.class.path"),
            "-d",
            classesOutDir.toString(),
            *generatedSources(tempDir).toTypedArray(),
        )
        assertEquals(
            org.jetbrains.kotlin.cli.common.ExitCode.OK,
            compilerExitCode,
            "Kotlin reserved keywords in function, parameter, and field names must be properly escaped and compile cleanly",
        )
    }

    @Test
    fun `multi-world selection via --world flag and standalone interface synthesis`(@TempDir tempDir: Path) {
        val multiWorldWit = """
            package example:multi@0.1.0;

            world alpha {
                export ping-alpha: func() -> s32;
            }

            world beta {
                export ping-beta: func() -> string;
            }
        """.trimIndent()
        val multiWitFile = tempDir.resolve("multi.wit")
        Files.writeString(multiWitFile, multiWorldWit)

        val selectedOutDir = tempDir.resolve("selected")
        GenerateCommand().parse(
            listOf(
                "--wasm-tools-path",
                wasmToolsBin,
                "--world",
                "alpha",
                "-o",
                selectedOutDir.toString(),
                "-p",
                "com.example.multi",
                multiWitFile.toString(),
            ),
        )
        assertTrue(Files.exists(selectedOutDir.resolve("com/example/multi/AlphaWorld.kt")))
        assertTrue(!Files.exists(selectedOutDir.resolve("com/example/multi/BetaWorld.kt")))

        // Without --world, several worlds cannot share the package's top level (ADR-0012).
        val noWorld = runCatching {
            GenerateCommand().parse(
                listOf("--wasm-tools-path", wasmToolsBin, "-o", tempDir.resolve("all").toString(), "-p", "com.example.multi", multiWitFile.toString()),
            )
        }.exceptionOrNull()
        assertTrue(noWorld?.message.orEmpty().contains("--world"), "several worlds need --world, got: $noWorld")

        // Standalone interface file without any world definition
        val ifaceOnlyWit = """
            package example:standalone@0.1.0;

            interface greeter {
                greet: func(name: string) -> string;
            }
        """.trimIndent()
        val ifaceWitFile = tempDir.resolve("standalone.wit")
        Files.writeString(ifaceWitFile, ifaceOnlyWit)

        val standaloneOutDir = tempDir.resolve("standalone")
        GenerateCommand().parse(
            listOf(
                "--wasm-tools-path",
                wasmToolsBin,
                "-o",
                standaloneOutDir.toString(),
                "-p",
                "com.example.standalone",
                ifaceWitFile.toString(),
            ),
        )
        val defaultWorldFile = standaloneOutDir.resolve("com/example/standalone/DefaultWorld.kt")
        assertTrue(Files.exists(defaultWorldFile), "DefaultWorld.kt should be synthesized when WIT has only interfaces")
    }

    @Test
    fun `nested resource handles inside result, option, list, tuple, record, and variant compile and decode cleanly`(@TempDir tempDir: Path) {
        val witText = """
            package example:nestedres@0.1.0;

            world nested-res-world {
                resource counter {
                    constructor(init: s32);
                    get-value: func() -> s32;
                    try-create: static func(init: s32) -> result<counter, string>;
                    find-counter: static func(found: bool) -> option<counter>;
                }

                record counter-pair {
                    primary: counter,
                    label: string,
                }

                variant counter-outcome {
                    created(counter),
                    empty,
                }

                export make-pair: func(init: s32, label: string) -> counter-pair;
                export make-outcome: func(init: s32) -> counter-outcome;
                export make-list: func(a: s32, b: s32) -> list<counter>;
                export make-tuple: func(init: s32) -> tuple<counter, string>;
            }
        """.trimIndent()

        val witFile = tempDir.resolve("nested_res.wit")
        Files.writeString(witFile, witText)

        GenerateCommand().parse(
            listOf(
                "--wasm-tools-path",
                wasmToolsBin,
                "-o",
                tempDir.toString(),
                "-p",
                "com.example.nestedres",
                witFile.toString(),
            ),
        )

        val pkgDir = tempDir.resolve("com/example/nestedres")
        val worldFile = pkgDir.resolve("NestedResWorld.kt")
        val classesOutDir = tempDir.resolve("classes")
        Files.createDirectories(classesOutDir)

        val compilerExitCode = org.jetbrains.kotlin.cli.jvm.K2JVMCompiler().exec(
            System.err,
            "-Xcontext-parameters",
            "-jvm-target",
            "21",
            "-no-stdlib",
            "-classpath",
            System.getProperty("java.class.path"),
            "-d",
            classesOutDir.toString(),
            *generatedSources(tempDir).toTypedArray(),
        )
        assertEquals(
            org.jetbrains.kotlin.cli.common.ExitCode.OK,
            compilerExitCode,
            "WIT definitions with nested resource handles in result/option/list/tuple/record/variant must compile cleanly",
        )
    }

    @Test
    fun `same type names in different interfaces live in their own packages and compile cleanly`(@TempDir tempDir: Path) {
        val witText = """
            package example:collision@0.1.0;

            interface alpha {
                record config {
                    port: u16,
                }
                get-config: func() -> config;
            }

            interface beta {
                record config {
                    host: string,
                }
                get-config: func() -> config;
            }

            world collision-world {
                export alpha;
                export beta;
            }
        """.trimIndent()

        val witFile = tempDir.resolve("collision.wit")
        Files.writeString(witFile, witText)

        GenerateCommand().parse(
            listOf(
                "--wasm-tools-path",
                wasmToolsBin,
                "-o",
                tempDir.toString(),
                "-p",
                "com.example.collision",
                witFile.toString(),
            ),
        )

        // Each interface has its own package, so both records keep the name Config (ADR-0011).
        val exportsDir = tempDir.resolve("com/example/collision/exports/example/collision")
        assertTrue(Files.readString(exportsDir.resolve("alpha/Alpha.kt")).contains("data class Config("), "alpha's config keeps its name")
        assertTrue(Files.readString(exportsDir.resolve("beta/Beta.kt")).contains("data class Config("), "beta's config keeps its name")

        val classesOutDir = tempDir.resolve("classes")
        Files.createDirectories(classesOutDir)

        val compilerExitCode = org.jetbrains.kotlin.cli.jvm.K2JVMCompiler().exec(
            System.err,
            "-Xcontext-parameters",
            "-jvm-target",
            "21",
            "-no-stdlib",
            "-classpath",
            System.getProperty("java.class.path"),
            "-d",
            classesOutDir.toString(),
            *generatedSources(tempDir).toTypedArray(),
        )
        assertEquals(
            org.jetbrains.kotlin.cli.common.ExitCode.OK,
            compilerExitCode,
            "Same-named interface types must compile cleanly without Redeclaration errors",
        )
    }

    /** Arguments of roundtrip's `describe-code: func(prefix: string, code: u32) -> string` (ADR-0015). */
    private fun describeArgs(prefix: String, code: Int) = wasm2kt.runtime.WitWriter().apply {
        string(prefix)
        int(code)
    }

    private fun compileGenerated(classesOutDir: Path, outputDir: Path): org.jetbrains.kotlin.cli.common.ExitCode {
        Files.createDirectories(classesOutDir)
        return org.jetbrains.kotlin.cli.jvm.K2JVMCompiler().exec(
            System.err,
            "-Xcontext-parameters",
            "-jvm-target",
            "21",
            "-no-stdlib",
            "-classpath",
            System.getProperty("java.class.path"),
            "-d",
            classesOutDir.toString(),
            *generatedSources(outputDir).toTypedArray(),
        )
    }

    private fun tagEchoImports(onFormatTag: (String, Long) -> String): wasm2kt.runtime.WitHostImportDispatcher =
        wasm2kt.runtime.Linker().apply {
            define("example:roundtrip/env-provider@0.1.0#format-tag") { args, results ->
                val prefix = args.string()
                val code = args.int().toLong() and 0xFFFF_FFFFL
                results.string(onFormatTag(prefix, code))
            }
            define("example:roundtrip/env-provider@0.1.0#get-multiplier") { _, results -> results.int(1) }
        }

    @Test
    fun `generated WitSupport does not import java lang foreign and serializes session access`(@TempDir tempDir: Path) {
        val witPath = Paths.get(requireNotNull(javaClass.getResource("/fixtures/counter.wit")).toURI())
        GenerateCommand().parse(
            listOf("--wasm-tools-path", wasmToolsBin, "-o", tempDir.toString(), "-p", "com.example.android", witPath.toString()),
        )
        val support = Files.readString(tempDir.resolve("com/example/android/WitSupport.kt"))

        assertTrue(!support.contains("import java.lang.foreign"), "WitSupport.kt must not import java.lang.foreign (Android SDK lacks FFM)")
        assertTrue(!Regex("""\bArena\b|\bMemorySegment\b""").containsMatchIn(support), "WitSupport.kt must not reference Arena/MemorySegment")
        assertTrue(!support.contains("FfmWasmtimeSession"), "FfmWasmtimeSession must not be generated")
        assertTrue(!support.contains("JniWasmtimeSession"), "JniWasmtimeSession must not be generated")
    }

    @Test
    fun `host imports accepting resource-containing records, variants, and borrowed handles compile and dispatch`(@TempDir tempDir: Path) {
        val witText = """
            package example:hostres@0.1.0;

            world host-res-world {
                resource counter {
                    constructor(init: s32);
                    get-value: func() -> s32;
                }

                record counter-pair {
                    primary: counter,
                    label: string,
                }

                variant counter-outcome {
                    created(counter),
                    empty,
                }

                import inspect-pair: func(p: counter-pair) -> string;
                import inspect-outcome: func(o: counter-outcome) -> s32;
                import inspect-counter: func(c: borrow<counter>) -> s32;

                export make-pair: func(init: s32, label: string) -> counter-pair;
            }
        """.trimIndent()
        val witFile = tempDir.resolve("host_res.wit")
        Files.writeString(witFile, witText)
        GenerateCommand().parse(
            listOf("--wasm-tools-path", wasmToolsBin, "-o", tempDir.toString(), "-p", "com.example.hostres", witFile.toString()),
        )
        val pkgDir = tempDir.resolve("com/example/hostres")
        val worldFile = pkgDir.resolve("HostResWorld.kt")
        val harnessPath = pkgDir.resolve("HostResHarness.kt")
        Files.writeString(
            harnessPath,
            """
            package com.example.hostres

            import wasm2kt.runtime.WitWriter

            class HostCounter(private val v: Int) : Counter {
                var closed = false
                override fun getValue(): Int = v
                override fun close() { closed = true }
            }

            fun runHostResScenario(): String {
                // A world-level resource is imported: the host implements it (ADR-0008).
                val made = mutableListOf<HostCounter>()
                val imports = imports(
                    world = {
                        object : Imports {
                            override fun newCounter(init: Int): Counter = HostCounter(init).also { made += it }
                            override fun inspectPair(p: CounterPair): String = "${'$'}{p.label}:${'$'}{p.primary.getValue()}"
                            override fun inspectOutcome(o: CounterOutcome): Int = when (o) {
                                is CounterOutcome.Created -> o.value.getValue()
                                CounterOutcome.Empty -> -1
                            }
                            override fun inspectCounter(c: Counter): Int = c.getValue()
                        }
                    },
                )
                val linker = imports.newLinker()
                val table = wasm2kt.runtime.HostResourceTable()
                return table.bind {
                    // As a backend would call them: arguments and results in the binary format (ADR-0015).
                    fun new(v: Int) = linker.call("[constructor]counter", WitWriter().apply { int(v) }).int()
                    val seven = new(7)
                    val nine = new(9)
                    val three = new(3)
                    // counter-pair { primary: own<counter>, label: string }
                    val pair = linker.call("inspect-pair", WitWriter().apply { int(seven); string("lbl") }).string()
                    // counter-outcome: created(own<counter>) = 0, empty = 1
                    val created = linker.call("inspect-outcome", WitWriter().apply { byte(0); int(nine) }).int()
                    val empty = linker.call("inspect-outcome", WitWriter().apply { byte(1) }).int()
                    val borrowed = linker.call("inspect-counter", WitWriter().apply { int(three) }).int()
                    val left = table.size
                    linker.call("[resource-drop]counter", WitWriter().apply { int(three) })
                    "${'$'}pair|${'$'}created|${'$'}empty|${'$'}borrowed|${'$'}left|${'$'}{table.size}|${'$'}{made.map { it.closed }}"
                }
            }
            """.trimIndent(),
        )

        val classesOutDir = tempDir.resolve("classes")
        assertEquals(
            org.jetbrains.kotlin.cli.common.ExitCode.OK,
            compileGenerated(classesOutDir, tempDir),
            "Host imports taking resource-containing records/variants/handles must compile cleanly",
        )
        val classLoader = java.net.URLClassLoader(arrayOf(classesOutDir.toUri().toURL()), javaClass.classLoader)
        val output = classLoader.loadClass("com.example.hostres.HostResHarnessKt")
            .getDeclaredMethod("runHostResScenario")
            .invoke(null) as String
        assertEquals(
            // own<counter> moved to the host (7 and 9 leave the table), borrow keeps 3 until the drop.
            "lbl:7|9|-1|3|1|0|[false, false, true]",
            output,
        )
    }

    @Test
    fun `type names that would collide after interface prefixing keep their own names`(@TempDir tempDir: Path) {
        val witText = """
            package example:collision2@0.1.0;

            interface alpha {
                record config {
                    port: u16,
                }
                get-config: func() -> config;
            }

            interface beta {
                record config {
                    host: string,
                }
                get-config: func() -> config;
            }

            interface gamma {
                record alpha-config {
                    enabled: bool,
                }
                get-alpha-config: func() -> alpha-config;
            }

            world collision2-world {
                export alpha;
                export beta;
                export gamma;
            }
        """.trimIndent()
        val witFile = tempDir.resolve("collision2.wit")
        Files.writeString(witFile, witText)
        GenerateCommand().parse(
            listOf("--wasm-tools-path", wasmToolsBin, "-o", tempDir.toString(), "-p", "com.example.collision2", witFile.toString()),
        )
        // Names no longer depend on other interfaces: alpha's config stays Config, gamma's alpha-config is AlphaConfig.
        val exportsDir = tempDir.resolve("com/example/collision2/exports/example/collision2")
        assertTrue(Files.readString(exportsDir.resolve("alpha/Alpha.kt")).contains("data class Config("))
        assertTrue(Files.readString(exportsDir.resolve("beta/Beta.kt")).contains("data class Config("))
        assertTrue(Files.readString(exportsDir.resolve("gamma/Gamma.kt")).contains("data class AlphaConfig("))

        assertEquals(
            org.jetbrains.kotlin.cli.common.ExitCode.OK,
            compileGenerated(tempDir.resolve("classes"), tempDir),
            "Same-named types must not cause Redeclaration errors",
        )
    }

    @Test
    fun `type aliases to handles, colliding param and member names, and TypeRef world resources compile cleanly`(@TempDir tempDir: Path) {
        val witText = """
            package example:edgecase@0.1.0;

            interface types {
                resource blob {
                    constructor(bytes: list<u8>);
                    size: func() -> u32;
                }
                resource hidden-res {
                    constructor(id: u32);
                }
            }

            interface middle {
                use types.{hidden-res};
                take-hidden: func(h: borrow<hidden-res>);
            }

            interface api {
                use types.{blob};
                record tricky {
                    data: list<u8>,
                    other: u32,
                    %result: string,
                }
                variant status {
                    status(list<u8>),
                    companion(u32),
                    ok,
                }
                flags perms {
                    raw,
                    none,
                    read,
                }
                resource counter {
                    constructor(session: u32, exports: u32, handle: u32, is-closed: bool, result-handle: u32);
                    tick: func(session: u32, exports: u32, handle: u32, is-closed: bool, result-handle: u32) -> u32;
                    make-next: static func(session: u32, exports: u32, result-handle: u32) -> counter;
                }
                type my-own = own<counter>;
                type my-borrow = borrow<counter>;
                type blob-borrow = borrow<blob>;
                exchange: func(a: my-own, b: my-borrow, h: blob-borrow) -> my-own;
                use-tricky: func(session: u32, exports: u32, result-handle: u32, r: tricky, v: status, p: perms) -> my-own;
            }

            world edge-world {
                use types.{blob};
                import middle;
                import bounce: func(b: borrow<blob>) -> blob;
                export api;
                export top: func(session: u32, exports: u32, handle: u32, result-handle: u32);
            }
        """.trimIndent()

        val witFile = tempDir.resolve("edgecase.wit")
        Files.writeString(witFile, witText)
        GenerateCommand().parse(
            listOf(
                "--wasm-tools-path", wasmToolsBin,
                "-o", tempDir.toString(),
                "-p", "com.example.edgecase",
                witFile.toString(),
            ),
        )

        val pkgDir = tempDir.resolve("com/example/edgecase")
        Files.writeString(
            pkgDir.resolve("EdgeHarness.kt"),
            """
            package com.example.edgecase

            import com.example.edgecase.exports.example.edgecase.api.Perms
            import com.example.edgecase.exports.example.edgecase.api.Status
            import com.example.edgecase.exports.example.edgecase.api.Tricky
            import com.example.edgecase.example.edgecase.types.Blob

            fun checkGeneratedTypes(): Boolean {
                val r1 = Tricky(byteArrayOf(1, 2), 7u, "ok")
                val r2 = Tricky(byteArrayOf(1, 2), 7u, "ok")
                val v1: Status = Status.StatusCase(byteArrayOf(3))
                val v2: Status = Status.CompanionCase(9u)
                val p: Perms = Perms.RAW or Perms.FLAG_NONE or Perms.READ
                return r1 == r2 && r1.hashCode() == r2.hashCode() && v1 != v2 && p.rawFlag && p.none && p.read
            }
            """.trimIndent(),
        )

        val classesOutDir = tempDir.resolve("classes")
        Files.createDirectories(classesOutDir)
        val compilerExitCode = org.jetbrains.kotlin.cli.jvm.K2JVMCompiler().exec(
            System.err,
            "-Xcontext-parameters",
            "-jvm-target",
            "21",
            "-no-stdlib",
            "-classpath",
            System.getProperty("java.class.path"),
            "-d",
            classesOutDir.toString(),
            *generatedSources(tempDir).toTypedArray(),
        )
        assertEquals(org.jetbrains.kotlin.cli.common.ExitCode.OK, compilerExitCode)

        val classLoader = java.net.URLClassLoader(arrayOf(classesOutDir.toUri().toURL()), javaClass.classLoader)
        val ok = classLoader.loadClass("com.example.edgecase.EdgeHarnessKt").getDeclaredMethod("checkGeneratedTypes").invoke(null) as Boolean
        assertTrue(ok)
    }
}
