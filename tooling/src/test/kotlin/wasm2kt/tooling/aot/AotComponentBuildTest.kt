@file:OptIn(InternalWasm2KtApi::class)

package wasm2kt.tooling.aot

import org.jetbrains.kotlin.cli.common.ExitCode
import org.jetbrains.kotlin.cli.jvm.K2JVMCompiler
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import wasm2kt.runtime.ComponentBackend
import wasm2kt.runtime.ComponentBackendFactory
import wasm2kt.runtime.WitHostImportDispatcher
import wasm2kt.runtime.WitReader
import wasm2kt.runtime.WitWriter
import wasm2kt.runtime.canonical.InternalWasm2KtApi
import wasm2kt.runtime.canonical.PlanSchema
import wasm2kt.runtime.chicory.ComponentPlan
import wasm2kt.tooling.PlanCheck
import java.io.ByteArrayInputStream
import java.io.DataInputStream
import java.io.File
import java.net.URLClassLoader
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.name
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class AotComponentBuildTest {
    private val fixtures: Path = Paths.get(System.getProperty("wasm2kt.fixtures"))
    private val componentsDir: Path = fixtures.resolve("decomposed")

    @Test
    fun `BuildPlan version and usesAsync match ComponentPlan and PlanCheck for all decomposed fixtures`() {
        assertEquals(PlanSchema.SUPPORTED_VERSION, BuildPlan.SUPPORTED_VERSION)
        assertEquals(PlanSchema.SUPPORTED_VERSION, ComponentPlan.SUPPORTED_VERSION)
        val dirs = componentsDir.listDirectoryEntries().filter { Files.isDirectory(it) }.sortedBy { it.name }
        assertTrue(dirs.isNotEmpty())
        for (dir in dirs) {
            val planJson = Files.readString(dir.resolve("plan.json"))
            val chicoryPlan = ComponentPlan.parse(planJson)
            val buildPlan = BuildPlan.fromDirectory(dir)
            assertEquals(chicoryPlan.usesAsync, buildPlan.usesAsync, "BuildPlan.usesAsync drifted for ${dir.name}")
            assertEquals(chicoryPlan.usesAsync, PlanCheck.usesAsync(dir), "PlanCheck.usesAsync drifted for ${dir.name}")
            if (buildPlan.trampolines.values.any { it is BuildTrampoline.Unsupported }) {
                assertTrue(PlanCheck.unsupportedFeatures(dir).isNotEmpty(), "Expected PlanCheck to report unsupported features for ${dir.name}")
            }
            assertTrue(buildPlan.modules.isNotEmpty(), "Expected modules in ${dir.name}")
            assertTrue(buildPlan.modules.all { it.file.endsWith(".wasm") }, "Expected .wasm filenames in ${dir.name}")
        }
    }

    @Test
    fun `AotComponentCompiler and AotComponentBuild support async components without Chicory or plan resources`(@TempDir dir: Path) {
        val forbiddenPrefixes = listOf(
            "kotlinx/serialization/",
            "com/dylibso/chicory/",
            "wasm2kt/runtime/chicory/",
        )
        for (asyncName in listOf("async-stream", "async-import", "async-pipeline")) {
            val workDir = dir.resolve(asyncName)
            val output = AotComponentBuild.runFromDecomposed(
                decomposedDir = componentsDir.resolve(asyncName),
                componentName = asyncName,
                packageName = "com.example.async.$asyncName".replace('-', '_'),
                workDir = workDir,
            )

            val resourceFiles = walkFiles(output.resourcesDir)
            assertTrue(
                resourceFiles.none { it.name == "plan.json" || it.name.endsWith(".meta") },
                "$asyncName resources must not contain plan.json or .meta, found $resourceFiles",
            )

            val ktFiles = walkFiles(output.kotlinDir).filter { it.name.endsWith(".kt") }
            assertTrue(ktFiles.isNotEmpty(), "$asyncName must emit Kotlin files")
            for (kt in ktFiles) {
                val text = Files.readString(kt)
                assertTrue("com.dylibso.chicory" !in text, "$kt must not reference chicory")
                assertTrue("wasm2kt.runtime.chicory" !in text, "$kt must not reference runtime.chicory")
                assertTrue("kotlinx.serialization" !in text, "$kt must not reference kotlinx.serialization")
            }

            val compiledKtDir = workDir.resolve("compiled-kotlin")
            compileKotlin(ktFiles, output.classesDir, compiledKtDir)
            val allClasses = (walkFiles(output.classesDir) + walkFiles(compiledKtDir)).filter { it.name.endsWith(".class") }
            assertTrue(allClasses.isNotEmpty())
            for (cls in allClasses) {
                for (entry in readConstantPoolUtf8s(Files.readAllBytes(cls))) {
                    for (forbidden in forbiddenPrefixes) {
                        assertTrue(
                            forbidden !in entry,
                            "Class $cls constant pool entry '$entry' references forbidden '$forbidden'",
                        )
                    }
                }
            }
        }
    }

    @Test
    fun `AotComponentBuild eliminates runtime plan, meta, Chicory, serialization, and reflection dependencies`(@TempDir dir: Path) {
        val forbiddenText = listOf(
            "kotlinx.serialization",
            "com.dylibso.chicory",
            "wasm2kt.runtime.chicory",
            "java.lang.reflect",
            "Class.forName",
            "getDeclaredMethod",
            "getDeclaredField",
            "WitWriter",
            "WitReader",
            "Lowerer",
            "Lifter",
            "ComponentBackend",
            "AotComponentBackend",
            "AotMappedImportBridge",
            "Linker",
            "ImportsFactory",
            "FuncType",
            "WitType",
            "canonical.CanonicalAbi",
            "AotRealloc",
        )
        val forbiddenConstantPoolPrefixes = listOf(
            "kotlinx/serialization/",
            "com/dylibso/chicory/",
            "wasm2kt/runtime/chicory/",
            "java/lang/reflect/",
            "wasm2kt/runtime/WitWriter",
            "wasm2kt/runtime/WitReader",
            "wasm2kt/runtime/ComponentBackend",
            "wasm2kt/runtime/Linker",
            "wasm2kt/runtime/ImportsFactory",
            "wasm2kt/runtime/aot/AotComponentBackend",
            "wasm2kt/runtime/aot/AotMappedImportBridge",
            "wasm2kt/runtime/aot/AotRealloc",
            "wasm2kt/runtime/canonical/Lowerer",
            "wasm2kt/runtime/canonical/Lifter",
            "wasm2kt/runtime/canonical/CanonicalAbi;",
            "wasm2kt/runtime/canonical/WitType",
            "wasm2kt/runtime/canonical/FuncType",
        )

        for ((name, wasmFile) in listOf(
            "roundtrip" to "roundtrip.wasm",
            "counter" to "counter.wasm",
            "hostRes" to "host-res.wasm",
            "composedStr" to "composed-str.wasm",
            "composedRes" to "composed-res.wasm",
            "abiEdge" to "abi-edge.wasm",
        )) {
            val workDir = dir.resolve(name)
            val output = AotComponentBuild.run(
                component = fixtures.resolve(wasmFile),
                componentName = name,
                packageName = "com.example.purity.$name",
                workDir = workDir,
            )

            // No plan.json or .meta in runtime resources.
            val resourceFiles = walkFiles(output.resourcesDir)
            assertTrue(
                resourceFiles.none { it.name == "plan.json" || it.name.endsWith(".meta") },
                "$name resources must not contain plan.json or .meta, found $resourceFiles",
            )

            // Generated Kotlin contains zero Chicory / kotlinx.serialization / reflection references.
            val ktFiles = walkFiles(output.kotlinDir).filter { it.name.endsWith(".kt") }
            assertTrue(ktFiles.isNotEmpty(), "$name must emit Kotlin files")
            for (kt in ktFiles) {
                val text = Files.readString(kt)
                for (token in forbiddenText) {
                    assertTrue(token !in text, "$kt must not reference '$token'")
                }
            }

            // Compile generated Kotlin and inspect every .class constant pool in both core classes and Kotlin wiring.
            val compiledKtDir = workDir.resolve("compiled-kotlin")
            compileKotlin(ktFiles, output.classesDir, compiledKtDir)

            val allClasses = walkFiles(output.classesDir) + walkFiles(compiledKtDir)
                .filter { it.name.endsWith(".class") }
            assertTrue(allClasses.isNotEmpty())
            for (cls in allClasses.filter { it.name.endsWith(".class") }) {
                val utf8Entries = readConstantPoolUtf8s(Files.readAllBytes(cls))
                for (entry in utf8Entries) {
                    for (forbidden in forbiddenConstantPoolPrefixes) {
                        assertTrue(
                            forbidden !in entry,
                            "Class $cls constant pool entry '$entry' references forbidden '$forbidden'",
                        )
                    }
                }
            }
        }
    }

    @Test
    fun `generated AOT components execute World DSL, transcoders, host resources, composed resources, and heavy modules`(@TempDir dir: Path) {
        val roundtrip = AotComponentBuild.run(fixtures.resolve("roundtrip.wasm"), "roundtrip", "com.example.aot.rt", dir.resolve("rt"))
        val counter = AotComponentBuild.run(fixtures.resolve("counter.wasm"), "counter", "com.example.aot.ct", dir.resolve("ct"))
        val composedStr = AotComponentBuild.run(fixtures.resolve("composed-str.wasm"), "composed-str", "com.example.aot.cs", dir.resolve("cs"))
        val composedRes = AotComponentBuild.run(fixtures.resolve("composed-res.wasm"), "composed-res", "com.example.aot.cr", dir.resolve("cr"))
        val hostRes = AotComponentBuild.run(fixtures.resolve("host-res.wasm"), "host-res", "com.example.aot.hr", dir.resolve("hr"))
        val heavy = AotComponentBuild.run(fixtures.resolve("heavy.wasm"), "heavy", "com.example.aot.hv", dir.resolve("hv"))

        assertTrue(Files.exists(roundtrip.classesDir.resolve("com/example/aot/rt/wasm2kt/roundtrip/Core0Instance.class")))

        val harness = dir.resolve("AotHarness.kt")
        Files.writeString(
            harness,
            """
            package harness

            import com.example.aot.rt.RoundtripComponent
            import com.example.aot.rt.describeCode
            import com.example.aot.rt.echoU64
            import com.example.aot.rt.example.roundtrip.env_provider.EnvProvider
            import com.example.aot.rt.exports.example.roundtrip.math_api.scale
            import com.example.aot.ct.CounterComponent
            import com.example.aot.ct.exports.example.counter.counter_api.Counter
            import com.example.aot.cs.ComposedStrComponent
            import com.example.aot.cr.ComposedResComponent
            import com.example.aot.hr.HostResComponent
            import com.example.aot.hr.Imports as HostResImports
            import com.example.aot.hr.Ticket
            import com.example.aot.hr.example.host_res.store.Blob
            import com.example.aot.hr.example.host_res.store.Store
            import com.example.aot.hr.exports.example.host_res.guest_api.Counter as GuestCounter
            import com.example.aot.hr.makeAndMeasure
            import com.example.aot.hr.ticketId
            import com.example.aot.hv.HeavyComponent

            fun run(): String {
                val rtImports = com.example.aot.rt.imports(
                    exampleRoundtripEnvProvider = {
                        object : EnvProvider {
                            override fun getMultiplier(): Int = 6
                            override fun formatTag(prefix: String, code: UInt): String = "${'$'}prefix#${'$'}code"
                        }
                    },
                )
                val rtOut = com.example.aot.rt.withSession(RoundtripComponent, rtImports) {
                    val scaled = scale(7)
                    val tag = describeCode("ERR", 404u)
                    val u64 = echoU64(ULong.MAX_VALUE) == ULong.MAX_VALUE
                    "${'$'}scaled,${'$'}tag,${'$'}u64"
                }

                val ctOut = com.example.aot.ct.withSession(CounterComponent) {
                    Counter(10).use { c ->
                        c.increment()
                        c.add(5)
                        c.getValue().toString()
                    }
                }

                val csOut = com.example.aot.cs.withSession(ComposedStrComponent) {
                    val s = "aé日🎌".repeat(50)
                    com.example.aot.cs.echoUtf8Utf16(s) == s &&
                        com.example.aot.cs.echoUtf16Utf8(s) == s &&
                        com.example.aot.cs.echoCompactUtf8(s) == s &&
                        com.example.aot.cs.echoUtf8Compact(s) == s
                }

                val crOut = com.example.aot.cr.withSession(ComposedResComponent) {
                    com.example.aot.cr.g()
                }

                var closedBlobs = 0
                val hrImports = com.example.aot.hr.imports(
                    exampleHostResStore = {
                        object : Store {
                            override fun newBlob(init: ByteArray): Blob = object : Blob {
                                private var bytes = init.copyOf()
                                override fun size(): UInt = bytes.size.toUInt()
                                override fun append(data: ByteArray) { bytes += data }
                                override fun read(): ByteArray = bytes
                                override fun close() { closedBlobs++ }
                            }
                            override fun blobMerge(a: Blob, b: Blob): Blob {
                                val merged = a.read() + b.read()
                                b.close()
                                return newBlob(merged)
                            }
                            override fun log(msg: String) {}
                            override fun find(name: String): Blob? = null
                        }
                    },
                    world = {
                        object : HostResImports {
                            override fun newTicket(id: UInt): Ticket = object : Ticket {
                                override fun id(): UInt = id
                                override fun close() {}
                            }
                        }
                    },
                )
                val hrOut = com.example.aot.hr.withSession(HostResComponent, hrImports) {
                    val sz = makeAndMeasure(byteArrayOf(1, 2), byteArrayOf(3, 4))
                    val t = ticketId(77u)
                    GuestCounter(10).use { gc ->
                        gc.poke()
                        "${'$'}sz:${'$'}t:${'$'}{gc.value()}:${'$'}closedBlobs"
                    }
                }

                val hvOut = com.example.aot.hv.withSession(HeavyComponent) {
                    com.example.aot.hv.lcgSum(1u, 100u).toString()
                }

                return "${'$'}rtOut;${'$'}ctOut;${'$'}csOut;${'$'}crOut;${'$'}hrOut;${'$'}hvOut"
            }
            """.trimIndent(),
        )

        val compiledOut = dir.resolve("compiled-harness")
        val allOutputs = listOf(roundtrip, counter, composedStr, composedRes, hostRes, heavy)
        val ktFiles = allOutputs.flatMap { out -> walkFiles(out.kotlinDir).filter { it.name.endsWith(".kt") } } + listOf(harness)
        val extraClasspath = allOutputs.map { it.classesDir }
        compileKotlin(ktFiles, extraClasspath, compiledOut)

        val urls = (listOf(compiledOut) + allOutputs.flatMap { listOf(it.classesDir, it.resourcesDir) })
            .map { it.toUri().toURL() }
            .toTypedArray()
        val result = URLClassLoader(urls, javaClass.classLoader).use { loader ->
            loader.loadClass("harness.AotHarnessKt").getDeclaredMethod("run").invoke(null) as String
        }
        val parts = result.split(";")
        assertEquals(listOf("42,ERR#404,true", "16", "true", "1", "4:77:11:1"), parts.dropLast(1))
        assertTrue(parts.last().toULong() > 0uL, "Expected positive lcgSum result, got ${parts.last()}")
    }

    @Test
    fun `AOT component with an unsupported type instantiates and fails only when invoked`(@TempDir dir: Path) {
        val decomposed = dir.resolve("decomposed")
        val classesDir = dir.resolve("classes")
        val resourcesDir = dir.resolve("resources")
        val kotlinDir = dir.resolve("kotlin")
        wasm2kt.tooling.Decomposer.decompose(fixtures.resolve("fixed-length-list.wasm"), decomposed)
        val compiled = AotComponentCompiler.compile(decomposed, classesDir, resourcesDir, "com.example.aot.fll.wasm2kt")
        AotComponentCodegen.generateComponentOnly(
            outputDir = kotlinDir,
            componentName = "fixed-length-list",
            packageName = "com.example.aot.fll",
            compiled = compiled,
            internalPackage = "com.example.aot.fll.wasm2kt",
        )
        val ktFiles = walkFiles(kotlinDir).filter { it.name.endsWith(".kt") }
        val compiledOut = dir.resolve("compiled")
        compileKotlin(ktFiles, listOf(classesDir), compiledOut)

        val urls = arrayOf(compiledOut.toUri().toURL(), classesDir.toUri().toURL(), resourcesDir.toUri().toURL())
        URLClassLoader(urls, javaClass.classLoader).use { loader ->
            val factoryClass = loader.loadClass("com.example.aot.fll.FixedLengthListComponent")
            val factory = factoryClass.getField("INSTANCE").get(null) as ComponentBackendFactory
            factory.instantiate(null as WitHostImportDispatcher?).use { backend ->
                assertEquals(42, backend.invoke(backend.resolve("answer"), WitWriter().toReader()).int())
                val e = runCatching {
                    backend.invoke(backend.resolve("take"), WitWriter().apply { int(1); int(2) }.toReader())
                }.exceptionOrNull()
                assertTrue(
                    e is UnsupportedOperationException && "not supported by the AOT backend" in (e.message ?: ""),
                    "Expected UnsupportedOperationException mentioning AOT backend, got $e",
                )
                assertEquals(42, backend.invoke(backend.resolve("answer"), WitWriter().toReader()).int(), "the instance stays usable")
            }
        }
    }

    private fun compileKotlin(sources: List<Path>, extraClassesDirs: Path, outDir: Path) =
        compileKotlin(sources, listOf(extraClassesDirs), outDir)

    private fun compileKotlin(sources: List<Path>, extraClassesDirs: List<Path>, outDir: Path) {
        Files.createDirectories(outDir)
        val cp = (listOf(System.getProperty("java.class.path")) + extraClassesDirs.map { it.toString() })
            .joinToString(File.pathSeparator)
        val args = listOf(
            "-Xcontext-parameters",
            "-jvm-target",
            "17",
            "-no-stdlib",
            "-classpath",
            cp,
            "-d",
            outDir.toString(),
        ) + sources.map { it.toString() }
        val exit = K2JVMCompiler().exec(System.err, *args.toTypedArray())
        assertEquals(ExitCode.OK, exit, "Generated AOT sources must compile")
    }

    @Test
    fun `AotComponentCompiler compileInMemory matches compile without writing files`(@TempDir dir: Path) {
        val decomposed = componentsDir.resolve("roundtrip")
        val diskClasses = dir.resolve("disk-classes")
        val diskResources = dir.resolve("disk-resources")
        val disk = AotComponentCompiler.compile(
            decomposedDir = decomposed,
            classesDir = diskClasses,
            resourcesDir = diskResources,
            packageName = "com.example.inmem",
        )
        val inMemory = AotComponentCompiler.compileInMemory(
            decomposedDir = decomposed,
            packageName = "com.example.inmem",
        )
        assertEquals(disk.plan.modules.size, inMemory.plan.modules.size)
        assertEquals(disk.modules.keys, inMemory.modules.keys)
        for ((idx, diskMod) in disk.modules) {
            assertEquals(diskMod.stats, inMemory.modules[idx]?.stats)
        }
        assertEquals(disk.irModules.keys, inMemory.irModules.keys)
    }

    private fun walkFiles(root: Path): List<Path> =
        if (!Files.exists(root)) emptyList()
        else Files.walk(root).use { s -> s.filter { Files.isRegularFile(it) }.toList().sorted() }

    /** Reads every `CONSTANT_Utf8` entry in a JVM `.class` file constant pool. */
    private fun readConstantPoolUtf8s(bytes: ByteArray): List<String> {
        val dis = DataInputStream(ByteArrayInputStream(bytes))
        val magic = dis.readInt()
        check(magic == 0xCAFEBABE.toInt()) { "Not a class file" }
        dis.readUnsignedShort() // minor
        dis.readUnsignedShort() // major
        val cpCount = dis.readUnsignedShort()
        val utf8s = ArrayList<String>()
        var i = 1
        while (i < cpCount) {
            when (val tag = dis.readUnsignedByte()) {
                1 -> utf8s.add(dis.readUTF())
                3, 4 -> dis.readInt()
                5, 6 -> {
                    dis.readLong()
                    i++ // 8-byte constants occupy two CP slots
                }
                7, 8, 16, 19, 20 -> dis.readUnsignedShort()
                9, 10, 11, 12, 17, 18 -> {
                    dis.readUnsignedShort()
                    dis.readUnsignedShort()
                }
                15 -> {
                    dis.readUnsignedByte()
                    dis.readUnsignedShort()
                }
                else -> error("Unknown constant pool tag $tag at index $i")
            }
            i++
        }
        return utf8s
    }

    @Test
    fun `Phase 2 AOT bindings reject ComponentBackendFactory and Path at compile time`(@TempDir dir: Path) {
        val output = AotComponentBuild.run(
            component = fixtures.resolve("arithmetic.wasm"),
            componentName = "arithmetic",
            packageName = "com.example.aot.typesafety",
            workDir = dir.resolve("arith"),
        )
        val genKt = walkFiles(output.kotlinDir).filter { it.name.endsWith(".kt") }
        for ((name, snippet) in listOf(
            "backendFactory" to """
                import wasm2kt.runtime.ComponentBackendFactory
                fun bad(f: ComponentBackendFactory) {
                    com.example.aot.typesafety.openSession(f)
                }
            """.trimIndent(),
            "pathArg" to """
                import java.nio.file.Path
                fun bad(p: Path) {
                    com.example.aot.typesafety.openSession(p)
                }
            """.trimIndent(),
        )) {
            val badFile = dir.resolve("Bad_$name.kt")
            Files.writeString(badFile, snippet)
            val cp = (listOf(System.getProperty("java.class.path")) + output.classesDir.toString()).joinToString(File.pathSeparator)
            val outDir = dir.resolve("out-$name")
            Files.createDirectories(outDir)
            val args = arrayOf(
                "-Xcontext-parameters",
                "-jvm-target",
                "17",
                "-no-stdlib",
                "-classpath",
                cp,
                "-d",
                outDir.toString(),
                *(genKt + badFile).map { it.toString() }.toTypedArray(),
            )
            val errBuf = java.io.ByteArrayOutputStream()
            val exit = K2JVMCompiler().exec(java.io.PrintStream(errBuf), *args)
            assertTrue(exit != ExitCode.OK, "Expected compile failure for $name, but compiled cleanly")
        }
    }

    @Test
    fun `DirectAotComponentEmitter omits syncDepth and non-trapping flat lift guardGuest when unnecessary`(@TempDir dir: Path) {
        // 1. Component without enter-sync-call (arithmetic) uses enterDirectNoSync / exitDirectNoSync and single guardGuest.
        val arithOut = AotComponentBuild.run(
            component = fixtures.resolve("arithmetic.wasm"),
            componentName = "arithmetic",
            packageName = "com.example.aot.emit.arith",
            workDir = dir.resolve("arith"),
        )
        val arithComp = Files.readString(arithOut.kotlinDir.resolve("com/example/aot/emit/arith/ArithmeticComponent.kt"))
        assertTrue("rt.enterDirectNoSync()" in arithComp, "Expected enterDirectNoSync in ArithmeticComponent:\n$arithComp")
        assertTrue("rt.exitDirectNoSync()" in arithComp, "Expected exitDirectNoSync in ArithmeticComponent:\n$arithComp")
        assertTrue("syncDepth" !in arithComp, "Unexpected syncDepth in ArithmeticComponent:\n$arithComp")
        assertTrue("rt.enterDirect()" !in arithComp, "Unexpected enterDirect() in ArithmeticComponent:\n$arithComp")
        assertEquals(1, Regex("""rt\.guardGuest\b""").findAll(extractFunBody(arithComp, "add")).count())

        // 2. Roundtrip exports consolidate call, lift, and post-return into a single guardGuest block.
        val rtOut = AotComponentBuild.run(
            component = fixtures.resolve("roundtrip.wasm"),
            componentName = "roundtrip",
            packageName = "com.example.aot.emit.rt",
            workDir = dir.resolve("rt"),
        )
        val rtComp = Files.readString(rtOut.kotlinDir.resolve("com/example/aot/emit/rt/RoundtripComponent.kt"))
        assertTrue("rt.enterDirectNoSync()" in rtComp)
        assertTrue("syncDepth" !in rtComp)
        assertEquals(1, Regex("""rt\.guardGuest\b""").findAll(extractFunBody(rtComp, "echoU64")).count())
        assertEquals(1, Regex("""rt\.guardGuest\b""").findAll(extractFunBody(rtComp, "scale")).count())
        assertEquals(1, Regex("""rt\.guardGuest\b""").findAll(extractFunBody(rtComp, "describeCode")).count())
        assertEquals(1, Regex("""rt\.guardGuest\b""").findAll(extractFunBody(rtComp, "checkEven")).count())
        // Roundtrip has unmapped host imports -> keeps withoutLeaving in __alloc_0, omits AotRealloc.
        assertTrue("rt.guard.withoutLeaving" in rtComp, "Expected withoutLeaving in RoundtripComponent")
        assertTrue("AotRealloc" !in rtComp, "Unexpected AotRealloc in RoundtripComponent")

        // 3. Char lift consolidates into a single guardGuest block alongside scalar returns.
        val abiOut = AotComponentBuild.run(
            component = fixtures.resolve("abi-edge.wasm"),
            componentName = "abi-edge",
            packageName = "com.example.aot.emit.abi",
            workDir = dir.resolve("abi"),
        )
        val abiComp = Files.readString(abiOut.kotlinDir.resolve("com/example/aot/emit/abi/AbiEdgeComponent.kt"))
        assertEquals(1, Regex("""rt\.guardGuest\b""").findAll(extractFunBody(abiComp, "charFrom")).count())
        assertEquals(1, Regex("""rt\.guardGuest\b""").findAll(extractFunBody(abiComp, "listLen")).count())
        assertTrue("rt.guard.withoutLeaving" in abiComp, "Expected withoutLeaving in AbiEdgeComponent")
        assertTrue("AotRealloc" !in abiComp, "Unexpected AotRealloc in AbiEdgeComponent")

        // 4. Component with enter-sync-call trampoline retains enterDirect() / exitDirect(syncDepth).
        val syncCallDecomposed = dir.resolve("sync-call-decomposed")
        Files.createDirectories(syncCallDecomposed)
        val srcDir = componentsDir.resolve("arithmetic")
        Files.copy(srcDir.resolve("core0.wasm"), syncCallDecomposed.resolve("core0.wasm"))
        Files.copy(srcDir.resolve("wit.json"), syncCallDecomposed.resolve("wit.json"))
        val origPlan = Files.readString(srcDir.resolve("plan.json"))
        val syncCallPlan = origPlan.replace(
            "\"trampolines\": []",
            "\"trampolines\": [{ \"index\": 0, \"kind\": \"enter-sync-call\" }]",
        )
        assertTrue(origPlan != syncCallPlan)
        Files.writeString(syncCallDecomposed.resolve("plan.json"), syncCallPlan)

        val syncCallOut = AotComponentBuild.runFromDecomposed(
            decomposedDir = syncCallDecomposed,
            componentName = "arithmetic",
            packageName = "com.example.aot.emit.synccall",
            workDir = dir.resolve("synccall"),
        )
        val syncCallComp = Files.readString(syncCallOut.kotlinDir.resolve("com/example/aot/emit/synccall/ArithmeticComponent.kt"))
        assertTrue("val syncDepth = rt.enterDirect()" in syncCallComp, "Expected enterDirect in sync-call component:\n$syncCallComp")
        assertTrue("rt.exitDirect(syncDepth)" in syncCallComp, "Expected exitDirect(syncDepth) in sync-call component:\n$syncCallComp")
        assertTrue("enterDirectNoSync" !in syncCallComp, "Unexpected enterDirectNoSync in sync-call component")
        assertTrue("withoutLeaving" !in syncCallComp, "Unexpected withoutLeaving when only enter-sync-call exists")
    }

    @Test
    fun `DirectAotComponentEmitter eliminates AotRealloc, packPtrLen, withoutLeaving, and duplicate guardGuest when unnecessary`(@TempDir dir: Path) {
        // 1. Components without host imports or resource intrinsics omit AotRealloc, packPtrLen,
        //    withoutLeaving, and duplicate guardGuest blocks, using static __alloc_0 instead.
        for ((name, wasmFile, pkg) in listOf(
            Triple("types", "types.wasm", "com.example.aot.noleave.types"),
            Triple("overhead-wat", "overhead-wat.wasm", "com.example.aot.noleave.ow"),
            Triple("overhead-rust", "overhead-rust.wasm", "com.example.aot.noleave.or"),
        )) {
            val workDir = dir.resolve(name)
            val out = AotComponentBuild.run(
                component = fixtures.resolve(wasmFile),
                componentName = name,
                packageName = pkg,
                workDir = workDir,
            )
            val compName = wasm2kt.tooling.ComponentCodegen.componentObjectName(name)
            val compFile = out.kotlinDir.resolve("${pkg.replace('.', '/')}/$compName.kt")
            val src = Files.readString(compFile)
            for (forbidden in listOf(
                "AotRealloc",
                "realloc_0",
                "packPtrLen",
                "withoutLeaving",
                "rt.lowerString",
                "rt.lowerByteArray",
                "rt.runPostReturn",
                "rt.alloc(",
            )) {
                assertTrue(forbidden !in src, "$name: unexpected '$forbidden' in $compFile")
            }
            assertTrue("private fun __alloc_0(" in src, "$name: expected private fun __alloc_0 in $compFile")
            val exportMatches = Regex("""override fun __export_\d+_([A-Za-z0-9_]+)\(""").findAll(src).toList()
            assertTrue(exportMatches.isNotEmpty(), "$name: expected export methods")
            for (m in exportMatches) {
                val body = extractFunBody(src, m.groupValues[1])
                assertEquals(
                    1,
                    Regex("""rt\.guardGuest\b""").findAll(body).count(),
                    "$name.${m.groupValues[1]} must have exactly 1 rt.guardGuest:\n$body",
                )
            }
            val compiledKtDir = workDir.resolve("compiled-kotlin")
            val ktFiles = walkFiles(out.kotlinDir).filter { it.name.endsWith(".kt") }
            compileKotlin(ktFiles, out.classesDir, compiledKtDir)
            for (cls in walkFiles(compiledKtDir).filter { it.name.endsWith(".class") }) {
                for (entry in readConstantPoolUtf8s(Files.readAllBytes(cls))) {
                    assertTrue(
                        "wasm2kt/runtime/aot/AotRealloc" !in entry,
                        "$name: class $cls constant pool unexpectedly references AotRealloc: $entry",
                    )
                }
            }
        }

        // 2. Component with ResourceNew intrinsic (and no LowerImport) retains withoutLeaving in __alloc_0 and post-return.
        val resOnlyDecomposed = dir.resolve("res-only-decomposed")
        Files.createDirectories(resOnlyDecomposed)
        val typesSrc = componentsDir.resolve("types")
        Files.copy(typesSrc.resolve("core0.wasm"), resOnlyDecomposed.resolve("core0.wasm"))
        Files.copy(typesSrc.resolve("wit.json"), resOnlyDecomposed.resolve("wit.json"))
        val typesPlan = Files.readString(typesSrc.resolve("plan.json"))
        val resOnlyPlan = typesPlan
            .replace(
                "\"trampolines\": []",
                "\"trampolines\": [{ \"index\": 0, \"kind\": \"resource-new\", \"table\": 0 }]",
            )
            .replace(
                "\"resourceTables\": []",
                "\"resourceTables\": [{ \"index\": 0, \"resource\": 0, \"imported\": false, \"abstract\": false, \"instance\": 0 }]",
            )
        assertTrue(typesPlan != resOnlyPlan)
        Files.writeString(resOnlyDecomposed.resolve("plan.json"), resOnlyPlan)
        val resOnlyOut = AotComponentBuild.runFromDecomposed(
            decomposedDir = resOnlyDecomposed,
            componentName = "types",
            packageName = "com.example.aot.resonly",
            workDir = dir.resolve("res-only"),
        )
        val resOnlySrc = Files.readString(resOnlyOut.kotlinDir.resolve("com/example/aot/resonly/TypesComponent.kt"))
        val allocStart = resOnlySrc.indexOf("private fun __alloc_0(")
        assertTrue(allocStart >= 0, "Expected __alloc_0 in TypesComponent")
        val allocNext = Regex("""\n\s*(?:override|private)\s+fun\s+""").find(resOnlySrc, allocStart + 1)
        val allocBody = if (allocNext != null) resOnlySrc.substring(allocStart, allocNext.range.first) else resOnlySrc.substring(allocStart)
        assertTrue("rt.guard.withoutLeaving" in allocBody, "Expected withoutLeaving in __alloc_0:\n$allocBody")
        val echoNameBody = extractFunBody(resOnlySrc, "echoName")
        assertTrue("rt.guard.withoutLeaving" in echoNameBody, "Expected withoutLeaving in post-return of echoName:\n$echoNameBody")
        assertTrue("AotRealloc" !in resOnlySrc, "Unexpected AotRealloc without mapped imports")

        // 3. Component with mapped ADR-0014 imports retains AotRealloc wiring and withoutLeaving.
        val mappedOut = AotComponentBuild.runFromDecomposed(
            decomposedDir = componentsDir.resolve("same-name"),
            componentName = "same-name",
            packageName = "com.example.aot.mapped",
            workDir = dir.resolve("mapped"),
            interfaceMappings = mapOf("example:http/types@0.1.0" to "com.example.mapped.http"),
        )
        val mappedSrc = Files.readString(mappedOut.kotlinDir.resolve("com/example/aot/mapped/SameNameComponent.kt"))
        assertTrue("AotRealloc" in mappedSrc, "Expected AotRealloc when mapped imports exist")
        assertTrue("realloc_0 = AotRealloc" in mappedSrc, "Expected realloc_0 lambda when mapped imports exist")
        assertTrue(".realloc = realloc_0" in mappedSrc, "Expected opt.realloc = realloc_0 wiring")
        assertTrue("rt.guard.withoutLeaving" in mappedSrc, "Expected withoutLeaving when mapped imports exist")
    }

    @Test
    fun `DirectAotComponentEmitter hoists backingArray and uses verified accessors for fixed POD lists`(@TempDir dir: Path) {
        val typesWorkDir = dir.resolve("types-pod-list")
        val typesOut = AotComponentBuild.run(
            component = fixtures.resolve("types.wasm"),
            componentName = "types",
            packageName = "com.example.aot.podlist.types",
            workDir = typesWorkDir,
        )
        val typesSrc = Files.readString(typesOut.kotlinDir.resolve("com/example/aot/podlist/types/TypesComponent.kt"))
        val compactBody = extractFunBody(typesSrc, "compact")
        assertTrue(".backingArray()" in compactBody, "Expected hoisted backingArray() in compact:\n$compactBody")
        assertTrue("LinearMemory.readI32Verified(" in compactBody, "Expected readI32Verified in compact:\n$compactBody")
        assertTrue("LinearMemory.writeI32Verified(" in compactBody, "Expected writeI32Verified in compact:\n$compactBody")
        assertTrue("cursor" in compactBody && "+= 4" in compactBody && "+= 8" in compactBody, "Expected incremental cursor in compact:\n$compactBody")
        val loopBodies = extractForLoopBodies(compactBody)
        assertEquals(2, loopBodies.size, "Expected 2 POD list loops in compact:\n$compactBody")
        for (loop in loopBodies) {
            assertTrue("mem_0.load" !in loop, "Did not expect checked mem_0.load* in POD list loop:\n$loop")
            assertTrue("mem_0.store" !in loop, "Did not expect checked mem_0.store* in POD list loop:\n$loop")
        }

        // Also ensure generated Kotlin compiles cleanly against runtime-aot/runtime-canonical.
        compileKotlin(
            walkFiles(typesOut.kotlinDir).filter { it.name.endsWith(".kt") },
            typesOut.classesDir,
            typesWorkDir.resolve("compiled-kotlin"),
        )

        // Verify list<u32> in composed-str also hoists backingArray() and uses verified accessors.
        val abiOut = AotComponentBuild.run(
            component = fixtures.resolve("composed-str.wasm"),
            componentName = "composed-str",
            packageName = "com.example.aot.podlist.composed",
            workDir = dir.resolve("composed-pod-list"),
        )
        val composedSrc = Files.readString(abiOut.kotlinDir.resolve("com/example/aot/podlist/composed/ComposedStrComponent.kt"))
        val echoListBody = extractFunBody(composedSrc, "echoList")
        assertTrue(".backingArray()" in echoListBody, "Expected hoisted backingArray() in echoList (list<u32>):\n$echoListBody")
        assertTrue("LinearMemory.writeI32Verified(" in echoListBody, "Expected writeI32Verified in echoList:\n$echoListBody")
        assertTrue("LinearMemory.readI32Verified(" in echoListBody, "Expected readI32Verified in echoList:\n$echoListBody")
    }

    private fun extractForLoopBodies(source: String): List<String> {
        val out = mutableListOf<String>()
        var searchFrom = 0
        while (true) {
            val match = Regex("""for \([^)]+\) \{""").find(source, searchFrom) ?: break
            var depth = 0
            var end = match.range.last
            while (end < source.length) {
                when (source[end]) {
                    '{' -> depth++
                    '}' -> {
                        depth--
                        if (depth == 0) break
                    }
                }
                end++
            }
            out += source.substring(match.range.first, end + 1)
            searchFrom = end + 1
        }
        return out
    }

    private fun extractFunBody(source: String, exportSuffix: String): String {
        val m = Regex("""fun __export_\d+_${Regex.escape(exportSuffix)}\(""").find(source)
        assertTrue(m != null, "Missing function '__export_*_$exportSuffix' in:\n$source")
        val start = m.range.first
        val nextMember = Regex("""\n\s*(?:override|private)\s+fun\s+""").find(source, start + 1)
        return if (nextMember != null) source.substring(start, nextMember.range.first) else source.substring(start)
    }

    @Test
    fun `sync-only component with stream and future exports is classified as async and runs on Chicory and AOT`(@TempDir dir: Path) {
        val wasmBytes = syncStreamFuturePassthroughComponent()
        val wasmFile = dir.resolve("sync-transmit.wasm")
        Files.write(wasmFile, wasmBytes)

        val decomposed = dir.resolve("decomposed")
        wasm2kt.tooling.Decomposer.decompose(wasmFile, decomposed)

        assertEquals(emptyList(), PlanCheck.unsupportedFeatures(decomposed))
        assertTrue(PlanCheck.usesAsync(decomposed), "PlanCheck.usesAsync must be true for sync-only stream/future component")

        val planJson = Files.readString(decomposed.resolve("plan.json"))
        val chicoryPlan = ComponentPlan.parse(planJson)
        val buildPlan = BuildPlan.fromDirectory(decomposed)
        assertTrue(chicoryPlan.usesAsync, "ComponentPlan.usesAsync must be true")
        assertTrue(buildPlan.usesAsync, "BuildPlan.usesAsync must be true")
        assertTrue(buildPlan.trampolines.isEmpty(), "Expected no trampolines, got ${buildPlan.trampolines}")
        assertTrue(buildPlan.exports.all { !it.type.async }, "All exports should be synchronous")
        assertEquals(1, buildPlan.streamTables.size)
        assertEquals(1, buildPlan.futureTables.size)

        // Verify Chicory backend handles sync-only stream/future exports through AsyncAbi cleanly.
        wasm2kt.runtime.chicory.ChicoryComponent.fromDirectory(decomposed).instantiate(null).use { backend ->
            val streamBytes = WitWriter().apply { int(10); int(20); int(30) }.toByteArray()
            val inStream = backend.newStream(streamBytes, 3)
            val outStream = backend.invoke(backend.resolve("pass-stream"), WitWriter().apply { int(inStream) }.toReader()).int()
            val received = mutableListOf<Int>()
            while (true) {
                val chunk = backend.readStream(outStream, 2) ?: break
                repeat(chunk.length()) { received += chunk.int() }
                chunk.requireEnd()
            }
            assertEquals(listOf(10, 20, 30), received)

            val inFuture = backend.newFuture(WitWriter().apply { int(42) }.toByteArray())
            val outFuture = backend.invoke(backend.resolve("pass-future"), WitWriter().apply { int(inFuture) }.toReader()).int()
            val futureVal = backend.readFuture(outFuture)!!.int()
            assertEquals(42, futureVal)
        }

        // Verify AOT backend routes through shared AsyncAbi (not DirectAotComponentEmitter) and executes World DSL cleanly.
        val aotOut = AotComponentBuild.run(
            component = wasmFile,
            componentName = "sync-transmit",
            packageName = "com.example.aot.synctransmit",
            workDir = dir.resolve("aot"),
        )
        val harness = dir.resolve("SyncTransmitHarness.kt")
        Files.writeString(
            harness,
            """
            package harness

            import com.example.aot.synctransmit.SyncTransmitComponent
            import com.example.aot.synctransmit.passFuture
            import com.example.aot.synctransmit.passStream
            import com.example.aot.synctransmit.withSession
            import kotlinx.coroutines.CompletableDeferred
            import kotlinx.coroutines.flow.flowOf
            import kotlinx.coroutines.flow.toList
            import kotlinx.coroutines.runBlocking

            fun run(): String = withSession(SyncTransmitComponent) {
                runBlocking {
                    val items = passStream(flowOf(10u, 20u, 30u)).toList()
                    val value = passFuture(CompletableDeferred(42u)).await()
                    "stream=${'$'}items,future=${'$'}value"
                }
            }
            """.trimIndent(),
        )
        val compiledOut = dir.resolve("compiled-aot")
        val ktFiles = walkFiles(aotOut.kotlinDir).filter { it.name.endsWith(".kt") } + listOf(harness)
        compileKotlin(ktFiles, aotOut.classesDir, compiledOut)
        val urls = arrayOf(
            compiledOut.toUri().toURL(),
            aotOut.classesDir.toUri().toURL(),
            aotOut.resourcesDir.toUri().toURL(),
        )
        val result = URLClassLoader(urls, javaClass.classLoader).use { loader ->
            loader.loadClass("harness.SyncTransmitHarnessKt").getDeclaredMethod("run").invoke(null) as String
        }
        assertEquals("stream=[10, 20, 30],future=42", result)
    }

    @Test
    fun `ComponentPlan, BuildPlan, and PlanCheck classify errorContextTables-only plan as async`(@TempDir dir: Path) {
        val basePlan = Files.readString(componentsDir.resolve("arithmetic/plan.json"))
        assertTrue(!ComponentPlan.parse(basePlan).usesAsync)
        assertTrue(!BuildPlan.parse(basePlan).usesAsync)

        val errCtxPlan = basePlan.replace(
            "\"errorContextTables\": []",
            "\"errorContextTables\": [{ \"index\": 0, \"instance\": 0 }]",
        )
        assertTrue(basePlan != errCtxPlan)
        val planDir = dir.resolve("err-ctx")
        Files.createDirectories(planDir)
        Files.writeString(planDir.resolve("plan.json"), errCtxPlan)

        assertTrue(ComponentPlan.parse(errCtxPlan).usesAsync)
        assertTrue(BuildPlan.parse(errCtxPlan).usesAsync)
        assertTrue(PlanCheck.usesAsync(planDir))
    }

    private fun syncStreamFuturePassthroughComponent(): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        fun pushSection(id: Int, payload: ByteArray) {
            out.write(id)
            var n = payload.size
            while (true) {
                val b = n and 0x7f
                n = n ushr 7
                out.write(if (n == 0) b else b or 0x80)
                if (n == 0) break
            }
            out.write(payload)
        }
        fun bytes(vararg values: Int): ByteArray = ByteArray(values.size) { values[it].toByte() }

        // Component header
        out.write(bytes(0x00, 0x61, 0x73, 0x6d, 0x0d, 0x00, 0x01, 0x00))
        // Core module exporting (func (export "id") (param i32) (result i32) (local.get 0))
        pushSection(
            1,
            bytes(
                0x00, 0x61, 0x73, 0x6d, 0x01, 0x00, 0x00, 0x00,
                0x01, 0x06, 0x01, 0x60, 0x01, 0x7f, 0x01, 0x7f,
                0x03, 0x02, 0x01, 0x00,
                0x07, 0x06, 0x01, 0x02, 'i'.code, 'd'.code, 0x00, 0x00,
                0x0a, 0x06, 0x01, 0x04, 0x00, 0x20, 0x00, 0x0b,
            ),
        )
        // Core instance 0 = instantiate module 0
        pushSection(2, bytes(0x01, 0x00, 0x00, 0x00))
        // Alias core export func "id" from core instance 0 -> core func 0
        pushSection(6, bytes(0x01, 0x00, 0x00, 0x01, 0x00, 0x02, 'i'.code, 'd'.code))
        // Types: 0 = stream<u32>, 1 = future<u32>, 2 = sync func(s: 0) -> 0, 3 = sync func(f: 1) -> 1
        pushSection(
            7,
            bytes(
                0x04,
                0x66, 0x01, 0x79,
                0x65, 0x01, 0x79,
                0x40, 0x01, 0x01, 's'.code, 0x00, 0x00, 0x00,
                0x40, 0x01, 0x01, 'f'.code, 0x01, 0x00, 0x01,
            ),
        )
        // Canonical section: 2 sync lifts (no options)
        pushSection(
            8,
            bytes(
                0x02,
                0x00, 0x00, 0x00, 0x00, 0x02,
                0x00, 0x00, 0x00, 0x00, 0x03,
            ),
        )
        // Export section: "pass-stream" -> func 0, "pass-future" -> func 1
        pushSection(
            11,
            bytes(
                0x02,
                0x00, 0x0b, 'p'.code, 'a'.code, 's'.code, 's'.code, '-'.code, 's'.code, 't'.code, 'r'.code, 'e'.code, 'a'.code, 'm'.code, 0x01, 0x00, 0x00,
                0x00, 0x0b, 'p'.code, 'a'.code, 's'.code, 's'.code, '-'.code, 'f'.code, 'u'.code, 't'.code, 'u'.code, 'r'.code, 'e'.code, 0x01, 0x01, 0x00,
            ),
        )
        return out.toByteArray()
    }
}
