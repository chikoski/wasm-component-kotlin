package com.example.wasm2kt.wasifs

import com.example.wasm2kt.wasifs.fs.DocNode
import com.example.wasm2kt.wasifs.fs.DocumentTreeBackend
import com.example.wasm2kt.wasifs.fs.DocumentTreeDescriptor
import com.example.wasm2kt.wasifs.fs.InMemoryFileSystem
import com.example.wasm2kt.wasifs.fs.MediaCollectionItem
import com.example.wasm2kt.wasifs.fs.MediaStoreBackend
import com.example.wasm2kt.wasifs.fs.MediaStoreCollectionDescriptor
import com.example.wasm2kt.wasifs.fs.NonSeekableReadPolicy
import com.example.wasm2kt.wasifs.fs.OpenedReadOnlyFile
import com.example.wasm2kt.wasifs.fs.OpenedUriHandle
import com.example.wasm2kt.wasifs.fs.ReadOnlyTreeDescriptor
import com.example.wasm2kt.wasifs.fs.ReadOnlyTreeSource
import com.example.wasm2kt.wasifs.fs.TreeEntry
import com.example.wasm2kt.wasifs.fs.TreeNodeStat
import com.example.wasm2kt.wasifs.fs.UriCollectionDescriptor
import com.example.wasm2kt.wasifs.fs.UriContentBackend
import com.example.wasm2kt.wasifs.fs.UriMountEntry
import com.example.wasm2kt.wasifs.fs.UriStatInfo
import com.example.wasm2kt.wasifs.fs.ZipArchiveTreeSource
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import wasm2kt.wasi.WitResult
import wasm2kt.wasi.wasi.filesystem.types.DescriptorFlags
import wasm2kt.wasi.wasi.filesystem.types.DescriptorType
import wasm2kt.wasi.wasi.filesystem.types.ErrorCode
import wasm2kt.wasi.wasi.filesystem.types.OpenFlags
import wasm2kt.wasi.wasi.filesystem.types.PathFlags
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.File
import java.io.FileOutputStream
import java.nio.file.AccessDeniedException
import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

class CustomDescriptorsHostTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun inMemoryDescriptorEnforcesFullCrudAndSandbox() = runBlocking {
        val fs = InMemoryFileSystem()
        fs.putFile("seed.txt", "hello".encodeToByteArray())
        val root = fs.createRootDescriptor(readOnly = false)
        try {
            assertEquals(WitResult.Ok(Unit), root.createDirectoryAt("sub"))
            val f = root.openAt(
                PathFlags.NONE,
                "sub/data.bin",
                OpenFlags.CREATE or OpenFlags.TRUNCATE,
                DescriptorFlags.READ or DescriptorFlags.WRITE,
            ).getOrThrow()
            f.use { file ->
                assertEquals(WitResult.Ok(Unit), file.writeViaStream(flowOf("abcdef".encodeToByteArray()), 0uL).await())
                assertEquals(WitResult.Ok(Unit), file.writeViaStream(flowOf("XY".encodeToByteArray()), 2uL).await())
                assertEquals(WitResult.Ok(Unit), file.appendViaStream(flowOf("!".encodeToByteArray())).await())
                assertEquals(WitResult.Ok(Unit), file.setSize(4uL))
                assertEquals(WitResult.Ok(Unit), file.setSize(6uL))
                val (stream, done) = file.readViaStream(0uL)
                val bytes = stream.toList().fold(ByteArray(0)) { acc, c -> acc + c }
                assertEquals(WitResult.Ok(Unit), done.await())
                assertArrayEquals(byteArrayOf('a'.code.toByte(), 'b'.code.toByte(), 'X'.code.toByte(), 'Y'.code.toByte(), 0, 0), bytes)
            }

            assertEquals(ErrorCode.NotEmpty, root.removeDirectoryAt("sub").errorOrNull())
            assertEquals(WitResult.Ok(Unit), root.renameAt("sub/data.bin", root, "moved.bin"))
            assertEquals(WitResult.Ok(Unit), root.removeDirectoryAt("sub"))
            assertEquals(WitResult.Ok(Unit), root.unlinkFileAt("moved.bin"))

            // Sandbox escapes
            assertEquals(ErrorCode.NotPermitted, root.openAt(PathFlags.NONE, "../out", OpenFlags.NONE, DescriptorFlags.READ).errorOrNull())
            assertEquals(ErrorCode.NotPermitted, root.openAt(PathFlags.NONE, "/etc/passwd", OpenFlags.NONE, DescriptorFlags.READ).errorOrNull())
            assertEquals(ErrorCode.NotPermitted, root.openAt(PathFlags.NONE, "a\\b", OpenFlags.NONE, DescriptorFlags.READ).errorOrNull())
            assertEquals(ErrorCode.Invalid, root.openAt(PathFlags.NONE, "a\u0000b", OpenFlags.NONE, DescriptorFlags.READ).errorOrNull())
        } finally {
            root.close()
        }

