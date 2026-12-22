package wasm2kt

import com.github.ajalt.clikt.core.parse
import org.jetbrains.kotlin.cli.common.ExitCode
import org.jetbrains.kotlin.cli.jvm.K2JVMCompiler
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import wasm2kt.runtime.ComponentTrapException
import wasm2kt.tooling.aot.AotComponentBuild
import java.io.File
import java.net.URLClassLoader
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import kotlin.test.assertEquals

/**
 * Canonical ABI strictness (ADR-0007), synchronous resource lifetime (ADR-0008),
 * `LinearMemory` bulk boundaries, and ADR-0014 mapped import bridge checks running directly
 * through the Phase 2 static AOT World DSL (`DirectCanonicalAbi` + `<Name>Component`).
 */
class AotPhase2StrictnessTest {
    private fun fixture(name: String): Path =
        Paths.get(requireNotNull(javaClass.getResource("/fixtures/$name.wasm")).toURI())

    private fun buildCompileAndRun(
        tempDir: Path,
        fixtureName: String,
        pkg: String,
        harnessSource: String,
        libraryClasspath: List<Path> = emptyList(),
    ): String {
        val output = AotComponentBuild.run(
            component = fixture(fixtureName),
            componentName = fixtureName,
            packageName = pkg,
            workDir = tempDir.resolve("build-$fixtureName"),
            libraryClasspath = libraryClasspath,
        )
        val safeName = fixtureName.replace('-', '_')
        val harnessPath = tempDir.resolve("Harness_$safeName.kt")
        Files.writeString(harnessPath, harnessSource.trimIndent())

        val compiledDir = tempDir.resolve("compiled-kotlin-$fixtureName")
        Files.createDirectories(compiledDir)
        val sources = generatedSources(output.kotlinDir) + listOf(harnessPath.toString())
        val cpEntries = listOf(System.getProperty("java.class.path"), output.classesDir.toString()) +
            libraryClasspath.map { it.toString() }
        val exit = K2JVMCompiler().exec(
            System.err,
            "-Xcontext-parameters", "-jvm-target", "17", "-no-stdlib",
            "-classpath", cpEntries.joinToString(File.pathSeparator),
            "-d", compiledDir.toString(),
            *sources.toTypedArray(),
        )
        assertEquals(ExitCode.OK, exit, "Phase 2 strictness bindings and harness for $fixtureName must compile")

        val urls = (
            listOf(compiledDir, output.classesDir, output.resourcesDir) + libraryClasspath
            ).map { it.toUri().toURL() }.toTypedArray()
        return URLClassLoader(urls, javaClass.classLoader).use { loader ->
            loader.loadClass("$pkg.Harness_${safeName}Kt").getDeclaredMethod("run").invoke(null) as String
        }
    }

