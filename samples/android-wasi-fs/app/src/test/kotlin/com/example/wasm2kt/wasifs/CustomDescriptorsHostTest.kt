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
}