        val roRoot = fs.createRootDescriptor(readOnly = true)
        try {
            assertEquals(ErrorCode.ReadOnly, roRoot.createDirectoryAt("dir").errorOrNull())
            assertEquals(ErrorCode.ReadOnly, roRoot.openAt(PathFlags.NONE, "new.txt", OpenFlags.CREATE, DescriptorFlags.WRITE).errorOrNull())
            assertEquals(ErrorCode.ReadOnly, roRoot.unlinkFileAt("seed.txt").errorOrNull())
        } finally {
            roRoot.close()
        }
    }

    @Test
    fun zipAndSequentialReadOnlyTreeEnforceReadOnlyAndInvalidSeek() = runBlocking {
        val zipPath = tempFolder.newFile("sample.zip")
        ZipOutputStream(FileOutputStream(zipPath)).use { zos ->
            zos.putNextEntry(ZipEntry("hello.txt"))
            zos.write("ZIP-PAYLOAD-12345".encodeToByteArray())
            zos.closeEntry()
            zos.putNextEntry(ZipEntry("nested/info.txt"))
            zos.write("NESTED".encodeToByteArray())
            zos.closeEntry()
        }

        ZipArchiveTreeSource(ZipFile(zipPath)).use { source ->
            val root = ReadOnlyTreeDescriptor.createRoot(source, "zip")
            try {
                val (dirStream, dirDone) = root.readDirectory()
                val names = dirStream.toList().map { it.name }.sorted()
                assertEquals(WitResult.Ok(Unit), dirDone.await())
                assertEquals(listOf("hello.txt", "nested"), names)

                val file = root.openAt(PathFlags.NONE, "hello.txt", OpenFlags.NONE, DescriptorFlags.READ).getOrThrow()
                file.use { f ->
                    val (s, done) = f.readViaStream(4uL)
                    val read = s.toList().fold(ByteArray(0)) { a, b -> a + b }.decodeToString()
                    assertEquals(WitResult.Ok(Unit), done.await())
                    assertEquals("PAYLOAD-12345", read)
                    assertEquals(ErrorCode.BadDescriptor, f.writeViaStream(flowOf("x".encodeToByteArray()), 0uL).await().errorOrNull())
                }

                assertEquals(ErrorCode.ReadOnly, root.createDirectoryAt("x").errorOrNull())
                assertEquals(ErrorCode.NotPermitted, root.openAt(PathFlags.NONE, "../hello.txt", OpenFlags.NONE, DescriptorFlags.READ).errorOrNull())
            } finally {
                root.close()
            }
        }

        // Strict non-seekable sequential stream (compressed asset behavior)
        val seqSource = object : ReadOnlyTreeSource {
            override fun list(segments: List<String>) =
                if (segments.isEmpty()) listOf(TreeEntry("compressed.txt", isDirectory = false)) else null

            override fun stat(segments: List<String>) = when (segments) {
                emptyList<String>() -> TreeNodeStat(isDirectory = true, size = 0L)
                listOf("compressed.txt") -> TreeNodeStat(isDirectory = false, size = 10L)
                else -> null
            }

            override fun open(segments: List<String>) =
                if (segments == listOf("compressed.txt")) {
                    OpenedReadOnlyFile.SequentialStream(
                        openStream = { ByteArrayInputStream("COMPRESSED".encodeToByteArray()) },
                        policy = NonSeekableReadPolicy.REJECT_NON_ZERO,
                    )
                } else {
                    null
                }
        }
        val seqRoot = ReadOnlyTreeDescriptor.createRoot(seqSource, "seq")
        try {
            val f = seqRoot.openAt(PathFlags.NONE, "compressed.txt", OpenFlags.NONE, DescriptorFlags.READ).getOrThrow()
            f.use { file ->
                val (s0, d0) = file.readViaStream(0uL)
                assertEquals("COMPRESSED", s0.toList().fold(ByteArray(0)) { a, b -> a + b }.decodeToString())
                assertEquals(WitResult.Ok(Unit), d0.await())

                val (s4, d4) = file.readViaStream(4uL)
                s4.toList()
                assertEquals(ErrorCode.InvalidSeek, d4.await().errorOrNull())
            }
        } finally {
            seqRoot.close()
        }
    }

    @Test
    fun uriCollectionMapsSecurityExceptionAndNonSeekablePipe() = runBlocking {
        var throwSecurity = false
        val pipeOut = ByteArrayOutputStream()
        val backend = object : UriContentBackend {
            val entries = listOf(
                UriMountEntry("pipe.txt", "content://test/pipe", writable = true),
                UriMountEntry("ro.txt", "content://test/ro", writable = false),
            )

            override fun listEntries() = entries
            override fun probeEntryAccess(entry: UriMountEntry, write: Boolean) {
                if (throwSecurity) throw SecurityException("Revoked")
                if (write && !entry.writable) throw SecurityException("No write grant")
            }

            override fun statEntry(entry: UriMountEntry) = UriStatInfo(size = 5L)

            override fun openEntry(entry: UriMountEntry, write: Boolean, truncate: Boolean): OpenedUriHandle {
                if (throwSecurity) throw SecurityException("Revoked")
                if (write && !entry.writable) throw SecurityException("No write grant")
                return OpenedUriHandle.SequentialPipe(
                    input = if (!write) ByteArrayInputStream("HELLO".encodeToByteArray()) else null,
                    output = if (write) pipeOut else null,
                    owner = Closeable {},
                )
            }
        }

        val rwRoot = UriCollectionDescriptor.createRoot(backend, readOnly = false)
        try {
            assertEquals(ErrorCode.NotPermitted, rwRoot.openAt(PathFlags.NONE, "ro.txt", OpenFlags.NONE, DescriptorFlags.WRITE).errorOrNull())
            val pipeFile = rwRoot.openAt(PathFlags.NONE, "pipe.txt", OpenFlags.NONE, DescriptorFlags.WRITE).getOrThrow()
            pipeFile.use { f ->
                assertEquals(ErrorCode.InvalidSeek, f.writeViaStream(flowOf("abc".encodeToByteArray()), 3uL).await().errorOrNull())
                assertEquals(WitResult.Ok(Unit), f.writeViaStream(flowOf("abc".encodeToByteArray()), 0uL).await())
                assertEquals("abc", pipeOut.toString(Charsets.UTF_8))
                assertEquals(ErrorCode.InvalidSeek, f.setSize(10uL).errorOrNull())
            }

            throwSecurity = true
            val (dirStream, dirDone) = rwRoot.readDirectory()
            dirStream.toList()
            assertEquals(ErrorCode.NotPermitted, dirDone.await().errorOrNull())
        } finally {
            rwRoot.close()
        }
    }

    @Test
    fun documentTreeAndMediaStoreMapErrorsAndPendingCommit() = runBlocking {
        val backingDir = tempFolder.newFolder("doc-tree")
        var revoked = false
        val docBackend = object : DocumentTreeBackend {
            private fun fileFor(id: String): File = if (id == "root") backingDir else File(backingDir, id)
            private fun idFor(f: File): String = if (f == backingDir) "root" else backingDir.toPath().relativize(f.toPath()).toString()

            override fun rootNode() = DocNode("root", "root", isDirectory = true, size = 0L, lastModifiedMillis = 0L)

            override fun listChildren(dirId: String): List<DocNode> {
                if (revoked) throw SecurityException("Revoked")
                return fileFor(dirId).listFiles().orEmpty().sortedBy { it.name }.map { f ->
                    DocNode(idFor(f), f.name, f.isDirectory, if (f.isFile) f.length() else 0L, f.lastModified())
                }
            }

            override fun stat(nodeId: String): DocNode? {
                if (revoked) throw SecurityException("Revoked")
                val f = fileFor(nodeId)
                if (!f.exists()) return null
                return DocNode(nodeId, f.name, f.isDirectory, if (f.isFile) f.length() else 0L, f.lastModified())
            }

            override fun createDirectory(parentDirId: String, name: String): DocNode {
                val f = File(fileFor(parentDirId), name)
                check(f.mkdir())
                return DocNode(idFor(f), name, true, 0L, f.lastModified())
            }

            override fun createFile(parentDirId: String, name: String): DocNode {
                val f = File(fileFor(parentDirId), name)
                check(f.createNewFile())
                return DocNode(idFor(f), name, false, 0L, f.lastModified())
            }

            override fun openFile(nodeId: String, write: Boolean, truncate: Boolean): OpenedUriHandle {
                val f = fileFor(nodeId)
                val ch = if (write) {
                    val opts = mutableListOf(
                        java.nio.file.StandardOpenOption.READ,
                        java.nio.file.StandardOpenOption.WRITE,
                    )
                    if (truncate) opts += java.nio.file.StandardOpenOption.TRUNCATE_EXISTING
                    java.nio.channels.FileChannel.open(f.toPath(), *opts.toTypedArray())
                } else {
                    java.nio.channels.FileChannel.open(f.toPath(), java.nio.file.StandardOpenOption.READ)
                }
                return OpenedUriHandle.SeekableChannel(
                    readChannel = ch,
                    writeChannel = if (write) ch else null,
                    owner = ch,
                )
            }

            override fun delete(nodeId: String) = fileFor(nodeId).delete()

            override fun rename(parentDirId: String, nodeId: String, newParentDirId: String, newName: String): Boolean {
                val src = fileFor(nodeId)
                val dst = File(fileFor(newParentDirId), newName)
                return src.renameTo(dst)
            }
        }

        val docRoot = DocumentTreeDescriptor.createRoot(docBackend, readOnly = false)
        try {
            assertEquals(WitResult.Ok(Unit), docRoot.createDirectoryAt("sub"))
            val f = docRoot.openAt(PathFlags.NONE, "sub/test.txt", OpenFlags.CREATE, DescriptorFlags.READ or DescriptorFlags.WRITE).getOrThrow()
            f.use { file ->
                assertEquals(WitResult.Ok(Unit), file.writeViaStream(flowOf("SAF".encodeToByteArray()), 0uL).await())
            }
            assertEquals(WitResult.Ok(Unit), docRoot.renameAt("sub/test.txt", docRoot, "renamed.txt"))
            assertTrue(File(backingDir, "renamed.txt").exists())
            assertEquals(WitResult.Ok(Unit), docRoot.unlinkFileAt("renamed.txt"))
            assertEquals(WitResult.Ok(Unit), docRoot.removeDirectoryAt("sub"))

            revoked = true
            val (ds, dd) = docRoot.readDirectory()
            ds.toList()
            assertEquals(ErrorCode.NotPermitted, dd.await().errorOrNull())
        } finally {
            docRoot.close()
        }

        // MediaStore pending commit & abort-on-failure & access denial
        val msDir = tempFolder.newFolder("mediastore")
        var msAllowed = true
        var committed = 0
        var aborted = 0
        val msBackend = object : MediaStoreBackend {
            override fun ensureAccess(write: Boolean) {
                if (!msAllowed) throw AccessDeniedException("Missing READ_MEDIA_IMAGES")
            }

            override fun listItems(): List<MediaCollectionItem> =
                msDir.listFiles().orEmpty().mapIndexed { idx, f ->
                    MediaCollectionItem(idx.toLong() + 1L, f.name, "content://ms/$idx", f.length(), f.lastModified())
                }

            override fun openRead(item: MediaCollectionItem): OpenedUriHandle {
                val ch = java.nio.channels.FileChannel.open(File(msDir, item.displayName).toPath(), java.nio.file.StandardOpenOption.READ)
                return OpenedUriHandle.SeekableChannel(readChannel = ch, writeChannel = null, owner = ch)
            }

            override fun createPending(displayName: String): Pair<MediaCollectionItem, OpenedUriHandle> {
                val f = File(msDir, displayName).apply { createNewFile() }
                val ch = java.nio.channels.FileChannel.open(
                    f.toPath(),
                    java.nio.file.StandardOpenOption.READ,
                    java.nio.file.StandardOpenOption.WRITE,
                    java.nio.file.StandardOpenOption.TRUNCATE_EXISTING,
                )
                val item = MediaCollectionItem(99L, displayName, "content://ms/99", 0L, f.lastModified())
                val settled = java.util.concurrent.atomic.AtomicBoolean(false)
                val handle = OpenedUriHandle.SeekableChannel(
                    readChannel = ch,
                    writeChannel = ch,
                    owner = ch,
                    onCommit = {
                        if (settled.compareAndSet(false, true)) committed++
                    },
                    onAbort = {
                        if (settled.compareAndSet(false, true)) {
                            aborted++
                            f.delete()
                        }
                    },
                )
                return item to handle
            }

            override fun deleteItem(item: MediaCollectionItem) = File(msDir, item.displayName).delete()
        }

        val msRoot = MediaStoreCollectionDescriptor.createRoot(msBackend, readOnly = false)
        try {
            val f = msRoot.openAt(PathFlags.NONE, "photo.png", OpenFlags.CREATE, DescriptorFlags.READ or DescriptorFlags.WRITE).getOrThrow()
            f.use { file ->
                assertEquals(WitResult.Ok(Unit), file.writeViaStream(flowOf("PNG".encodeToByteArray()), 0uL).await())
                assertEquals(WitResult.Ok(Unit), file.syncData())
            }
            assertEquals(1, committed)
            assertEquals(0, aborted)
            assertEquals(DescriptorType.RegularFile, msRoot.statAt(PathFlags.NONE, "photo.png").getOrThrow().type)
            assertEquals(WitResult.Ok(Unit), msRoot.unlinkFileAt("photo.png"))

            // Failing stream write must abort and delete pending entry instead of committing IS_PENDING = 0.
            val failingFile = msRoot.openAt(PathFlags.NONE, "failed.png", OpenFlags.CREATE, DescriptorFlags.READ or DescriptorFlags.WRITE).getOrThrow()
            failingFile.use { file ->
                val failingFlow = kotlinx.coroutines.flow.flow<ByteArray> {
                    emit("PARTIAL".encodeToByteArray())
                    throw java.io.IOException("Stream aborted")
                }
                assertEquals(ErrorCode.Io, file.writeViaStream(failingFlow, 0uL).await().errorOrNull())
            }
            assertEquals(1, committed)
            assertEquals(1, aborted)
            assertFalse(File(msDir, "failed.png").exists())

            msAllowed = false
            val (s, d) = msRoot.readDirectory()
            s.toList()
            assertEquals(ErrorCode.Access, d.await().errorOrNull())
        } finally {
            msRoot.close()
        }
    }

    @Test
    fun subdirectoryDescriptorsRejectParentTraversalEscapes() = runBlocking {
        // InMemoryDescriptor
        val memFs = InMemoryFileSystem()
        memFs.putFile("secret.txt", "top-secret".encodeToByteArray())
        memFs.putFile("sub/inside.txt", "ok".encodeToByteArray())
        memFs.putFile("sub/nested/deep.txt", "deep".encodeToByteArray())
        memFs.createRootDescriptor(readOnly = false).use { root ->
            val sub = root.openAt(
                PathFlags.NONE,
                "sub",
                OpenFlags.DIRECTORY,
                DescriptorFlags.READ or DescriptorFlags.MUTATE_DIRECTORY,
            ).getOrThrow()
            sub.use { d ->
                assertEquals(ErrorCode.NotPermitted, d.openAt(PathFlags.NONE, "../secret.txt", OpenFlags.NONE, DescriptorFlags.READ).errorOrNull())
                assertEquals(ErrorCode.NotPermitted, d.openAt(PathFlags.NONE, "nested/../../secret.txt", OpenFlags.NONE, DescriptorFlags.READ).errorOrNull())
                assertEquals(ErrorCode.NotPermitted, d.statAt(PathFlags.NONE, "../secret.txt").errorOrNull())
                assertEquals(ErrorCode.NotPermitted, d.unlinkFileAt("../secret.txt").errorOrNull())
                assertEquals(ErrorCode.NotPermitted, d.removeDirectoryAt("..").errorOrNull())
                assertEquals(ErrorCode.NotPermitted, d.renameAt("inside.txt", d, "../moved.txt").errorOrNull())
                assertEquals(ErrorCode.NotPermitted, d.readlinkAt("../secret.txt").errorOrNull())
                assertEquals(ErrorCode.NotPermitted, d.metadataHashAt(PathFlags.NONE, "../secret.txt").errorOrNull())

                val inside = d.openAt(PathFlags.NONE, "nested/../inside.txt", OpenFlags.NONE, DescriptorFlags.READ).getOrThrow()
                inside.use { f ->
                    val (stream, done) = f.readViaStream(0uL)
                    assertEquals("ok", stream.toList().fold(ByteArray(0)) { a, b -> a + b }.decodeToString())
                    assertEquals(WitResult.Ok(Unit), done.await())
                }
            }
        }

        // ReadOnlyTreeDescriptor
        val roSource = object : ReadOnlyTreeSource {
            private val files = mapOf(
                listOf("secret.txt") to "secret".encodeToByteArray(),
                listOf("sub", "inside.txt") to "ok".encodeToByteArray(),
            )
            override fun list(segments: List<String>) = when (segments) {
                emptyList<String>() -> listOf(TreeEntry("secret.txt", false), TreeEntry("sub", true))
                listOf("sub") -> listOf(TreeEntry("inside.txt", false))
                else -> null
            }
            override fun stat(segments: List<String>) = when {
                segments.isEmpty() || segments == listOf("sub") -> TreeNodeStat(true, 0L)
                segments in files -> TreeNodeStat(false, files.getValue(segments).size.toLong())
                else -> null
            }
            override fun open(segments: List<String>) = files[segments]?.let { bytes ->
                OpenedReadOnlyFile.SequentialStream(openStream = { ByteArrayInputStream(bytes) })
            }
        }
        ReadOnlyTreeDescriptor.createRoot(roSource, "ro").use { root ->
            val sub = root.openAt(PathFlags.NONE, "sub", OpenFlags.DIRECTORY, DescriptorFlags.READ).getOrThrow()
            sub.use { d ->
                assertEquals(ErrorCode.NotPermitted, d.openAt(PathFlags.NONE, "../secret.txt", OpenFlags.NONE, DescriptorFlags.READ).errorOrNull())
                assertEquals(ErrorCode.NotPermitted, d.statAt(PathFlags.NONE, "../secret.txt").errorOrNull())
                assertEquals(ErrorCode.NotPermitted, d.metadataHashAt(PathFlags.NONE, "../secret.txt").errorOrNull())
                val ok = d.openAt(PathFlags.NONE, "inside.txt", OpenFlags.NONE, DescriptorFlags.READ).getOrThrow()
                ok.close()
            }
        }

        // DocumentTreeDescriptor
        val docDir = tempFolder.newFolder("doc-sandbox").apply {
            File(this, "secret.txt").writeText("secret")
            File(this, "sub").mkdirs()
            File(this, "sub/inside.txt").writeText("ok")
        }
        val docBackend = object : DocumentTreeBackend {
            private fun fileFor(id: String) = if (id == "root") docDir else File(docDir, id)
            private fun idFor(f: File) = if (f == docDir) "root" else docDir.toPath().relativize(f.toPath()).toString()
            override fun rootNode() = DocNode("root", "root", true, 0L, 0L)
            override fun listChildren(dirId: String) = fileFor(dirId).listFiles().orEmpty().map { f ->
                DocNode(idFor(f), f.name, f.isDirectory, if (f.isFile) f.length() else 0L, f.lastModified())
            }
            override fun stat(nodeId: String) = fileFor(nodeId).takeIf { it.exists() }?.let { f ->
                DocNode(nodeId, f.name, f.isDirectory, if (f.isFile) f.length() else 0L, f.lastModified())
            }
            override fun createDirectory(parentDirId: String, name: String): DocNode = error("unused")
            override fun createFile(parentDirId: String, name: String): DocNode = error("unused")
            override fun openFile(nodeId: String, write: Boolean, truncate: Boolean): OpenedUriHandle = error("unused")
            override fun delete(nodeId: String): Boolean = error("unused")
            override fun rename(parentDirId: String, nodeId: String, newParentDirId: String, newName: String): Boolean = error("unused")
        }
        DocumentTreeDescriptor.createRoot(docBackend, readOnly = false).use { root ->
            val sub = root.openAt(
                PathFlags.NONE,
                "sub",
                OpenFlags.DIRECTORY,
                DescriptorFlags.READ or DescriptorFlags.MUTATE_DIRECTORY,
            ).getOrThrow()
            sub.use { d ->
                assertEquals(ErrorCode.NotPermitted, d.openAt(PathFlags.NONE, "../secret.txt", OpenFlags.NONE, DescriptorFlags.READ).errorOrNull())
                assertEquals(ErrorCode.NotPermitted, d.statAt(PathFlags.NONE, "../secret.txt").errorOrNull())
                assertEquals(ErrorCode.NotPermitted, d.unlinkFileAt("../secret.txt").errorOrNull())
                assertEquals(ErrorCode.NotPermitted, d.removeDirectoryAt("..").errorOrNull())
                assertEquals(ErrorCode.NotPermitted, d.renameAt("inside.txt", d, "../moved.txt").errorOrNull())
            }
        }
    }

    @Test
    fun inMemoryDescriptorHandlesExclusiveBufferGrowthZeroFillAndReadDirectoryCancel() = runBlocking {
        val fs = InMemoryFileSystem()
        fs.putFile("file.txt", "abc".encodeToByteArray())
        fs.createRootDescriptor(readOnly = false).use { root ->
            assertEquals(WitResult.Ok(Unit), root.createDirectoryAt("dir"))
            assertEquals(ErrorCode.Invalid, root.openAt(PathFlags.NONE, "file.txt", OpenFlags.EXCLUSIVE, DescriptorFlags.READ).errorOrNull())
            assertEquals(ErrorCode.Invalid, root.openAt(PathFlags.NONE, "dir", OpenFlags.EXCLUSIVE, DescriptorFlags.READ).errorOrNull())
            assertEquals(ErrorCode.Invalid, root.openAt(PathFlags.NONE, ".", OpenFlags.EXCLUSIVE, DescriptorFlags.READ).errorOrNull())
            assertEquals(ErrorCode.Invalid, root.openAt(PathFlags.NONE, "missing.txt", OpenFlags.EXCLUSIVE, DescriptorFlags.READ).errorOrNull())
            assertEquals(ErrorCode.Exist, root.openAt(PathFlags.NONE, "dir", OpenFlags.CREATE or OpenFlags.EXCLUSIVE, DescriptorFlags.WRITE).errorOrNull())
            assertEquals(ErrorCode.Exist, root.openAt(PathFlags.NONE, ".", OpenFlags.CREATE or OpenFlags.EXCLUSIVE, DescriptorFlags.WRITE).errorOrNull())
            assertEquals(ErrorCode.Exist, root.openAt(PathFlags.NONE, "file.txt", OpenFlags.CREATE or OpenFlags.EXCLUSIVE, DescriptorFlags.WRITE).errorOrNull())

            // Shrink then grow & write past EOF must zero-fill stale bytes.
            val f = root.openAt(PathFlags.NONE, "grow.bin", OpenFlags.CREATE, DescriptorFlags.READ or DescriptorFlags.WRITE).getOrThrow()
            f.use { file ->
                assertEquals(WitResult.Ok(Unit), file.writeViaStream(flowOf("0123456789".encodeToByteArray()), 0uL).await())
                assertEquals(WitResult.Ok(Unit), file.setSize(4uL))
                assertEquals(WitResult.Ok(Unit), file.setSize(8uL))
                assertEquals(WitResult.Ok(Unit), file.writeViaStream(flowOf("Z".encodeToByteArray()), 10uL).await())
                val (s, done) = file.readViaStream(0uL)
                val bytes = s.toList().fold(ByteArray(0)) { a, b -> a + b }
                assertEquals(WitResult.Ok(Unit), done.await())
                assertArrayEquals(
                    byteArrayOf('0'.code.toByte(), '1'.code.toByte(), '2'.code.toByte(), '3'.code.toByte(), 0, 0, 0, 0, 0, 0, 'Z'.code.toByte()),
                    bytes,
                )
            }

            // Large multi-chunk append and partial chunked read.
            val big = root.openAt(PathFlags.NONE, "big.bin", OpenFlags.CREATE, DescriptorFlags.READ or DescriptorFlags.WRITE).getOrThrow()
            big.use { file ->
                val expected = ByteArray(40_000) { (it and 0xFF).toByte() }
                val chunks = kotlinx.coroutines.flow.flow {
                    var offset = 0
                    while (offset < expected.size) {
                        val end = (offset + 500).coerceAtMost(expected.size)
                        emit(expected.copyOfRange(offset, end))
                        offset = end
                    }
                }
                assertEquals(WitResult.Ok(Unit), file.appendViaStream(chunks).await())
                assertEquals(40_000uL, file.stat().getOrThrow().size)
                val (s, done) = file.readViaStream(0uL)
                val full = s.toList().fold(ByteArray(0)) { a, b -> a + b }
                assertEquals(WitResult.Ok(Unit), done.await())
                assertArrayEquals(expected, full)
            }

            // Mid-stream cancellation of readDirectory completes done Deferred cleanly.
            val (dirStream, dirDone) = root.readDirectory()
            var taken = 0
            try {
                dirStream.collect {
                    taken++
                    if (taken == 1) throw kotlinx.coroutines.CancellationException("stop")
                }
            } catch (_: kotlinx.coroutines.CancellationException) {
            }
            assertEquals(WitResult.Ok(Unit), dirDone.await())
        }
    }

    @Test
    fun mediaStorePreservesExistingOnCreateFailureAndAbortsOnValidationFailure() = runBlocking {
        var failCreatePending = true
        var failDelete = false
        var existingAlive = true
        var committed = 0
        var aborted = 0
        val backend = object : MediaStoreBackend {
            override fun ensureAccess(write: Boolean) = Unit
            override fun listItems(): List<MediaCollectionItem> =
                if (existingAlive) listOf(MediaCollectionItem(1L, "item.txt", "content://ms/1", 3L, 100L)) else emptyList()
            override fun openRead(item: MediaCollectionItem): OpenedUriHandle = error("unused")
            override fun createPending(displayName: String): Pair<MediaCollectionItem, OpenedUriHandle> {
                if (failCreatePending) throw java.io.IOException("create failed")
                val settled = java.util.concurrent.atomic.AtomicBoolean(false)
                val handle = OpenedUriHandle.SequentialPipe(
                    input = null,
                    output = ByteArrayOutputStream(),
                    owner = Closeable {},
                    onCommit = { if (settled.compareAndSet(false, true)) committed++ },
                    onAbort = { if (settled.compareAndSet(false, true)) aborted++ },
                )
                return MediaCollectionItem(2L, displayName, "content://ms/2", 0L, 200L) to handle
            }
            override fun deleteItem(item: MediaCollectionItem): Boolean {
                if (failDelete) return false
                existingAlive = false
                return true
            }
        }
        MediaStoreCollectionDescriptor.createRoot(backend, readOnly = false).use { root ->
            // createPending failure must not delete existing item.
            assertEquals(
                ErrorCode.Io,
                root.openAt(PathFlags.NONE, "item.txt", OpenFlags.CREATE or OpenFlags.TRUNCATE, DescriptorFlags.WRITE).errorOrNull(),
            )
            assertTrue(existingAlive)

            // deleteItem failure must abort newly created pending item.
            failCreatePending = false
            failDelete = true
            assertEquals(
                ErrorCode.Access,
                root.openAt(PathFlags.NONE, "item.txt", OpenFlags.CREATE or OpenFlags.TRUNCATE, DescriptorFlags.WRITE).errorOrNull(),
            )
            assertTrue(existingAlive)
            assertEquals(0, committed)
            assertEquals(1, aborted)

            // writeViaStream validation failure must mark pending handle failed instead of committing empty row.
            failDelete = false
            val f = root.openAt(PathFlags.NONE, "bad-seek.txt", OpenFlags.CREATE, DescriptorFlags.WRITE).getOrThrow()
            f.use { file ->
                assertEquals(ErrorCode.InvalidSeek, file.writeViaStream(flowOf(byteArrayOf(1)), 5uL).await().errorOrNull())
            }
            assertEquals(0, committed)
            assertEquals(2, aborted)

            val fOverflow = root.openAt(PathFlags.NONE, "overflow.txt", OpenFlags.CREATE, DescriptorFlags.WRITE).getOrThrow()
            fOverflow.use { file ->
                assertEquals(ErrorCode.Overflow, file.writeViaStream(flowOf(byteArrayOf(1)), Long.MAX_VALUE.toULong() + 1uL).await().errorOrNull())
            }
            assertEquals(0, committed)
            assertEquals(3, aborted)
        }

        // Cancellation during createPending on CREATE|TRUNCATE must not delete existing item and must abort/close pending handle.
        var existingStillAlive = true
        var pendingClosed = false
        var pendingAborted = false
        var pendingCommitted = false
        var deleteCalled = false
        val createStarted = kotlinx.coroutines.CompletableDeferred<Unit>()
        val createGate = kotlinx.coroutines.CompletableDeferred<Unit>()
        val cancelBackend = object : MediaStoreBackend {
            override fun ensureAccess(write: Boolean) = Unit
            override fun listItems() =
                if (existingStillAlive) listOf(MediaCollectionItem(1L, "item.txt", "content://ms/1", 3L, 100L)) else emptyList()
            override fun openRead(item: MediaCollectionItem): OpenedUriHandle = error("unused")
            override fun createPending(displayName: String): Pair<MediaCollectionItem, OpenedUriHandle> {
                createStarted.complete(Unit)
                runBlocking { createGate.await() }
                val settled = java.util.concurrent.atomic.AtomicBoolean(false)
                val handle = OpenedUriHandle.SequentialPipe(
                    input = null,
                    output = ByteArrayOutputStream(),
                    owner = Closeable { pendingClosed = true },
                    onCommit = { if (settled.compareAndSet(false, true)) pendingCommitted = true },
                    onAbort = { if (settled.compareAndSet(false, true)) pendingAborted = true },
                )
                return MediaCollectionItem(2L, displayName, "content://ms/2", 0L, 200L) to handle
            }
            override fun deleteItem(item: MediaCollectionItem): Boolean {
                deleteCalled = true
                existingStillAlive = false
                return true
            }
        }
        MediaStoreCollectionDescriptor.createRoot(cancelBackend, readOnly = false).use { root ->
            val job = launch {
                root.openAt(PathFlags.NONE, "item.txt", OpenFlags.CREATE or OpenFlags.TRUNCATE, DescriptorFlags.WRITE)
            }
            createStarted.await()
            job.cancel()
            createGate.complete(Unit)
            job.join()
            assertFalse("Existing item must not be deleted when cancelled during createPending", deleteCalled)
            assertTrue(existingStillAlive)
            assertTrue(pendingClosed)
            assertTrue(pendingAborted)
            assertFalse(pendingCommitted)
        }
    }

    @Test
    fun uriCollectionAvoidsExcessProbesMapsListErrorsAndKeepsPipeStreamOpenUntilDescriptorClose() = runBlocking {
        var throwOnList = false
        var probeCalls = 0
        var openCalls = 0
        var streamClosed = false
        val entries = (1..5).map { UriMountEntry("f$it.txt", "content://test/$it", writable = false) }
        val backend = object : UriContentBackend {
            override fun listEntries(): List<UriMountEntry> {
                if (throwOnList) throw SecurityException("list denied")
                return entries
            }
            override fun probeEntryAccess(entry: UriMountEntry, write: Boolean) {
                probeCalls++
            }
            override fun statEntry(entry: UriMountEntry) = UriStatInfo(size = 3L)
            override fun openEntry(entry: UriMountEntry, write: Boolean, truncate: Boolean): OpenedUriHandle {
                openCalls++
                val input = object : ByteArrayInputStream("abc".encodeToByteArray()) {
                    override fun close() {
                        streamClosed = true
                        super.close()
                    }
                }
                return OpenedUriHandle.SequentialPipe(input = input, output = null, owner = Closeable {})
            }
        }
        UriCollectionDescriptor.createRoot(backend, readOnly = true).use { root ->
            val (ds, dd) = root.readDirectory()
            assertEquals(5, ds.toList().size)
            assertEquals(WitResult.Ok(Unit), dd.await())
            assertEquals(1, probeCalls)

            probeCalls = 0
            assertEquals(DescriptorType.Directory, root.stat().getOrThrow().type)
            assertEquals(1, probeCalls)

            probeCalls = 0
            val opened = root.openAt(PathFlags.NONE, "f1.txt", OpenFlags.NONE, DescriptorFlags.READ).getOrThrow()
            assertEquals(0, probeCalls)
            assertEquals(1, openCalls)
            val (rs, rd) = opened.readViaStream(0uL)
            assertEquals("abc", rs.toList().fold(ByteArray(0)) { a, b -> a + b }.decodeToString())
            assertEquals(WitResult.Ok(Unit), rd.await())
            assertFalse("Descriptor-owned SequentialPipe input must stay open until close()", streamClosed)
            opened.close()
            assertTrue(streamClosed)

            throwOnList = true
            assertEquals(ErrorCode.NotPermitted, root.statAt(PathFlags.NONE, "f1.txt").errorOrNull())
            assertEquals(ErrorCode.NotPermitted, root.openAt(PathFlags.NONE, "f1.txt", OpenFlags.NONE, DescriptorFlags.READ).errorOrNull())
            assertEquals(ErrorCode.NotPermitted, root.metadataHashAt(PathFlags.NONE, "f1.txt").errorOrNull())
        }
    }

    @Test
    fun openAtClosesHandlesOnCancellationAcrossAndroidSampleDescriptors() = runBlocking {
        // DocumentTreeDescriptor
        var docClosed = false
        var docAborted = false
        val docStarted = kotlinx.coroutines.CompletableDeferred<Unit>()
        val docGate = kotlinx.coroutines.CompletableDeferred<Unit>()
        val docBackend = object : DocumentTreeBackend {
            override fun rootNode() = DocNode("root", "root", true, 0L, 0L)
            override fun listChildren(dirId: String) = listOf(DocNode("f1", "f1.txt", false, 1L, 0L))
            override fun stat(nodeId: String) = rootNode()
            override fun createDirectory(parentDirId: String, name: String): DocNode = error("unused")
            override fun createFile(parentDirId: String, name: String): DocNode = error("unused")
            override fun openFile(nodeId: String, write: Boolean, truncate: Boolean): OpenedUriHandle {
                docStarted.complete(Unit)
                runBlocking { docGate.await() }
                return OpenedUriHandle.SequentialPipe(
                    input = null,
                    output = null,
                    owner = Closeable { docClosed = true },
                    onAbort = { docAborted = true },
                )
            }
            override fun delete(nodeId: String): Boolean = error("unused")
            override fun rename(parentDirId: String, nodeId: String, newParentDirId: String, newName: String): Boolean = error("unused")
        }
        DocumentTreeDescriptor.createRoot(docBackend, readOnly = true).use { root ->
            val j = launch {
                root.openAt(PathFlags.NONE, "f1.txt", OpenFlags.NONE, DescriptorFlags.READ)
            }
            docStarted.await()
            j.cancel()
            docGate.complete(Unit)
            j.join()
            assertTrue(docClosed)
            assertTrue(docAborted)
        }

        // MediaStoreCollectionDescriptor
        var msClosed = false
        var msAborted = false
        val msStarted = kotlinx.coroutines.CompletableDeferred<Unit>()
        val msGate = kotlinx.coroutines.CompletableDeferred<Unit>()
        val msBackend = object : MediaStoreBackend {
            override fun ensureAccess(write: Boolean) = Unit
            override fun listItems() = listOf(MediaCollectionItem(1L, "a.txt", "content://ms/1", 1L, 0L))
            override fun openRead(item: MediaCollectionItem): OpenedUriHandle {
                msStarted.complete(Unit)
                runBlocking { msGate.await() }
                return OpenedUriHandle.SequentialPipe(
                    input = null,
                    output = null,
                    owner = Closeable { msClosed = true },
                    onAbort = { msAborted = true },
                )
            }
            override fun createPending(displayName: String): Pair<MediaCollectionItem, OpenedUriHandle> = error("unused")
            override fun deleteItem(item: MediaCollectionItem): Boolean = error("unused")
        }
        MediaStoreCollectionDescriptor.createRoot(msBackend, readOnly = true).use { root ->
            val j = launch {
                root.openAt(PathFlags.NONE, "a.txt", OpenFlags.NONE, DescriptorFlags.READ)
            }
            msStarted.await()
            j.cancel()
            msGate.complete(Unit)
            j.join()
            assertTrue(msClosed)
            assertTrue(msAborted)
        }

        // UriCollectionDescriptor
        var uriClosed = false
        var uriAborted = false
        val uriStarted = kotlinx.coroutines.CompletableDeferred<Unit>()
        val uriGate = kotlinx.coroutines.CompletableDeferred<Unit>()
        val uriBackend = object : UriContentBackend {
            override fun listEntries() = listOf(UriMountEntry("u.txt", "content://u/1", writable = false))
            override fun probeEntryAccess(entry: UriMountEntry, write: Boolean) = Unit
            override fun statEntry(entry: UriMountEntry) = UriStatInfo(1L)
            override fun openEntry(entry: UriMountEntry, write: Boolean, truncate: Boolean): OpenedUriHandle {
                uriStarted.complete(Unit)
                runBlocking { uriGate.await() }
                return OpenedUriHandle.SequentialPipe(
                    input = null,
                    output = null,
                    owner = Closeable { uriClosed = true },
                    onAbort = { uriAborted = true },
                )
            }
        }
        UriCollectionDescriptor.createRoot(uriBackend, readOnly = true).use { root ->
            val j = launch {
                root.openAt(PathFlags.NONE, "u.txt", OpenFlags.NONE, DescriptorFlags.READ)
            }
            uriStarted.await()
            j.cancel()
            uriGate.complete(Unit)
            j.join()
            assertTrue(uriClosed)
            assertTrue(uriAborted)
        }

        // ReadOnlyTreeDescriptor
        var roClosed = false
        val roStarted = kotlinx.coroutines.CompletableDeferred<Unit>()
        val roGate = kotlinx.coroutines.CompletableDeferred<Unit>()
        val roSource = object : ReadOnlyTreeSource {
            override fun list(segments: List<String>) = listOf(TreeEntry("r.bin", false))
            override fun stat(segments: List<String>) = TreeNodeStat(false, 1L)
            override fun open(segments: List<String>): OpenedReadOnlyFile {
                roStarted.complete(Unit)
                runBlocking { roGate.await() }
                val tmp = tempFolder.newFile("ro-cancel.bin").apply { writeBytes(byteArrayOf(1)) }
                val ch = java.nio.channels.FileChannel.open(tmp.toPath(), java.nio.file.StandardOpenOption.READ)
                return OpenedReadOnlyFile.SeekableChannel(
                    channel = ch,
                    baseOffset = 0L,
                    length = 1L,
                    owner = Closeable { roClosed = true },
                )
            }
        }
        ReadOnlyTreeDescriptor.createRoot(roSource, "ro").use { root ->
            val j = launch {
                root.openAt(PathFlags.NONE, "r.bin", OpenFlags.NONE, DescriptorFlags.READ)
            }
            roStarted.await()
            j.cancel()
            roGate.complete(Unit)
            j.join()
            assertTrue(roClosed)
        }
    }
}