    @Test
    fun `Phase 2 abi-edge traps on bad char, enforces may_enter re-entry, and preserves host exceptions`(@TempDir tempDir: Path) {
        val pkg = "com.example.aot.p2strict.abiedge"
        val out = buildCompileAndRun(
            tempDir = tempDir,
            fixtureName = "abi-edge",
            pkg = pkg,
            harnessSource = """
            package $pkg

            import wasm2kt.runtime.ComponentTrapException

            fun run(): String {
                // 1. Guest lifting invalid char traps and poisons instance.
                val s1 = openSession(AbiEdgeComponent, imports(world = { object : Imports { override fun ping() {} } }))
                s1.use { sess ->
                    var liftTrap = false
                    var unusableAfter = false
                    context(sess) {
                        try {
                            charFrom(0xD800u)
                        } catch (e: ComponentTrapException) {
                            liftTrap = true
                        }
                        try {
                            charFrom(0x41u)
                        } catch (e: ComponentTrapException) {
                            unusableAfter = "unusable" in (e.message ?: "")
                        }
                    }
                    check(liftTrap && unusableAfter) { "liftTrap=${'$'}liftTrap, unusableAfter=${'$'}unusableAfter" }
                }

                // 1b. Guest lifting invalid UTF-8 string, variant/result discriminant, multi-slot option, and OOB list all trap and poison instance.
                for ((label, op) in listOf<Pair<String, context(Session) () -> Unit>>(
                    "utf8" to { stringAt(0x100u, 3u) },
                    "variant_result" to { resultFrom(2u) },
                    "multi_slot_option" to { optionFrom(2u) },
                    "list_oob" to { listAt(0xFFFF_FFFCu, 4u) },
                )) {
                    val sLift = openSession(AbiEdgeComponent, imports(world = { object : Imports { override fun ping() {} } }))
                    sLift.use { sess ->
                        var trapped = false
                        var unusableAfter = false
                        context(sess) {
                            try {
                                op()
                            } catch (_: ComponentTrapException) {
                                trapped = true
                            }
                            try {
                                charFrom(0x41u)
                            } catch (e: ComponentTrapException) {
                                unusableAfter = "unusable" in (e.message ?: "")
                            }
                        }
                        check(trapped && unusableAfter) { "${'$'}label: trapped=${'$'}trapped, unusableAfter=${'$'}unusableAfter" }
                    }
                }

                // 2. Re-entry during direct Phase 2 host import traps (may_enter) and poisons instance.
                lateinit var reenterSess: Session
                var reenterErr: Throwable? = null
                reenterSess = openSession(AbiEdgeComponent, imports(world = {
                    object : Imports {
                        override fun ping() {
                            context(reenterSess) {
                                try {
                                    charFrom(0x41u)
                                } catch (t: Throwable) {
                                    reenterErr = t
                                }
                            }
                        }
                    }
                }))
                reenterSess.use { sess ->
                    context(sess) {
                        callPing()
                        val err = reenterErr
                        check(err is ComponentTrapException && "reenter" in (err.message ?: "")) { "Unexpected reenter error: ${'$'}err" }
                        var unusableAfter = false
                        try {
                            charFrom(0x41u)
                        } catch (_: ComponentTrapException) {
                            unusableAfter = true
                        }
                        check(unusableAfter) { "Session must be poisoned after re-entry trap" }
                    }
                }

                // 3. Host import exception preserves original type and poisons instance.
                val s3 = openSession(AbiEdgeComponent, imports(world = {
                    object : Imports {
                        override fun ping() {
                            throw UnsupportedOperationException("boom")
                        }
                    }
                }))
                s3.use { sess ->
                    context(sess) {
                        var caughtHost = false
                        try {
                            callPing()
                        } catch (e: UnsupportedOperationException) {
                            caughtHost = e.message == "boom"
                        }
                        check(caughtHost) { "Host exception must preserve UnsupportedOperationException" }
                        var poisonedAfterHost = false
                        try {
                            charFrom(0x41u)
                        } catch (_: ComponentTrapException) {
                            poisonedAfterHost = true
                        }
                        check(poisonedAfterHost) { "Session must be poisoned after host import exception" }
                    }
                }

                // 4. Invalid cabi_realloc return values (misaligned, OOB) and may_leave during cabi_realloc trap and poison.
                for ((mode, expectPingCount) in listOf(1u to 0, 2u to 0, 3u to 0)) {
                    var pingCalls = 0
                    val sRealloc = openSession(AbiEdgeComponent, imports(world = {
                        object : Imports {
                            override fun ping() { pingCalls++ }
                        }
                    }))
                    sRealloc.use { sess ->
                        context(sess) {
                            setMode(mode)
                            var trapped = false
                            var trapMsg = ""
                            try {
                                listLen(listOf(1u, 2u))
                            } catch (e: ComponentTrapException) {
                                trapped = true
                                trapMsg = e.message ?: ""
                            }
                            check(trapped) { "mode=${'$'}mode: expected ComponentTrapException" }
                            check(pingCalls == expectPingCount) { "mode=${'$'}mode: ping must not run during cabi_realloc, got ${'$'}pingCalls" }
                            if (mode == 3u) {
                                check("Cannot leave" in trapMsg) {
                                    "Expected 'Cannot leave' message, got: ${'$'}trapMsg"
                                }
                            }
                            var unusableAfter = false
                            try {
                                charFrom(0x41u)
                            } catch (e: ComponentTrapException) {
                                unusableAfter = "unusable" in (e.message ?: "")
                            }
                            check(unusableAfter) { "mode=${'$'}mode: session must be poisoned after cabi_realloc trap" }
                        }
                    }
                }

                return "ok"
            }
            """,
        )
        assertEquals("ok", out)
    }

    @Test
    fun `Phase 2 types rejects invalid UTF-16 without poisoning and preserves bulk LinearMemory copies`(@TempDir tempDir: Path) {
        val pkg = "com.example.aot.p2strict.types"
        val out = buildCompileAndRun(
            tempDir = tempDir,
            fixtureName = "types",
            pkg = pkg,
            harnessSource = """
            package $pkg

            fun run(): String =
                withSession(TypesComponent) {
                    var rejectedCharSurrogate = false
                    try {
                        echoChar(CodePoint(0xD800))
                    } catch (_: IllegalArgumentException) {
                        rejectedCharSurrogate = true
                    }
                    check(rejectedCharSurrogate) { "Invalid char surrogate must throw IllegalArgumentException" }
                    check(echoChar(CodePoint('A'.code)) == CodePoint('A'.code)) { "Session must stay usable after char IAE" }

                    var rejectedSurrogate = false
                    try {
                        echoName("a\udc00")
                    } catch (_: IllegalArgumentException) {
                        rejectedSurrogate = true
                    }
                    check(rejectedSurrogate) { "Invalid UTF-16 surrogate must throw IllegalArgumentException" }
                    check(echoName("ok") == "ok") { "Session must stay usable after IllegalArgumentException" }

                    val lengths = intArrayOf(0, 7, 8, 255, 256, 257, 65535, 65536, 65537, 131072, 131073, 150000)
                    for (len in lengths) {
                        val payload = ByteArray(len) { i -> ((i * 31 + len) and 0xFF).toByte() }
                        val echoed = echoBytes(payload)
                        check(payload.contentEquals(echoed)) { "echoBytes mismatch at length ${'$'}len" }

                        val text = String(CharArray(len) { i -> ('a'.code + (i % 26)).toChar() })
                        val echoedStr = echoName(text)
                        check(echoedStr == text) { "echoName mismatch at length ${'$'}len" }
                    }
                    "ok"
                }
            """,
        )
        assertEquals("ok", out)
    }

