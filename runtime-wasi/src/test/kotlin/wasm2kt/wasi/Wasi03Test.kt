package wasm2kt.wasi

import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import wasm2kt.runtime.HostFunction
import wasm2kt.runtime.ImportsFactory
import wasm2kt.runtime.Linker
import wasm2kt.runtime.WitWriter
import wasm2kt.wasi.wasi.cli.terminal_input.TerminalInput
import wasm2kt.wasi.wasi.cli.terminal_output.TerminalOutput
import wasm2kt.wasi.wasi.cli.types.ErrorCode
import wasm2kt.wasi.wasi.clocks.system_clock.Instant
import wasm2kt.wasi.wasi.filesystem.types.Advice
import wasm2kt.wasi.wasi.filesystem.types.Descriptor
import wasm2kt.wasi.wasi.filesystem.types.DescriptorFlags
import wasm2kt.wasi.wasi.filesystem.types.DescriptorStat
import wasm2kt.wasi.wasi.filesystem.types.DescriptorType
import wasm2kt.wasi.wasi.filesystem.types.DirectoryEntry
import wasm2kt.wasi.wasi.filesystem.types.ErrorCode as FsErrorCode
import wasm2kt.wasi.wasi.filesystem.types.Filesize
import wasm2kt.wasi.wasi.filesystem.types.MetadataHashValue
import wasm2kt.wasi.wasi.filesystem.types.NewTimestamp
import wasm2kt.wasi.wasi.filesystem.types.OpenFlags
import wasm2kt.wasi.wasi.filesystem.types.PathFlags
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.file.Files
import java.nio.file.Path
import java.security.SecureRandom
import java.time.Clock
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.Instant as JavaInstant
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlin.random.Random
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class Wasi03Test {
    @Test
    fun `random interfaces generate bytes, u64, and seed`() {
        val random = WasiRandom(SecureRandom())
        assertEquals(0, random.getRandomBytes(0uL).size)
        assertEquals(16, random.getRandomBytes(16uL).size)
        assertEquals(65536, random.getRandomBytes(1_000_000uL).size)
        random.getRandomU64()

        val insecure = WasiInsecureRandom(Random(1234L))
        assertEquals(0, insecure.getInsecureRandomBytes(0uL).size)
        assertEquals(8, insecure.getInsecureRandomBytes(8uL).size)
        assertEquals(Random(1234L).nextLong().toULong(), WasiInsecureRandom(Random(1234L)).getInsecureRandomU64())

        val seed = WasiInsecureSeed(1uL to 2uL).getInsecureSeed()
        assertEquals(1uL, seed.f0)
        assertEquals(2uL, seed.f1)
    }

    @Test
    fun `clocks and timezone convert timestamps, offsets, and waits`() = runBlocking {
        var fakeNanos = 1_000_000L
        val mono = WasiMonotonicClock(nanoTime = { fakeNanos }, resolutionNanos = 5uL)
        assertEquals(0uL, mono.now())
        fakeNanos += 250L
        assertEquals(250uL, mono.now())
        assertEquals(5uL, mono.getResolution())
        mono.waitUntil(250uL)
        mono.waitFor(0uL)

        val realMono = WasiMonotonicClock()
        val before = realMono.now()
        realMono.waitFor(5_000_000uL)
        assertTrue(realMono.now() >= before)

        val fixed = Clock.fixed(JavaInstant.ofEpochSecond(1_700_000_000L, 123_456_789L), ZoneOffset.UTC)
        val sys = WasiSystemClock(fixed, resolutionNanos = 1_000uL)
        assertEquals(Instant(1_700_000_000L, 123_456_789u), sys.now())
        assertEquals(1_000uL, sys.getResolution())

        val tokyo = WasiTimezone { ZoneId.of("Asia/Tokyo") }
        assertEquals("Asia/Tokyo", tokyo.ianaId())
        assertEquals(9L * 3600L * 1_000_000_000L, tokyo.utcOffset(Instant(1_700_000_000L, 0u)))
        assertEquals("Asia/Tokyo", tokyo.toDebugString())

        val fixedOffset = WasiTimezone { ZoneOffset.ofHours(-5) }
        assertNull(fixedOffset.ianaId())
        assertEquals(-5L * 3600L * 1_000_000_000L, fixedOffset.utcOffset(Instant(1_700_000_000L, 0u)))
    }

    @Test
    fun `cli environment, exit, stdin, stdout, stderr, and terminals behave as specified`() = runBlocking {
        val env = WasiEnvironment(
            environment = listOf("A" to "1", "B" to "2"),
            arguments = listOf("prog", "--flag"),
            initialCwd = "/work",
        )
        assertEquals(listOf(Tuple2("A", "1"), Tuple2("B", "2")), env.getEnvironment())
        assertEquals(listOf("prog", "--flag"), env.getArguments())
        assertEquals("/work", env.getInitialCwd())

        val exit = WasiExit()
        assertEquals(0, assertFailsWith<WasiExitException> { exit.exit(WitResult.Ok(Unit)) }.statusCode)
        assertEquals(1, assertFailsWith<WasiExitException> { exit.exit(WitResult.Err(Unit)) }.statusCode)
        assertEquals(42, assertFailsWith<WasiExitException> { exit.exitWithCode(42u) }.statusCode)

        val (stdinStream, stdinFuture) = WasiStdin("hello stdin".encodeToByteArray()).readViaStream()
        assertEquals("hello stdin", stdinStream.toList().fold(ByteArray(0)) { acc, chunk -> acc + chunk }.decodeToString())
        assertEquals(WitResult.Ok(Unit), stdinFuture.await())

        val outBuf = ByteArrayOutputStream()
        val stdoutResult = WasiStdout(outBuf).writeViaStream(flowOf("hello ".encodeToByteArray(), "stdout".encodeToByteArray())).await()
        assertEquals(WitResult.Ok(Unit), stdoutResult)
        assertEquals("hello stdout", outBuf.toString(Charsets.UTF_8))

        val errBuf = ByteArrayOutputStream()
        val stderrResult = WasiStderr(errBuf).writeViaStream(flowOf("err".encodeToByteArray())).await()
        assertEquals(WitResult.Ok(Unit), stderrResult)
        assertContentEquals("err".encodeToByteArray(), errBuf.toByteArray())

        val failingOut = object : OutputStream() {
            override fun write(b: Int) = throw IOException("boom")
            override fun write(b: ByteArray, off: Int, len: Int) = throw IOException("boom")
        }
        assertEquals(WitResult.Err(ErrorCode.IO), WasiStdout(failingOut).writeViaStream(flowOf(byteArrayOf(1))).await())

        assertNull(WasiTerminalStdin().getTerminalStdin())
        assertNull(WasiTerminalStdout().getTerminalStdout())
        assertNull(WasiTerminalStderr().getTerminalStderr())
        val ti = object : TerminalInput {}
        val to = object : TerminalOutput {}
        assertSame(ti, WasiTerminalStdin { ti }.getTerminalStdin())
        assertSame(to, WasiTerminalStdout { to }.getTerminalStdout())
        assertSame(to, WasiTerminalStderr { to }.getTerminalStderr())
    }

    @Test
    fun `addWasi03 registers all WASI 0_3 core import keys on Linker`() {
        val linker = Linker().addWasi03 {
            env("FOO" to "bar")
            args("app", "arg1")
            initialCwd = "/tmp"
        }
        val expectedKeys = listOf(
            "wasi:random/random@0.3.0#get-random-bytes",
            "wasi:random/random@0.3.0#get-random-u64",
            "wasi:random/insecure@0.3.0#get-insecure-random-bytes",
            "wasi:random/insecure@0.3.0#get-insecure-random-u64",
            "wasi:random/insecure-seed@0.3.0#get-insecure-seed",
            "wasi:clocks/monotonic-clock@0.3.0#now",
            "wasi:clocks/monotonic-clock@0.3.0#get-resolution",
            "wasi:clocks/monotonic-clock@0.3.0#wait-until",
            "wasi:clocks/monotonic-clock@0.3.0#wait-for",
            "wasi:clocks/system-clock@0.3.0#now",
            "wasi:clocks/system-clock@0.3.0#get-resolution",
            "wasi:cli/environment@0.3.0#get-environment",
            "wasi:cli/environment@0.3.0#get-arguments",
            "wasi:cli/environment@0.3.0#get-initial-cwd",
            "wasi:cli/exit@0.3.0#exit",
            "wasi:cli/exit@0.3.0#exit-with-code",
            "wasi:cli/stdin@0.3.0#read-via-stream",
            "wasi:cli/stdout@0.3.0#write-via-stream",
            "wasi:cli/stderr@0.3.0#write-via-stream",
            "wasi:cli/terminal-input@0.3.0#[resource-drop]terminal-input",
            "wasi:cli/terminal-output@0.3.0#[resource-drop]terminal-output",
            "wasi:cli/terminal-stdin@0.3.0#get-terminal-stdin",
            "wasi:cli/terminal-stdout@0.3.0#get-terminal-stdout",
            "wasi:cli/terminal-stderr@0.3.0#get-terminal-stderr",
            "wasi:filesystem/preopens@0.3.0#get-directories",
            "wasi:filesystem/types@0.3.0#[method]descriptor.open-at",
            "wasi:filesystem/types@0.3.0#[method]descriptor.read-via-stream",
            "wasi:filesystem/types@0.3.0#[method]descriptor.write-via-stream",
            "wasi:filesystem/types@0.3.0#[method]descriptor.read-directory",
            "wasi:filesystem/types@0.3.0#[resource-drop]descriptor",
        )
        for (key in expectedKeys) {
            assertTrue(linker.isDefined(key), "Missing WASI 0.3 linker key: $key")
        }
        val unstableTimezoneKeys = listOf(
            "wasi:clocks/timezone@0.3.0#iana-id",
            "wasi:clocks/timezone@0.3.0#utc-offset",
            "wasi:clocks/timezone@0.3.0#to-debug-string",
        )
        for (key in unstableTimezoneKeys) {
            assertFalse(linker.isDefined(key), "Unstable timezone key must not be registered by default: $key")
        }
        val envReader = linker.call("wasi:cli/environment@0.3.0#get-arguments", WitWriter())
        val count = envReader.length()
        assertEquals(2, count)
        assertEquals("app", envReader.string())
        assertEquals("arg1", envReader.string())
    }

    @Test
    fun `default Wasi03 exposes zero preopens`() {
        val wasi = Wasi03.builder().build()
        assertTrue(wasi.preopens.getDirectories().isEmpty())
    }

    @Test
    fun `declarative mounts DSL configures readOnly, readWrite, mount block, and custom descriptor`(@TempDir tempDir: Path) = runBlocking {
        val roDir = Files.createDirectories(tempDir.resolve("ro"))
        val rwDir = Files.createDirectories(tempDir.resolve("rw"))
        val cfgDir = Files.createDirectories(tempDir.resolve("cfg"))
        Files.writeString(roDir.resolve("hello.txt"), "readonly-content")

        val customDescriptor = object : Descriptor {
            override fun readViaStream(offset: Filesize) = Tuple2(
                flowOf("virtual-bytes".encodeToByteArray()),
                CompletableDeferred<WitResult<Unit, FsErrorCode>>(WitResult.Ok(Unit)),
            )
            override fun writeViaStream(data: Flow<ByteArray>, offset: Filesize) =
                CompletableDeferred<WitResult<Unit, FsErrorCode>>(WitResult.Err(FsErrorCode.ReadOnly))
            override fun appendViaStream(data: Flow<ByteArray>) =
                CompletableDeferred<WitResult<Unit, FsErrorCode>>(WitResult.Err(FsErrorCode.ReadOnly))
            override suspend fun advise(offset: Filesize, length: Filesize, advice: Advice) = WitResult.Ok(Unit)
            override suspend fun syncData() = WitResult.Ok(Unit)
            override suspend fun getFlags() = WitResult.Ok(DescriptorFlags.READ)
            override suspend fun getType() = WitResult.Ok(DescriptorType.Directory)
            override suspend fun setSize(size: Filesize) = WitResult.Err(FsErrorCode.ReadOnly)
            override suspend fun setTimes(dataAccessTimestamp: NewTimestamp, dataModificationTimestamp: NewTimestamp) =
                WitResult.Err(FsErrorCode.ReadOnly)
            override fun readDirectory() = Tuple2(
                emptyFlow<DirectoryEntry>(),
                CompletableDeferred<WitResult<Unit, FsErrorCode>>(WitResult.Ok(Unit)),
            )
            override suspend fun sync() = WitResult.Ok(Unit)
            override suspend fun createDirectoryAt(path: String) = WitResult.Err(FsErrorCode.ReadOnly)
            override suspend fun stat() = WitResult.Err(FsErrorCode.Unsupported)
            override suspend fun statAt(pathFlags: PathFlags, path: String) = WitResult.Err(FsErrorCode.Unsupported)
            override suspend fun setTimesAt(pathFlags: PathFlags, path: String, dataAccessTimestamp: NewTimestamp, dataModificationTimestamp: NewTimestamp) =
                WitResult.Err(FsErrorCode.ReadOnly)
            override suspend fun linkAt(oldPathFlags: PathFlags, oldPath: String, newDescriptor: Descriptor, newPath: String) =
                WitResult.Err(FsErrorCode.ReadOnly)
            override suspend fun openAt(pathFlags: PathFlags, path: String, openFlags: OpenFlags, flags: DescriptorFlags) =
                WitResult.Err(FsErrorCode.NoEntry)
            override suspend fun readlinkAt(path: String) = WitResult.Err(FsErrorCode.Unsupported)
            override suspend fun removeDirectoryAt(path: String) = WitResult.Err(FsErrorCode.ReadOnly)
            override suspend fun renameAt(oldPath: String, newDescriptor: Descriptor, newPath: String) =
                WitResult.Err(FsErrorCode.ReadOnly)
            override suspend fun symlinkAt(oldPath: String, newPath: String) = WitResult.Err(FsErrorCode.ReadOnly)
            override suspend fun unlinkFileAt(path: String) = WitResult.Err(FsErrorCode.ReadOnly)
            override suspend fun isSameObject(other: Descriptor) = this === other
            override suspend fun metadataHash() = WitResult.Ok(MetadataHashValue(1uL, 2uL))
            override suspend fun metadataHashAt(pathFlags: PathFlags, path: String) = WitResult.Err(FsErrorCode.NoEntry)
            override fun close() {}
        }

        val wasi = Wasi03.builder().apply {
            mounts {
                readOnly("/ro", roDir)
                readWrite("/rw", rwDir)
                mount("/cfg") {
                    hostPath = cfgDir
                    readOnly = true
                }
                custom("/virtual", customDescriptor)
            }
        }.build()

        val dirs = wasi.preopens.getDirectories()
        assertEquals(listOf("/ro", "/rw", "/cfg", "/virtual"), dirs.map { it.f1 })

        val roRoot = dirs[0].f0
        val rwRoot = dirs[1].f0
        val virtualRoot = dirs[3].f0
        try {
            val readFile = roRoot.openAt(PathFlags.NONE, "hello.txt", OpenFlags.NONE, DescriptorFlags.READ).getOrThrow()
            readFile.use { d ->
                val (stream, future) = d.readViaStream(9uL)
                val data = stream.toList().fold(ByteArray(0)) { a, b -> a + b }
                assertEquals(WitResult.Ok(Unit), future.await())
                assertEquals("content", data.decodeToString())
            }
            assertEquals(
                FsErrorCode.ReadOnly,
                roRoot.openAt(PathFlags.NONE, "new.txt", OpenFlags.CREATE, DescriptorFlags.WRITE).errorOrNull(),
            )
            assertEquals(
                FsErrorCode.ReadOnly,
                roRoot.createDirectoryAt("subdir").errorOrNull(),
            )
            val created = rwRoot.openAt(PathFlags.NONE, "out.txt", OpenFlags.CREATE or OpenFlags.TRUNCATE, DescriptorFlags.READ or DescriptorFlags.WRITE).getOrThrow()
            created.use { d ->
                assertEquals(WitResult.Ok(Unit), d.writeViaStream(flowOf("hello".encodeToByteArray()), 0uL).await())
                assertEquals(WitResult.Ok(Unit), d.appendViaStream(flowOf(" world".encodeToByteArray())).await())
            }
            assertEquals("hello world", Files.readString(rwDir.resolve("out.txt")))
            assertSame(customDescriptor, virtualRoot)
            val (vStream, vFuture) = virtualRoot.readViaStream(0uL)
            assertEquals("virtual-bytes", vStream.toList().fold(ByteArray(0)) { a, b -> a + b }.decodeToString())
            assertEquals(WitResult.Ok(Unit), vFuture.await())
        } finally {
            dirs.forEach { it.f0.close() }
        }
    }

    @Test
    fun `WasiPathDescriptor enforces file and directory operations and rejects sandbox escapes`(@TempDir tempDir: Path) = runBlocking {
        val outsideSecret = tempDir.resolve("secret.txt")
        Files.writeString(outsideSecret, "top-secret")
        val sandboxDir = Files.createDirectories(tempDir.resolve("sandbox"))
        Files.createSymbolicLink(sandboxDir.resolve("abs-escape"), outsideSecret.toAbsolutePath())
        Files.createSymbolicLink(sandboxDir.resolve("rel-escape"), Path.of("../secret.txt"))
        Files.createSymbolicLink(sandboxDir.resolve("good-link"), Path.of("sub/note.txt"))

        val root = WasiPathDescriptor.createRoot(sandboxDir, readOnly = false)
        try {
            assertEquals(WitResult.Ok(Unit), root.createDirectoryAt("sub"))
            val note = root.openAt(PathFlags.NONE, "sub/note.txt", OpenFlags.CREATE, DescriptorFlags.READ or DescriptorFlags.WRITE).getOrThrow()
            note.use { f ->
                assertEquals(WitResult.Ok(Unit), f.writeViaStream(flowOf("abcdef".encodeToByteArray()), 0uL).await())
                assertEquals(WitResult.Ok(Unit), f.setSize(3uL))
                val st = f.stat().getOrThrow()
                assertEquals(3uL, st.size)
                assertEquals(DescriptorType.RegularFile, st.type)
                assertEquals(WitResult.Ok(Unit), f.setTimes(NewTimestamp.Now, NewTimestamp.Timestamp(Instant(1_700_000_000L, 0u))))
                assertTrue(f.isSameObject(f))
                assertTrue(f.metadataHash() is WitResult.Ok)
            }

            // Read via valid relative symlink inside sandbox
            val linked = root.openAt(PathFlags.SYMLINK_FOLLOW, "good-link", OpenFlags.NONE, DescriptorFlags.READ).getOrThrow()
            linked.use { f ->
                val (stream, future) = f.readViaStream(0uL)
                assertEquals("abc", stream.toList().fold(ByteArray(0)) { a, b -> a + b }.decodeToString())
                assertEquals(WitResult.Ok(Unit), future.await())
            }
            assertEquals(WitResult.Ok("sub/note.txt"), root.readlinkAt("good-link"))

            // Directory listing
            val (dirStream, dirFuture) = root.readDirectory()
            val names = dirStream.toList().map { it.name }.sorted()
            assertEquals(WitResult.Ok(Unit), dirFuture.await())
            assertEquals(listOf("abs-escape", "good-link", "rel-escape", "sub"), names)

            // Rename & remove operations
            assertEquals(WitResult.Ok(Unit), root.renameAt("sub/note.txt", root, "sub/renamed.txt"))
            assertEquals(WitResult.Ok(Unit), root.unlinkFileAt("sub/renamed.txt"))
            assertEquals(WitResult.Ok(Unit), root.removeDirectoryAt("sub"))

            // Sandbox escapes MUST fail with NotPermitted / Invalid
            assertEquals(FsErrorCode.NotPermitted, root.openAt(PathFlags.NONE, "/etc/passwd", OpenFlags.NONE, DescriptorFlags.READ).errorOrNull())
            assertEquals(FsErrorCode.NotPermitted, root.openAt(PathFlags.NONE, "../secret.txt", OpenFlags.NONE, DescriptorFlags.READ).errorOrNull())
            assertEquals(FsErrorCode.NotPermitted, root.openAt(PathFlags.NONE, "a\\..\\../secret.txt", OpenFlags.NONE, DescriptorFlags.READ).errorOrNull())
            assertEquals(FsErrorCode.Invalid, root.openAt(PathFlags.NONE, "bad\u0000name", OpenFlags.NONE, DescriptorFlags.READ).errorOrNull())
            assertEquals(FsErrorCode.NotPermitted, root.openAt(PathFlags.SYMLINK_FOLLOW, "abs-escape", OpenFlags.NONE, DescriptorFlags.READ).errorOrNull())
            assertEquals(FsErrorCode.NotPermitted, root.openAt(PathFlags.SYMLINK_FOLLOW, "rel-escape", OpenFlags.NONE, DescriptorFlags.READ).errorOrNull())
            assertEquals(FsErrorCode.NotPermitted, root.symlinkAt("/etc/passwd", "bad-link").errorOrNull())
            assertEquals(FsErrorCode.NotPermitted, root.symlinkAt("../secret.txt", "bad-rel-link").errorOrNull())
        } finally {
            root.close()
        }
    }

    @Test
    fun `Wasi03 builder selects package groups and rejects mounts when filesystem is disabled`(@TempDir tempDir: Path) {
        val randomOnly = Linker().addWasi03 {
            includeClocks = false
            includeCli = false
            includeFilesystem = false
        }
        assertTrue(randomOnly.isDefined("wasi:random/random@0.3.0#get-random-u64"))
        assertFalse(randomOnly.isDefined("wasi:clocks/monotonic-clock@0.3.0#now"))
        assertFalse(randomOnly.isDefined("wasi:cli/environment@0.3.0#get-arguments"))
        assertFalse(randomOnly.isDefined("wasi:filesystem/preopens@0.3.0#get-directories"))

        assertFailsWith<IllegalArgumentException> {
            Wasi03.builder().apply {
                includeFilesystem = false
                mount("/data", tempDir)
            }.build()
        }
        assertFailsWith<IllegalArgumentException> {
            Wasi03.builder().apply {
                includeFilesystem = false
                mounts {
                    readOnly("/data", tempDir)
                }
            }.build()
        }
        assertFailsWith<IllegalArgumentException> {
            Wasi03.builder().apply {
                includeFilesystem = false
                preopens = WasiPreopens()
            }.build()
        }
        assertFailsWith<IllegalArgumentException> {
            Wasi03.builder().apply {
                includeFilesystem = false
                filesystemTypes = WasiFilesystemTypes()
            }.build()
        }
    }

    @Test
    fun `wasi03Imports isolates sessions, supports stream providers, and composes with plus`() = runBlocking {
        val stdinOpens = mutableListOf<Int>()
        val stdoutBuffers = mutableListOf<ByteArrayOutputStream>()
        val stderrBuffers = mutableListOf<ByteArrayOutputStream>()
        val factory = wasi03Imports {
            args("one")
            stdin {
                val id = stdinOpens.size + 1
                stdinOpens += id
                ByteArrayInputStream("hi-$id".encodeToByteArray())
            }
            stdout {
                ByteArrayOutputStream().also { stdoutBuffers += it }
            }
            stderr {
                ByteArrayOutputStream().also { stderrBuffers += it }
            }
        } + ImportsFactory {
            Linker().apply {
                define("example:app/custom#ping", HostFunction { _, results -> results.string("pong") })
            }
        }

        val l1 = factory.newLinker()
        val l2 = factory.newLinker()
        assertTrue(l1 !== l2)
        assertTrue(l1.isDefined("wasi:random/random@0.3.0#get-random-u64"))
        assertEquals("pong", l1.call("example:app/custom#ping", WitWriter()).string())
        assertEquals("pong", l2.call("example:app/custom#ping", WitWriter()).string())
        assertEquals(2, stdoutBuffers.size)
        assertEquals(2, stderrBuffers.size)
        assertTrue(stdoutBuffers[0] !== stdoutBuffers[1])
        assertTrue(stderrBuffers[0] !== stderrBuffers[1])
        assertEquals(0, stdinOpens.size, "stdin provider opens when read, not on newLinker")

        val noCliFactory = wasi03Imports {
            includeCli = false
            stdout { error("stdout provider must not run when includeCli = false") }
            stderr { error("stderr provider must not run when includeCli = false") }
        }
        assertFalse(noCliFactory.newLinker().isDefined("wasi:cli/stdout@0.3.0#write-via-stream"))

        val directOut = mutableListOf<ByteArrayOutputStream>()
        val directStdout = WasiStdout { ByteArrayOutputStream().also { directOut += it } }
        assertEquals(0, directOut.size, "stdout provider must evaluate lazily on first write")
        assertEquals(WitResult.Ok(Unit), directStdout.writeViaStream(flowOf("a".encodeToByteArray())).await())
        assertEquals(WitResult.Ok(Unit), directStdout.writeViaStream(flowOf("b".encodeToByteArray())).await())
        assertEquals(1, directOut.size)
        assertEquals(listOf("ab"), directOut.map { it.toByteArray().decodeToString() })

        val directErr = mutableListOf<ByteArrayOutputStream>()
        val directStderr = WasiStderr { ByteArrayOutputStream().also { directErr += it } }
        assertEquals(0, directErr.size, "stderr provider must evaluate lazily on first write")
        assertEquals(WitResult.Ok(Unit), directStderr.writeViaStream(flowOf("e1".encodeToByteArray())).await())
        assertEquals(WitResult.Ok(Unit), directStderr.writeViaStream(flowOf("e2".encodeToByteArray())).await())
        assertEquals(1, directErr.size)
        assertEquals(listOf("e1e2"), directErr.map { it.toByteArray().decodeToString() })

        val fixedOut = ByteArrayOutputStream()
        val providedOut = ByteArrayOutputStream()
        val overrideToProvider = Wasi03.builder().apply {
            stdout = fixedOut
            stdout { providedOut }
        }.build()
        assertEquals(WitResult.Ok(Unit), overrideToProvider.stdout.writeViaStream(flowOf("p".encodeToByteArray())).await())
        assertEquals("", fixedOut.toByteArray().decodeToString())
        assertEquals("p", providedOut.toByteArray().decodeToString())

        val overrideToFixed = Wasi03.builder().apply {
            stderr { providedOut }
            stderr = fixedOut
        }.build()
        assertEquals(WitResult.Ok(Unit), overrideToFixed.stderr.writeViaStream(flowOf("f".encodeToByteArray())).await())
        assertEquals("f", fixedOut.toByteArray().decodeToString())
        assertEquals("p", providedOut.toByteArray().decodeToString())
    }

    @Test
    fun `stdin string overload encodes UTF-8 bytes`() = runBlocking {
        val wasi = Wasi03.builder().apply {
            stdin("hello-text")
        }.build()
        val (stream, done) = wasi.stdin.readViaStream()
        assertEquals("hello-text", stream.toList().flatMap { it.toList() }.toByteArray().decodeToString())
        assertEquals(WitResult.Ok(Unit), done.await())
    }

    @Test
    fun `runWasiCommand normalizes exit codes and propagates non-exit exceptions`() {
        assertEquals(0, runWasiCommand { WitResult.Ok(Unit) })
        assertEquals(1, runWasiCommand { WitResult.Err(Unit) })
        assertEquals(0, runWasiCommand { WasiExit().exit(WitResult.Ok(Unit)) })
        assertEquals(1, runWasiCommand { WasiExit().exit(WitResult.Err(Unit)) })
        assertEquals(7, runWasiCommand { WasiExit().exitWithCode(7u) })
        assertEquals(255, runWasiCommand { WasiExit().exitWithCode(255u) })
        assertFailsWith<IllegalStateException> {
            runWasiCommand { error("unexpected host failure") }
        }
    }

    @Test
    fun `WasiPathDescriptor rejects trailing slashes on regular files, preopen self-mutation, and symlink escapes via renameAt or readlinkAt`(@TempDir tempDir: Path) = runBlocking {
        val outsideTarget = tempDir.resolve("outside.txt")
        Files.writeString(outsideTarget, "outside")
        val sandboxDir = Files.createDirectories(tempDir.resolve("sandbox"))
        Files.writeString(sandboxDir.resolve("file.txt"), "hello")
        Files.writeString(sandboxDir.resolve("target.txt"), "ok")
        val subDir = Files.createDirectories(sandboxDir.resolve("sub"))
        Files.createSymbolicLink(subDir.resolve("rel-parent-link"), Path.of("../target.txt"))
        Files.createSymbolicLink(sandboxDir.resolve("outside-link"), Path.of("../outside.txt"))

        val subNestedDir = Files.createDirectories(subDir.resolve("nested"))
        Files.createSymbolicLink(subNestedDir.resolve("two-up-link"), Path.of("../../target.txt"))

        val root = WasiPathDescriptor.createRoot(sandboxDir, readOnly = false)
        try {
            assertEquals(FsErrorCode.NotDirectory, root.openAt(PathFlags.NONE, "file.txt/", OpenFlags.NONE, DescriptorFlags.READ).errorOrNull())
            assertEquals(FsErrorCode.NotDirectory, root.openAt(PathFlags.NONE, "file.txt/sub", OpenFlags.NONE, DescriptorFlags.READ).errorOrNull())
            assertEquals(FsErrorCode.NoEntry, root.openAt(PathFlags.NONE, "missing/", OpenFlags.NONE, DescriptorFlags.READ).errorOrNull())
            assertEquals(FsErrorCode.IsDirectory, root.openAt(PathFlags.NONE, "new-entry/", OpenFlags.CREATE, DescriptorFlags.WRITE).errorOrNull())
            assertEquals(FsErrorCode.NotDirectory, root.unlinkFileAt("file.txt/").errorOrNull())
            assertEquals(FsErrorCode.NoEntry, root.unlinkFileAt("missing/").errorOrNull())
            assertEquals(FsErrorCode.NotPermitted, root.unlinkFileAt(".").errorOrNull())
            assertEquals(FsErrorCode.NotPermitted, root.renameAt(".", root, "moved-root").errorOrNull())
            assertEquals(FsErrorCode.NotPermitted, root.renameAt("sub/rel-parent-link", root, "escaped-link").errorOrNull())
            assertEquals(FsErrorCode.NotPermitted, root.renameAt("sub/nested", root, "moved-nested").errorOrNull())
            assertTrue(Files.isDirectory(subNestedDir))
            assertFalse(Files.exists(sandboxDir.resolve("moved-nested"), java.nio.file.LinkOption.NOFOLLOW_LINKS))
            assertEquals(FsErrorCode.NotPermitted, root.readlinkAt("outside-link").errorOrNull())
            assertEquals(FsErrorCode.Invalid, root.readlinkAt("file.txt").errorOrNull())
            assertEquals(FsErrorCode.Invalid, root.readlinkAt("sub").errorOrNull())
            assertEquals(FsErrorCode.Invalid, root.readlinkAt(".").errorOrNull())
            assertEquals(FsErrorCode.NoEntry, root.readlinkAt("missing").errorOrNull())

            // Moving the same symlink or directory laterally keeps relative targets inside sandboxDir.
            Files.createDirectories(sandboxDir.resolve("sub2"))
            assertEquals(WitResult.Ok(Unit), root.renameAt("sub/rel-parent-link", root, "sub2/rel-parent-link"))
            assertEquals(WitResult.Ok("../target.txt"), root.readlinkAt("sub2/rel-parent-link"))
            assertEquals(WitResult.Ok(Unit), root.renameAt("sub/nested", root, "sub2/nested"))
            assertEquals(WitResult.Ok("../../target.txt"), root.readlinkAt("sub2/nested/two-up-link"))
        } finally {
            root.close()
        }
    }

    @Test
    fun `WasiStdin awaits collection and reports IO errors, and writeViaStream closes closeable flows`() = runBlocking {
        val gate = CompletableDeferred<Unit>()
        val gatedStdin = WasiStdin {
            object : InputStream() {
                private val data = "abc".encodeToByteArray()
                private var idx = 0
                override fun read(): Int {
                    val single = ByteArray(1)
                    return if (read(single, 0, 1) < 0) -1 else single[0].toInt() and 0xFF
                }

                override fun read(b: ByteArray, off: Int, len: Int): Int {
                    runBlocking { gate.await() }
                    if (idx >= data.size) return -1
                    val n = minOf(len, data.size - idx)
                    System.arraycopy(data, idx, b, off, n)
                    idx += n
                    return n
                }
            }
        }
        val (gatedStream, gatedDone) = gatedStdin.readViaStream()
        assertFalse(gatedDone.isCompleted, "stdin result must not complete before stream consumption")
        gate.complete(Unit)
        assertEquals("abc", gatedStream.toList().fold(ByteArray(0)) { acc, chunk -> acc + chunk }.decodeToString())
        assertEquals(WitResult.Ok(Unit), gatedDone.await())

        val failingStdin = WasiStdin {
            object : InputStream() {
                override fun read(): Int = throw IOException("read boom")
                override fun read(b: ByteArray, off: Int, len: Int): Int = throw IOException("read boom")
            }
        }
        val (failingStream, failingDone) = failingStdin.readViaStream()
        assertEquals(emptyList(), failingStream.toList())
        assertEquals(WitResult.Err(ErrorCode.IO), failingDone.await())

        var flowClosed = 0
        val delegate = flowOf("x".encodeToByteArray())
        val closeableFlow = object : Flow<ByteArray> by delegate, AutoCloseable {
            override fun close() {
                flowClosed++
            }
        }
        val out = ByteArrayOutputStream()
        assertEquals(WitResult.Ok(Unit), WasiStdout(out).writeViaStream(closeableFlow).await())
        assertEquals(1, flowClosed)
        assertEquals("x", out.toString(Charsets.UTF_8))

        val failingOut = object : OutputStream() {
            override fun write(b: Int) = throw IOException("write boom")
            override fun write(b: ByteArray, off: Int, len: Int) = throw IOException("write boom")
        }
        assertEquals(WitResult.Err(ErrorCode.IO), WasiStderr(failingOut).writeViaStream(closeableFlow).await())
        assertEquals(2, flowClosed)

        // Downstream stdout IOException must attribute ErrorCode.IO to stdout, not stdin.
        val okStdin = WasiStdin { ByteArrayInputStream("hello".encodeToByteArray()) }
        val (stdinToStdout, stdinToStdoutDone) = okStdin.readViaStream()
        assertEquals(WitResult.Err(ErrorCode.IO), WasiStdout(failingOut).writeViaStream(stdinToStdout).await())
        assertEquals(WitResult.Ok(Unit), stdinToStdoutDone.await())

        // Cancelling a lazy writeViaStream Deferred before it starts must still close an AutoCloseable Flow once.
        var lazyClosed = 0
        val lazyCloseableFlow = object : Flow<ByteArray> by emptyFlow(), AutoCloseable {
            override fun close() {
                lazyClosed++
            }
        }
        val unstarted = WasiStdout(ByteArrayOutputStream()).writeViaStream(lazyCloseableFlow)
        unstarted.cancel()
        unstarted.join()
        assertEquals(1, lazyClosed)
    }

    @Test
    fun `subdirectory descriptor rejects parent traversal escapes across operations`(@TempDir tempDir: Path) = runBlocking {
        val sandboxDir = Files.createDirectories(tempDir.resolve("sandbox"))
        Files.writeString(sandboxDir.resolve("secret.txt"), "parent-secret")
        val subDir = Files.createDirectories(sandboxDir.resolve("sub"))
        val nestedDir = Files.createDirectories(subDir.resolve("nested"))
        Files.writeString(subDir.resolve("inside.txt"), "inside-ok")
        Files.createSymbolicLink(subDir.resolve("escape-link"), Path.of("../secret.txt"))
        Files.createSymbolicLink(subDir.resolve("bounce-link"), Path.of("../sub/inside.txt"))
        Files.createSymbolicLink(nestedDir.resolve("nested-escape"), Path.of("../../secret.txt"))
        Files.createSymbolicLink(nestedDir.resolve("nested-ok"), Path.of("../inside.txt"))

        val root = WasiPathDescriptor.createRoot(sandboxDir, readOnly = false)
        val sub = root.openAt(
            PathFlags.NONE,
            "sub",
            OpenFlags.DIRECTORY,
            DescriptorFlags.READ or DescriptorFlags.MUTATE_DIRECTORY,
        ).getOrThrow()
        try {
            assertEquals(FsErrorCode.NotPermitted, sub.openAt(PathFlags.NONE, "../secret.txt", OpenFlags.NONE, DescriptorFlags.READ).errorOrNull())
            assertEquals(FsErrorCode.NotPermitted, sub.openAt(PathFlags.NONE, "nested/../../secret.txt", OpenFlags.NONE, DescriptorFlags.READ).errorOrNull())
            assertEquals(FsErrorCode.NotPermitted, sub.openAt(PathFlags.SYMLINK_FOLLOW, "escape-link", OpenFlags.NONE, DescriptorFlags.READ).errorOrNull())
            assertEquals(FsErrorCode.NotPermitted, sub.openAt(PathFlags.SYMLINK_FOLLOW, "bounce-link", OpenFlags.NONE, DescriptorFlags.READ).errorOrNull())
            assertEquals(FsErrorCode.NotPermitted, sub.statAt(PathFlags.NONE, "../secret.txt").errorOrNull())
            assertEquals(FsErrorCode.NotPermitted, sub.unlinkFileAt("../secret.txt").errorOrNull())
            assertEquals(FsErrorCode.NotPermitted, sub.removeDirectoryAt("..").errorOrNull())
            assertEquals(FsErrorCode.NotPermitted, sub.renameAt("inside.txt", sub, "../moved.txt").errorOrNull())
            assertEquals(FsErrorCode.NotPermitted, sub.symlinkAt("../secret.txt", "new-escape").errorOrNull())
            assertEquals(FsErrorCode.NotPermitted, sub.symlinkAt("../sub/inside.txt", "new-bounce").errorOrNull())
            assertEquals(FsErrorCode.NotPermitted, sub.readlinkAt("escape-link").errorOrNull())
            assertEquals(FsErrorCode.NotPermitted, sub.readlinkAt("bounce-link").errorOrNull())
            assertEquals(FsErrorCode.NotPermitted, sub.readlinkAt("nested/nested-escape").errorOrNull())
            assertEquals(FsErrorCode.NotPermitted, sub.renameAt("nested/nested-ok", sub, "moved-escape").errorOrNull())
            assertEquals(WitResult.Ok("../inside.txt"), sub.readlinkAt("nested/nested-ok"))
            assertEquals(WitResult.Ok(Unit), sub.renameAt("nested/nested-ok", sub, "nested/moved-ok"))

            // Intra-subdir traversal stays permitted.
            val inside = sub.openAt(PathFlags.NONE, "nested/../inside.txt", OpenFlags.NONE, DescriptorFlags.READ).getOrThrow()
            inside.use { f ->
                val (s, done) = f.readViaStream(0uL)
                assertEquals("inside-ok", s.toList().fold(ByteArray(0)) { a, b -> a + b }.decodeToString())
                assertEquals(WitResult.Ok(Unit), done.await())
            }
            // Leaf symlink with symlinkFollow = false is rejected with Loop (NOFOLLOW_LINKS).
            assertEquals(FsErrorCode.Loop, sub.openAt(PathFlags.NONE, "escape-link", OpenFlags.NONE, DescriptorFlags.READ).errorOrNull())
            assertEquals(FsErrorCode.Loop, sub.openAt(PathFlags.NONE, "nested/moved-ok", OpenFlags.NONE, DescriptorFlags.READ).errorOrNull())
            assertEquals("parent-secret", Files.readString(sandboxDir.resolve("secret.txt")))
        } finally {
            sub.close()
            root.close()
        }
    }

    @Test
    fun `WasiPathDescriptor handles openFlags exclusive and linkAt errors consistently`(@TempDir tempDir: Path) = runBlocking {
        val sandboxDir = Files.createDirectories(tempDir.resolve("sandbox"))
        Files.createDirectories(sandboxDir.resolve("dir"))
        Files.writeString(sandboxDir.resolve("file.txt"), "data")

        val root = WasiPathDescriptor.createRoot(sandboxDir, readOnly = false)
        try {
            // EXCLUSIVE without CREATE must return Invalid for existing file, existing dir, and missing entry.
            assertEquals(FsErrorCode.Invalid, root.openAt(PathFlags.NONE, "file.txt", OpenFlags.EXCLUSIVE, DescriptorFlags.READ).errorOrNull())
            assertEquals(FsErrorCode.Invalid, root.openAt(PathFlags.NONE, "dir", OpenFlags.EXCLUSIVE, DescriptorFlags.READ).errorOrNull())
            assertEquals(FsErrorCode.Invalid, root.openAt(PathFlags.NONE, "missing.txt", OpenFlags.EXCLUSIVE, DescriptorFlags.READ).errorOrNull())

            // CREATE | EXCLUSIVE must return Exist for both existing directory and existing regular file.
            assertEquals(FsErrorCode.Exist, root.openAt(PathFlags.NONE, "dir", OpenFlags.CREATE or OpenFlags.EXCLUSIVE, DescriptorFlags.WRITE).errorOrNull())
            assertEquals(FsErrorCode.Exist, root.openAt(PathFlags.NONE, "file.txt", OpenFlags.CREATE or OpenFlags.EXCLUSIVE, DescriptorFlags.WRITE).errorOrNull())

            // linkAt must reject directories with NotPermitted, missing sources with NoEntry, and link regular files.
            assertEquals(FsErrorCode.NotPermitted, root.linkAt(PathFlags.NONE, "dir", root, "dir-link").errorOrNull())
            assertEquals(FsErrorCode.NoEntry, root.linkAt(PathFlags.NONE, "missing.txt", root, "missing-link").errorOrNull())
            assertEquals(WitResult.Ok(Unit), root.linkAt(PathFlags.NONE, "file.txt", root, "file-link.txt"))
            assertEquals("data", Files.readString(sandboxDir.resolve("file-link.txt")))
        } finally {
            root.close()
        }
    }

    @Test
    fun `WasiMonotonicClock waitUntil loops and waitFor rounds sub-ms remainders without overflow`() = runBlocking {
        val steps = longArrayOf(0L, 0L, 500_000L, 1_200_000L, 2_000_000L)
        var idx = 0
        val fakeClock = WasiMonotonicClock(nanoTime = {
            val v = steps[idx.coerceAtMost(steps.lastIndex)]
            if (idx < steps.lastIndex) idx++
            v
        })
        fakeClock.waitUntil(2_000_000uL)
        assertEquals(steps.lastIndex, idx)
        assertTrue(fakeClock.now() >= 2_000_000uL)

        // Real clock waitFor(1_900_000uL) rounds up to 2ms (not truncated to 1ms).
        val realClock = WasiMonotonicClock()
        val start = realClock.now()
        realClock.waitFor(1_900_000uL)
        val elapsed = realClock.now() - start
        assertTrue(elapsed >= 1_500_000uL, "Expected rounded-up sleep, got ${elapsed}ns")

        // Saturating duration must suspend rather than overflowing to negative delay.
        val job = launch { realClock.waitFor(ULong.MAX_VALUE) }
        delay(15L)
        assertTrue(job.isActive)
        job.cancel()
        job.join()
    }

    @Test
    fun `WasiStdout and WasiStderr serialize concurrent writes to a shared OutputStream`() = runBlocking {
        val activeWriters = java.util.concurrent.atomic.AtomicInteger(0)
        val maxConcurrent = java.util.concurrent.atomic.AtomicInteger(0)
        val collected = ByteArrayOutputStream()
        val sharedOut = object : OutputStream() {
            private fun enter(): Int {
                val cur = activeWriters.incrementAndGet()
                maxConcurrent.updateAndGet { prev -> maxOf(prev, cur) }
                return cur
            }
            override fun write(b: Int) {
                enter()
                try {
                    Thread.sleep(2)
                    collected.write(b)
                } finally {
                    activeWriters.decrementAndGet()
                }
            }
            override fun write(b: ByteArray, off: Int, len: Int) {
                enter()
                try {
                    Thread.sleep(2)
                    collected.write(b, off, len)
                } finally {
                    activeWriters.decrementAndGet()
                }
            }
            override fun flush() {
                enter()
                try {
                    collected.flush()
                } finally {
                    activeWriters.decrementAndGet()
                }
            }
        }
        val stdout = WasiStdout(sharedOut)
        val stderr = WasiStderr(sharedOut)
        val jobs = (0 until 12).map { i ->
            val target = if (i % 2 == 0) stdout else stderr
            val line = "MSG-$i\n".encodeToByteArray()
            if (i % 2 == 0) {
                (target as WasiStdout).writeViaStream(flowOf(line))
            } else {
                (target as WasiStderr).writeViaStream(flowOf(line))
            }
        }
        jobs.forEach { assertEquals(WitResult.Ok(Unit), it.await()) }
        assertEquals(1, maxConcurrent.get(), "Concurrent write/flush overlapped on shared OutputStream")
        val lines = collected.toString(Charsets.UTF_8).lines().filter { it.isNotEmpty() }.sorted()
        assertEquals((0 until 12).map { "MSG-$it" }.sorted(), lines)
    }

    @Test
    fun `WasiPathDescriptor readViaStream reads full multi-chunk file intact`(@TempDir tempDir: Path) = runBlocking {
        val sandboxDir = Files.createDirectories(tempDir.resolve("sandbox"))
        val payload = ByteArray(65536 * 2 + 1234) { (it * 31 and 0xFF).toByte() }
        Files.write(sandboxDir.resolve("multi.bin"), payload)
        WasiPathDescriptor.createRoot(sandboxDir, readOnly = true).use { root ->
            root.openAt(PathFlags.NONE, "multi.bin", OpenFlags.NONE, DescriptorFlags.READ).getOrThrow().use { file ->
                val (stream, done) = file.readViaStream(0uL)
                val chunks = stream.toList()
                assertEquals(WitResult.Ok(Unit), done.await())
                assertEquals(3, chunks.size)
                assertEquals(65536, chunks[0].size)
                assertEquals(65536, chunks[1].size)
                assertEquals(1234, chunks[2].size)
                val actual = chunks.fold(ByteArray(0)) { acc, c -> acc + c }
                assertContentEquals(payload, actual)
            }
        }
    }

    @Test
    fun `unstable wasi clocks timezone requires explicit opt-in and validates builder boundaries`() {
        val tzKeys = listOf(
            "wasi:clocks/timezone@0.3.0#iana-id",
            "wasi:clocks/timezone@0.3.0#utc-offset",
            "wasi:clocks/timezone@0.3.0#to-debug-string",
        )

        // Default Wasi03 omits timezone while registering stable clocks.
        val defaultWasi = Wasi03.builder().build()
        assertFalse(defaultWasi.includeUnstableTimezone)
        val defaultLinker = defaultWasi.registerOn(Linker())
        assertTrue(defaultLinker.isDefined("wasi:clocks/monotonic-clock@0.3.0#now"))
        assertTrue(defaultLinker.isDefined("wasi:clocks/system-clock@0.3.0#now"))
        for (key in tzKeys) {
            assertFalse(defaultLinker.isDefined(key), "Default Wasi03 must not register $key")
        }

        // Opt-in via Wasi03.Builder.includeUnstableTimezone registers timezone with configured zoneSupplier.
        val optedIn = Linker().addWasi03 {
            includeUnstableTimezone = true
            zoneSupplier = { ZoneId.of("Asia/Tokyo") }
        }
        for (key in tzKeys) {
            assertTrue(optedIn.isDefined(key), "Opted-in Wasi03 must register $key")
        }
        val optedInDebug = optedIn.call("wasi:clocks/timezone@0.3.0#to-debug-string", WitWriter()).string()
        assertEquals("Asia/Tokyo", optedInDebug)

        // Linker.addWasiClocks() omits timezone by default and registers it when explicitly supplied.
        val clocksDefault = Linker().addWasiClocks()
        assertTrue(clocksDefault.isDefined("wasi:clocks/monotonic-clock@0.3.0#now"))
        assertTrue(clocksDefault.isDefined("wasi:clocks/system-clock@0.3.0#now"))
        for (key in tzKeys) {
            assertFalse(clocksDefault.isDefined(key), "Default addWasiClocks must not register $key")
        }

        val clocksWithTz = Linker().addWasiClocks(timezone = WasiTimezone { ZoneId.of("UTC") })
        for (key in tzKeys) {
            assertTrue(clocksWithTz.isDefined(key))
        }
        assertEquals("UTC", clocksWithTz.call("wasi:clocks/timezone@0.3.0#to-debug-string", WitWriter()).string())

        // Standalone Linker.addWasiTimezone registers only timezone.
        val standaloneTz = Linker().addWasiTimezone(WasiTimezone { ZoneId.of("America/New_York") })
        assertFalse(standaloneTz.isDefined("wasi:clocks/monotonic-clock@0.3.0#now"))
        for (key in tzKeys) {
            assertTrue(standaloneTz.isDefined(key))
        }
        assertEquals("America/New_York", standaloneTz.call("wasi:clocks/timezone@0.3.0#to-debug-string", WitWriter()).string())

        // Composing default clocks / wasi03Imports with addWasiTimezone does not collide.
        val composedClocks = Linker().addWasiClocks().addWasiTimezone()
        assertTrue(composedClocks.isDefined("wasi:clocks/monotonic-clock@0.3.0#now"))
        for (key in tzKeys) {
            assertTrue(composedClocks.isDefined(key))
        }
        val composedFactory = wasi03Imports() + ImportsFactory { Linker().addWasiTimezone(WasiTimezone { ZoneId.of("UTC") }) }
        val composedLinker = composedFactory.newLinker()
        assertEquals("UTC", composedLinker.call("wasi:clocks/timezone@0.3.0#to-debug-string", WitWriter()).string())

        // Duplicate timezone registration is rejected per ADR-0011.
        assertFailsWith<IllegalArgumentException> {
            Linker().addWasiClocks(timezone = WasiTimezone()).addWasiTimezone()
        }
        assertFailsWith<IllegalArgumentException> {
            (wasi03Imports { includeUnstableTimezone = true } + ImportsFactory { Linker().addWasiTimezone() }).newLinker()
        }

        // Builder boundary checks reject contradictory clock/timezone/zoneSupplier combinations.
        assertFailsWith<IllegalArgumentException> {
            Wasi03.builder().apply {
                includeClocks = false
                includeUnstableTimezone = true
            }.build()
        }
        assertFailsWith<IllegalArgumentException> {
            Wasi03.builder().apply {
                zoneSupplier = { ZoneId.of("Asia/Tokyo") }
            }.build()
        }
        assertFailsWith<IllegalArgumentException> {
            Wasi03.builder().apply {
                zoneSupplier = ZoneId::systemDefault
            }.build()
        }
        assertFailsWith<IllegalArgumentException> {
            Wasi03.builder().apply {
                includeClocks = false
                zoneSupplier = { ZoneId.of("UTC") }
            }.build()
        }
        assertFailsWith<IllegalArgumentException> {
            wasi03Imports {
                zoneSupplier = { ZoneId.of("UTC") }
            }.newLinker()
        }
    }
}