    @Test
    fun `Phase 2 enforces composed resource transfer and borrowed handle lifetime rules`(@TempDir tempDir: Path) {
        val composedPkg = "com.example.aot.p2strict.composedres"
        val composedOut = buildCompileAndRun(
            tempDir = tempDir,
            fixtureName = "composed-res",
            pkg = composedPkg,
            harnessSource = """
            package $composedPkg

            fun run(): String =
                withSession(ComposedResComponent) {
                    val a = g()
                    val b = g()
                    check(a == 1u && b == 1u) { "Expected g()=1u twice, got ${'$'}a, ${'$'}b" }
                    "ok"
                }
            """,
        )
        assertEquals("ok", composedOut)

        val hostResPkg = "com.example.aot.p2strict.hostres"
        val hostResOut = buildCompileAndRun(
            tempDir = tempDir,
            fixtureName = "host-res",
            pkg = hostResPkg,
            harnessSource = """
            package $hostResPkg

            import $hostResPkg.exports.example.host_res.guest_api.Counter as GuestCounter
            import $hostResPkg.example.host_res.store.Blob
            import $hostResPkg.example.host_res.store.Store

            class DummyBlob(private val bytes: ByteArray) : Blob {
                override fun size(): UInt = bytes.size.toUInt()
                override fun append(other: ByteArray) {}
                override fun read(): ByteArray = bytes
                override fun close() {}
            }

            class DummyTicket(private val idVal: UInt) : Ticket {
                override fun id(): UInt = idVal
                override fun close() {}
            }

            fun run(): String {
                lateinit var borrowedGuestCounter: GuestCounter
                var dropDuringBorrowErr: Throwable? = null
                val store = object : Store {
                    override fun newBlob(init: ByteArray): Blob = DummyBlob(init)
                    override fun blobMerge(a: Blob, b: Blob): Blob {
                        b.close()
                        return DummyBlob(a.read() + b.read())
                    }
                    override fun log(msg: String) {
                        dropDuringBorrowErr = runCatching { borrowedGuestCounter.close() }.exceptionOrNull()
                    }
                    override fun find(name: String): Blob? = null
                }
                val worldImports = object : Imports {
                    override fun newTicket(id: UInt): Ticket = DummyTicket(id)
                }
                val imp = imports(exampleHostResStore = { store }, world = { worldImports })
                val firstResult = withSession(HostResComponent, imp) {
                    val c = GuestCounter(5)
                    borrowedGuestCounter = c
                    c.poke()
                    val err = dropDuringBorrowErr
                    check(err is IllegalStateException) { "Dropping guest resource while borrowed in poke() must throw ISE, got ${'$'}err" }
                    check(!c.isClosed) { "Failed close while borrowed must leave isClosed == false" }
                    check(c.value() == 6) { "Expected counter value 6, got ${'$'}{c.value()}" }
                    c.close()
                    check(c.isClosed) { "Close after borrow must mark isClosed == true" }

                    c.close()
                    // Calling after close must throw without poisoning fresh handles.
                    var useAfterCloseFailed = false
                    try {
                        c.value()
                    } catch (_: IllegalStateException) {
                        useAfterCloseFailed = true
                    }
                    val fresh = GuestCounter(10)
                    val freshVal = fresh.value()
                    fresh.close()
                    check(useAfterCloseFailed && freshVal == 10) {
                        "useAfterCloseFailed=${'$'}useAfterCloseFailed, freshVal=${'$'}freshVal"
                    }
                    "ok"
                }
                check(firstResult == "ok")

                // Closing a guest resource after session closure throws once, sets isClosed, and repeat close is a no-op.
                lateinit var leaked: GuestCounter
                withSession(HostResComponent, imp) {
                    leaked = GuestCounter(7)
                }
                val firstAfterSessionClose = runCatching { leaked.close() }.exceptionOrNull()
                check(
                    firstAfterSessionClose is IllegalStateException &&
                        firstAfterSessionClose !is wasm2kt.runtime.ComponentTrapException &&
                        "already closed" in (firstAfterSessionClose.message ?: "") &&
                        leaked.isClosed,
                ) {
                    "Expected IllegalStateException('...already closed') and isClosed=true, got ${'$'}firstAfterSessionClose / isClosed=${'$'}{leaked.isClosed}"
                }
                leaked.close()
                return "ok"
            }
            """,
        )
        assertEquals("ok", hostResOut)
    }

    @Test
    fun `Phase 2 mapped ADR-0014 library imports enforce host exception poisoning and re-entry trap`(@TempDir tempDir: Path) {
        val libPkg = "com.example.aot.p2strict.lib"
        val appPkg = "com.example.aot.p2strict.mapped"
        val sameNameWit = Paths.get(requireNotNull(javaClass.getResource("/fixtures/same-name.wit")).toURI())
        val wasmToolsBin = System.getenv("WASM_TOOLS_BIN")?.takeIf { it.isNotBlank() }
            ?: Paths.get(System.getProperty("user.home"), ".cargo", "bin", "wasm-tools").takeIf { Files.isExecutable(it) }?.toString()
            ?: "wasm-tools"

        val libSrc = tempDir.resolve("lib-src")
        val libClasses = tempDir.resolve("lib-classes")
        wasm2kt.cli.GenerateCommand().parse(
            listOf("--wasm-tools-path", wasmToolsBin, "--interfaces-only", "-o", libSrc.toString(), "--resources-output", libClasses.toString(), "-p", libPkg, sameNameWit.toString()),
        )
        val libSources = generatedSources(libSrc)
        Files.createDirectories(libClasses)
        val libExit = K2JVMCompiler().exec(
            System.err,
            "-Xcontext-parameters", "-jvm-target", "17", "-no-stdlib",
            "-classpath", System.getProperty("java.class.path"),
            "-d", libClasses.toString(),
            *libSources.toTypedArray(),
        )
        assertEquals(ExitCode.OK, libExit, "Interface library must compile")

        val out = buildCompileAndRun(
            tempDir = tempDir,
            fixtureName = "same-name",
            pkg = appPkg,
            libraryClasspath = listOf(libClasses),
            harnessSource = """
            package $appPkg

            import $libPkg.example.fs.types.ErrorCode as FsErrorCode
            import $libPkg.example.fs.types.Types as FsTypes
            import $libPkg.example.http.types.ErrorCode as HttpErrorCode
            import $libPkg.example.http.types.Tally
            import $libPkg.example.http.types.Types as HttpTypes
            import wasm2kt.runtime.ComponentTrapException

            class DummyTally(private var v: UInt) : Tally {
                override fun get(): UInt { v += 1u; return v }
                override fun close() {}
            }

            fun run(): String {
                // 1. Host exception from mapped library import preserves type and poisons session.
                val failingImports = imports(
                    exampleHttpTypes = {
                        object : HttpTypes {
                            override fun newTally(start: UInt): Tally = DummyTally(start)
                            override fun describe(e: HttpErrorCode): String {
                                throw UnsupportedOperationException("mapped-boom")
                            }
                        }
                    },
                    exampleFsTypes = {
                        object : FsTypes {
                            override fun describe(e: FsErrorCode): String = "fs"
                        }
                    },
                )
                val s1 = openSession(SameNameComponent, failingImports)
                s1.use { sess ->
                    context(sess) {
                        var caught = false
                        try {
                            run(1u)
                        } catch (e: UnsupportedOperationException) {
                            caught = e.message == "mapped-boom"
                        }
                        check(caught) { "Mapped host import must preserve UnsupportedOperationException" }
                        var poisoned = false
                        try {
                            run(1u)
                        } catch (_: ComponentTrapException) {
                            poisoned = true
                        }
                        check(poisoned) { "Session must be poisoned after mapped host import exception" }
                    }
                }

                // 2. Re-entry through mapped library import traps with ComponentTrapException and poisons session.
                lateinit var reenterSess: Session
                var innerErr: Throwable? = null
                reenterSess = openSession(
                    SameNameComponent,
                    imports(
                        exampleHttpTypes = {
                            object : HttpTypes {
                                override fun newTally(start: UInt): Tally = DummyTally(start)
                                override fun describe(e: HttpErrorCode): String {
                                    context(reenterSess) {
                                        try {
                                            run(2u)
                                        } catch (t: Throwable) {
                                            innerErr = t
                                        }
                                    }
                                    return "after"
                                }
                            }
                        },
                        exampleFsTypes = {
                            object : FsTypes {
                                override fun describe(e: FsErrorCode): String = "fs"
                            }
                        },
                    ),
                )
                reenterSess.use { sess ->
                    context(sess) {
                        run(1u)
                        val err = innerErr
                        check(err is ComponentTrapException) { "Expected ComponentTrapException on mapped re-entry, got ${'$'}err" }
                        var poisoned = false
                        try {
                            run(1u)
                        } catch (_: ComponentTrapException) {
                            poisoned = true
                        }
                        check(poisoned) { "Session must be poisoned after mapped re-entry trap" }
                    }
                }
                return "ok"
            }
            """,
        )
        assertEquals("ok", out)
    }

    @Test
    fun `Phase 2 own resource lift trap poisons instance`(@TempDir tempDir: Path) {
        val pkg = "com.example.aot.p2strict.resedge"
        val out = buildCompileAndRun(
            tempDir = tempDir,
            fixtureName = "res-edge",
            pkg = pkg,
            harnessSource = """
            package $pkg

            import $pkg.exports.example.res_edge.api.*
            import wasm2kt.runtime.ComponentTrapException

            fun run(): String {
                withSession(ResEdgeComponent) {
                    val r = make(7u)
                    var ownLiftTrap = false
                    try {
                        same(1u)
                    } catch (_: ComponentTrapException) {
                        ownLiftTrap = true
                    }
                    check(ownLiftTrap) { "Expected ComponentTrapException when lifting moved own handle" }
                    var unusableAfter = false
                    try {
                        lastDropped()
                    } catch (e: ComponentTrapException) {
                        unusableAfter = "unusable" in (e.message ?: "")
                    }
                    check(unusableAfter) { "Session must be poisoned after own lift trap" }
                    check(!r.isClosed)
                }
                return "ok"
            }
            """,
        )
        assertEquals("ok", out)
    }

    @Test
    fun `Phase 2 direct realloc memory growth across encodings, post-return traps, and host validation non-poisoning`(@TempDir tempDir: Path) {
        val wasmToolsBin = System.getenv("WASM_TOOLS_BIN")?.takeIf { it.isNotBlank() }
            ?: Paths.get(System.getProperty("user.home"), ".cargo", "bin", "wasm-tools").takeIf { Files.isExecutable(it) }?.toString()
            ?: "wasm-tools"
        val watFile = tempDir.resolve("realloc-post-edge.wat")
        val wasmFile = tempDir.resolve("realloc-post-edge.wasm")
        Files.writeString(
            watFile,
            """
            (component
              (import "ping" (func ${'$'}ping))
              (core module ${'$'}m
                (import "host" "ping" (func ${'$'}ping))
                (memory (export "memory") 1 16)
                (global ${'$'}realloc_mode (mut i32) (i32.const 0))
                (global ${'$'}pr_mode (mut i32) (i32.const 0))
                (global ${'$'}bump (mut i32) (i32.const 0x1000))
                (func (export "set-mode") (param i32) (global.set ${'$'}realloc_mode (local.get 0)))
                (func (export "set-pr-mode") (param i32) (global.set ${'$'}pr_mode (local.get 0)))
                (func (export "mem-pages") (result i32) (memory.size))
                (func (export "cabi_realloc") (param ${'$'}old i32) (param ${'$'}old_size i32) (param ${'$'}align i32) (param ${'$'}size i32) (result i32)
                  (local ${'$'}prev i32)
                  (if (i32.eq (global.get ${'$'}realloc_mode) (i32.const 0))
                    (then
                      (local.set ${'$'}prev (memory.grow (i32.const 1)))
                      (if (i32.eq (local.get ${'$'}prev) (i32.const -1)) (then (unreachable)))
                      (return (i32.mul (local.get ${'$'}prev) (i32.const 65536)))))
                  (local.set ${'$'}prev
                    (i32.and
                      (i32.add (global.get ${'$'}bump) (i32.sub (local.get ${'$'}align) (i32.const 1)))
                      (i32.sub (i32.const 0) (local.get ${'$'}align))))
                  (global.set ${'$'}bump (i32.add (local.get ${'$'}prev) (local.get ${'$'}size)))
                  (local.get ${'$'}prev))
                (func ${'$'}echo (param ${'$'}ptr i32) (param ${'$'}len i32) (result i32)
                  (i32.store (i32.const 0x10) (local.get ${'$'}ptr))
                  (i32.store (i32.const 0x14) (local.get ${'$'}len))
                  (i32.const 0x10))
                (export "echo-utf8" (func ${'$'}echo))
                (export "echo-utf16" (func ${'$'}echo))
                (export "echo-compact" (func ${'$'}echo))
                (export "echo-bytes" (func ${'$'}echo))
                (func (export "post-return") (param i32)
                  (if (i32.eq (global.get ${'$'}pr_mode) (i32.const 1))
                    (then (call ${'$'}ping)))
                  (if (i32.eq (global.get ${'$'}pr_mode) (i32.const 2))
                    (then (unreachable))))
              )
              (core func ${'$'}ping-lowered (canon lower (func ${'$'}ping)))
              (core instance ${'$'}host (export "ping" (func ${'$'}ping-lowered)))
              (core instance ${'$'}i (instantiate ${'$'}m (with "host" (instance ${'$'}host))))
              (alias core export ${'$'}i "memory" (core memory ${'$'}mem))
              (alias core export ${'$'}i "cabi_realloc" (core func ${'$'}realloc))
              (alias core export ${'$'}i "post-return" (core func ${'$'}post))
              (func (export "set-mode") (param "m" u32) (canon lift (core func ${'$'}i "set-mode")))
              (func (export "set-pr-mode") (param "m" u32) (canon lift (core func ${'$'}i "set-pr-mode")))
              (func (export "mem-pages") (result u32) (canon lift (core func ${'$'}i "mem-pages")))
              (func (export "echo-utf8") (param "s" string) (result string)
                (canon lift (core func ${'$'}i "echo-utf8") (memory ${'$'}mem) (realloc ${'$'}realloc) (post-return ${'$'}post) string-encoding=utf8))
              (func (export "echo-utf16") (param "s" string) (result string)
                (canon lift (core func ${'$'}i "echo-utf16") (memory ${'$'}mem) (realloc ${'$'}realloc) (post-return ${'$'}post) string-encoding=utf16))
              (func (export "echo-compact") (param "s" string) (result string)
                (canon lift (core func ${'$'}i "echo-compact") (memory ${'$'}mem) (realloc ${'$'}realloc) (post-return ${'$'}post) string-encoding=latin1+utf16))
              (func (export "echo-bytes") (param "b" (list u8)) (result (list u8))
                (canon lift (core func ${'$'}i "echo-bytes") (memory ${'$'}mem) (realloc ${'$'}realloc) (post-return ${'$'}post)))
            )
            """.trimIndent(),
        )
        val parseProc = ProcessBuilder(wasmToolsBin, "parse", watFile.toString(), "-o", wasmFile.toString())
            .redirectErrorStream(true)
            .start()
        val parseOut = parseProc.inputStream.bufferedReader().readText()
        assertEquals(0, parseProc.waitFor(), "wasm-tools parse failed: $parseOut")

        val pkg = "com.example.aot.p2strict.reallocedge"
        val output = AotComponentBuild.run(
            component = wasmFile,
            componentName = "realloc-post-edge",
            packageName = pkg,
            workDir = tempDir.resolve("build-edge"),
        )
        val harnessPath = tempDir.resolve("Harness_realloc_post_edge.kt")
        Files.writeString(
            harnessPath,
            """
            package $pkg

            import wasm2kt.runtime.ComponentTrapException

            fun run(): String {
                // 1. memory.grow inside cabi_realloc across UTF-8, UTF-16, Latin1, Latin1->UTF16 fallback, and ByteArray.
                //    Use a fresh session per case so each grows 1 -> 2 pages and forces a new LinearMemory backingArray().
                val sample = "grow-\u00e9-\uD83D\uDE80"
                val latin = "latin1-\u00ff"
                val raw = byteArrayOf(0x01, 0x7F, 0x80.toByte(), 0xFF.toByte())
                val noImports = imports(world = { object : Imports { override fun ping() {} } })
                withSession(ReallocPostEdgeComponent, noImports) {
                    check(echoUtf8(sample) == sample) { "UTF-8 post-grow echo mismatch" }
                }
                withSession(ReallocPostEdgeComponent, noImports) {
                    check(echoUtf16(sample) == sample) { "UTF-16 post-grow echo mismatch" }
                }
                withSession(ReallocPostEdgeComponent, noImports) {
                    check(echoCompact(latin) == latin) { "Latin1 post-grow echo mismatch" }
                }
                withSession(ReallocPostEdgeComponent, noImports) {
                    check(echoCompact(sample) == sample) { "Latin1->UTF16 post-grow echo mismatch" }
                }
                withSession(ReallocPostEdgeComponent, noImports) {
                    check(echoBytes(raw).contentEquals(raw)) { "ByteArray post-grow echo mismatch" }
                }

                // 1b. Lone-surrogate validation failure runs before cabi_realloc without poisoning.
                withSession(ReallocPostEdgeComponent, noImports) {
                    val pagesBeforeBad = memPages()
                    for ((label, op) in listOf<Pair<String, () -> Unit>>(
                        "utf8" to { echoUtf8("a\uD800b") },
                        "utf16" to { echoUtf16("a\uDC00b") },
                        "compact" to { echoCompact("\uD800") },
                    )) {
                        var rejected = false
                        try {
                            op()
                        } catch (_: IllegalArgumentException) {
                            rejected = true
                        }
                        check(rejected) { "${'$'}label lone surrogate must throw IllegalArgumentException" }
                    }
                    check(memPages() == pagesBeforeBad) { "cabi_realloc must not run on invalid host string" }
                    check(echoUtf8("still-usable") == "still-usable") { "Session must remain usable after host validation error" }
                }

                // 2. may_leave violation during post-return traps and poisons instance.
                var prPingCalls = 0
                withSession(ReallocPostEdgeComponent, imports(world = { object : Imports { override fun ping() { prPingCalls++ } } })) {
                    setMode(1u)
                    setPrMode(1u)
                    var trapped = false
                    var trapMsg = ""
                    try {
                        echoUtf8("hi")
                    } catch (e: ComponentTrapException) {
                        trapped = true
                        trapMsg = e.message ?: ""
                    }
                    check(trapped && prPingCalls == 0) { "Expected may_leave trap in post-return without calling ping, got trapped=${'$'}trapped ping=${'$'}prPingCalls" }
                    check("Cannot leave" in trapMsg) { "Expected 'Cannot leave' message, got: ${'$'}trapMsg" }
                    var unusable = false
                    try {
                        echoUtf8("after")
                    } catch (e: ComponentTrapException) {
                        unusable = "unusable" in (e.message ?: "")
                    }
                    check(unusable) { "Session must be poisoned after post-return may_leave trap" }
                }

                // 3. Trap (unreachable) inside post-return traps and poisons instance.
                withSession(ReallocPostEdgeComponent, imports(world = { object : Imports { override fun ping() {} } })) {
                    setMode(1u)
                    setPrMode(2u)
                    var trapped = false
                    try {
                        echoUtf8("hi")
                    } catch (_: ComponentTrapException) {
                        trapped = true
                    }
                    check(trapped) { "Expected ComponentTrapException from post-return unreachable" }
                    var unusable = false
                    try {
                        echoUtf8("after")
                    } catch (e: ComponentTrapException) {
                        unusable = "unusable" in (e.message ?: "")
                    }
                    check(unusable) { "Session must be poisoned after post-return trap" }
                }

                return "ok"
            }
            """.trimIndent(),
        )
        val compiledDir = tempDir.resolve("compiled-edge")
        Files.createDirectories(compiledDir)
        val sources = generatedSources(output.kotlinDir) + listOf(harnessPath.toString())
        val cpEntries = listOf(System.getProperty("java.class.path"), output.classesDir.toString())
        val exit = K2JVMCompiler().exec(
            System.err,
            "-Xcontext-parameters", "-jvm-target", "17", "-no-stdlib",
            "-classpath", cpEntries.joinToString(File.pathSeparator),
            "-d", compiledDir.toString(),
            *sources.toTypedArray(),
        )
        assertEquals(ExitCode.OK, exit, "Realloc/post-return strictness harness must compile")
        val urls = arrayOf(compiledDir.toUri().toURL(), output.classesDir.toUri().toURL(), output.resourcesDir.toUri().toURL())
        val out = URLClassLoader(urls, javaClass.classLoader).use { loader ->
            loader.loadClass("$pkg.Harness_realloc_post_edgeKt").getDeclaredMethod("run").invoke(null) as String
        }
        assertEquals("ok", out)
    }

    @Test
    fun `Phase 2 map host import, padded POD entries, pointer traps, and R8 wire-stripping boundary`(@TempDir tempDir: Path) {
        val wasmToolsBin = System.getenv("WASM_TOOLS_BIN")?.takeIf { it.isNotBlank() }
            ?: Paths.get(System.getProperty("user.home"), ".cargo", "bin", "wasm-tools")
                .takeIf { Files.isExecutable(it) }?.toString()
            ?: "wasm-tools"
        val watFile = tempDir.resolve("map-edge.wat")
        val wasmFile = tempDir.resolve("map-edge.wasm")
        Files.writeString(
            watFile,
            """
            (component
              (type ${'$'}map-su (map string u32))
              (type ${'$'}map-pod (map u32 u64))
              (import "relay" (func ${'$'}relay (param "m" ${'$'}map-su) (result ${'$'}map-su)))
              (core module ${'$'}mem-mod
                (memory (export "memory") 1)
                (global ${'$'}bump (mut i32) (i32.const 1024))
                (func (export "realloc") (param ${'$'}old i32) (param ${'$'}old_size i32) (param ${'$'}align i32) (param ${'$'}new_size i32) (result i32)
                  (local ${'$'}ptr i32)
                  (local ${'$'}mask i32)
                  (local ${'$'}end i32)
                  (local ${'$'}pages i32)
                  (local.set ${'$'}mask (i32.sub (local.get ${'$'}align) (i32.const 1)))
                  (local.set ${'$'}ptr
                    (i32.and
                      (i32.add (global.get ${'$'}bump) (local.get ${'$'}mask))
                      (i32.xor (local.get ${'$'}mask) (i32.const -1))))
                  (local.set ${'$'}end (i32.add (local.get ${'$'}ptr) (local.get ${'$'}new_size)))
                  (if (i32.gt_u (local.get ${'$'}end) (i32.mul (memory.size) (i32.const 65536)))
                    (then
                      (local.set ${'$'}pages
                        (i32.div_u
                          (i32.add (i32.sub (local.get ${'$'}end) (i32.mul (memory.size) (i32.const 65536))) (i32.const 65535))
                          (i32.const 65536)))
                      (if (i32.eq (memory.grow (local.get ${'$'}pages)) (i32.const -1))
                        (then (unreachable)))))
                  (global.set ${'$'}bump (local.get ${'$'}end))
                  (local.get ${'$'}ptr))
              )
              (core instance ${'$'}mem-inst (instantiate ${'$'}mem-mod))
              (core func ${'$'}lower-relay
                (canon lower (func ${'$'}relay)
                  (memory ${'$'}mem-inst "memory")
                  (realloc (func ${'$'}mem-inst "realloc"))))
              (core module ${'$'}main
                (import "mem" "memory" (memory 1))
                (import "env" "relay" (func ${'$'}relay (param i32 i32 i32)))
                (func (export "call-relay") (param ${'$'}ptr i32) (param ${'$'}len i32) (result i32)
                  (call ${'$'}relay (local.get ${'$'}ptr) (local.get ${'$'}len) (i32.const 16))
                  (i32.const 16))
                (func (export "echo-pod") (param ${'$'}ptr i32) (param ${'$'}len i32) (result i32)
                  (i32.store (i32.const 32) (local.get ${'$'}ptr))
                  (i32.store (i32.const 36) (local.get ${'$'}len))
                  (i32.const 32))
                (func (export "bad-map") (param ${'$'}ptr i32) (param ${'$'}len i32) (result i32)
                  (i32.store (i32.const 48) (local.get ${'$'}ptr))
                  (i32.store (i32.const 52) (local.get ${'$'}len))
                  (i32.const 48))
                (func (export "bad-pod-map") (param ${'$'}ptr i32) (param ${'$'}len i32) (result i32)
                  (i32.store (i32.const 64) (local.get ${'$'}ptr))
                  (i32.store (i32.const 68) (local.get ${'$'}len))
                  (i32.const 64))
                (func (export "ok") (result i32) (i32.const 7))
              )
              (core instance ${'$'}main-inst
                (instantiate ${'$'}main
                  (with "mem" (instance ${'$'}mem-inst))
                  (with "env" (instance (export "relay" (func ${'$'}lower-relay))))))
              (func (export "call-relay") (param "m" ${'$'}map-su) (result ${'$'}map-su)
                (canon lift (core func ${'$'}main-inst "call-relay")
                  (memory ${'$'}mem-inst "memory")
                  (realloc (func ${'$'}mem-inst "realloc"))))
              (func (export "echo-pod") (param "m" ${'$'}map-pod) (result ${'$'}map-pod)
                (canon lift (core func ${'$'}main-inst "echo-pod")
                  (memory ${'$'}mem-inst "memory")
                  (realloc (func ${'$'}mem-inst "realloc"))))
              (func (export "bad-map") (param "ptr" u32) (param "len" u32) (result ${'$'}map-su)
                (canon lift (core func ${'$'}main-inst "bad-map")
                  (memory ${'$'}mem-inst "memory")
                  (realloc (func ${'$'}mem-inst "realloc"))))
              (func (export "bad-pod-map") (param "ptr" u32) (param "len" u32) (result ${'$'}map-pod)
                (canon lift (core func ${'$'}main-inst "bad-pod-map")
                  (memory ${'$'}mem-inst "memory")
                  (realloc (func ${'$'}mem-inst "realloc"))))
              (func (export "ok") (result u32)
                (canon lift (core func ${'$'}main-inst "ok")))
            )
            """.trimIndent(),
        )
        val proc = ProcessBuilder(wasmToolsBin, "parse", watFile.toString(), "-o", wasmFile.toString())
            .redirectErrorStream(true)
            .start()
        val parseLog = proc.inputStream.bufferedReader().readText()
        assertEquals(0, proc.waitFor(), "wasm-tools parse failed:\n$parseLog")

        val pkg = "com.example.aot.p2strict.mapedge"
        val output = AotComponentBuild.run(
            component = wasmFile,
            componentName = "map-edge",
            packageName = pkg,
            workDir = tempDir.resolve("build-map-edge"),
        )
        // Guard ADR-0025 R8 wire-layer stripping boundary for Phase 2 sync map components
        val generatedText = Files.walk(output.kotlinDir).use { s ->
            s.filter { Files.isRegularFile(it) && it.toString().endsWith(".kt") }
                .map { Files.readString(it) }
                .toList()
                .joinToString("\n")
        }
        for (forbidden in listOf("WitWriter", "WitReader", "WitType", "Lowerer", "Lifter")) {
            kotlin.test.assertFalse(forbidden in generatedText, "Phase 2 sync map codegen must not reference $forbidden")
        }

        val harnessPath = tempDir.resolve("Harness_map_edge.kt")
        Files.writeString(
            harnessPath,
            """
            package $pkg

            import wasm2kt.runtime.ComponentTrapException

            fun run(): String {
                val imp = imports(world = {
                    object : Imports {
                        override fun relay(m: Map<String, UInt>): Map<String, UInt> =
                            m.mapValues { (_, v) -> v * 10u } + ("added" to 99u)
                    }
                })
                // 1. Host import roundtrip (including >64KiB key triggering memory.grow mid-lowering) + padded POD map<u32, u64>
                withSession(MapEdgeComponent, imp) {
                    val relayed = callRelay(linkedMapOf("x" to 2u, "y" to 3u))
                    check(relayed == mapOf("x" to 20u, "y" to 30u, "added" to 99u)) { "relayed=${'$'}relayed" }
                    val bigKey = "k".repeat(70_000)
                    val grown = callRelay(linkedMapOf(bigKey to 5u, "tail" to 6u))
                    check(grown == mapOf(bigKey to 50u, "tail" to 60u, "added" to 99u)) { "grown keys=${'$'}{grown.keys.map { it.length }}" }
                    val emptyRelayed = callRelay(emptyMap())
                    check(emptyRelayed == mapOf("added" to 99u)) { "emptyRelayed=${'$'}emptyRelayed" }
                    val podMap = echoPod(linkedMapOf(1u to 0x1122_3344_5566_7788uL, 2u to ULong.MAX_VALUE))
                    check(podMap == mapOf(1u to 0x1122_3344_5566_7788uL, 2u to ULong.MAX_VALUE)) { "podMap=${'$'}podMap" }
                    check(echoPod(emptyMap()).isEmpty())
                }

                // 2. Empty misaligned ptr (4-byte & 8-byte align), empty OOB ptr, and non-empty OOB ptr must trap and poison
                for ((label, op) in listOf<Pair<String, context(Session) () -> Unit>>(
                    "empty-misaligned-4" to { badMap(3u, 0u) },
                    "empty-misaligned-8" to { badPodMap(4u, 0u) },
                    "empty-oob" to { badMap(0x2_0000u, 0u) },
                    "nonempty-oob" to { badMap(0xFFFF_FFFCu, 1u) },
                )) {
                    withSession(MapEdgeComponent, imp) {
                        var trapped = false
                        try {
                            op()
                        } catch (_: ComponentTrapException) {
                            trapped = true
                        }
                        check(trapped) { "${'$'}label must trap" }
                        var poisoned = false
                        try {
                            ok()
                        } catch (e: ComponentTrapException) {
                            poisoned = "unusable" in (e.message ?: "")
                        }
                        check(poisoned) { "${'$'}label must poison session" }
                    }
                }
                return "ok"
            }
            """.trimIndent(),
        )
        val compiledDir = tempDir.resolve("compiled-map-edge")
        Files.createDirectories(compiledDir)
        val sources = generatedSources(output.kotlinDir) + listOf(harnessPath.toString())
        val cpEntries = listOf(System.getProperty("java.class.path"), output.classesDir.toString())
        val exit = K2JVMCompiler().exec(
            System.err,
            "-Xcontext-parameters", "-jvm-target", "17", "-no-stdlib",
            "-classpath", cpEntries.joinToString(File.pathSeparator),
            "-d", compiledDir.toString(),
            *sources.toTypedArray(),
        )
        assertEquals(ExitCode.OK, exit, "Phase 2 map edge harness must compile")
        val urls = arrayOf(compiledDir.toUri().toURL(), output.classesDir.toUri().toURL(), output.resourcesDir.toUri().toURL())
        val out = URLClassLoader(urls, javaClass.classLoader).use { loader ->
            loader.loadClass("$pkg.Harness_map_edgeKt").getDeclaredMethod("run").invoke(null) as String
        }
        assertEquals("ok", out)
    }
}
