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
import com.example.wasm2kt.wasifs.probe.WasiFsProbeComponent
import com.example.wasm2kt.wasifs.probe.exports.example.wasi_fs_probe.probe.CheckOutcome
import com.example.wasm2kt.wasifs.probe.exports.example.wasi_fs_probe.probe.MountCapability
import com.example.wasm2kt.wasifs.probe.exports.example.wasi_fs_probe.probe.listMounts
import com.example.wasm2kt.wasifs.probe.exports.example.wasi_fs_probe.probe.probeMount
import com.example.wasm2kt.wasifs.probe.exports.example.wasi_fs_probe.probe.readBytes
import com.example.wasm2kt.wasifs.probe.exports.example.wasi_fs_probe.probe.writeBytes
import com.example.wasm2kt.wasifs.probe.imports
import com.example.wasm2kt.wasifs.probe.withSession
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import wasm2kt.wasi.wasi.filesystem.types.ErrorCode
import wasm2kt.wasi.wasi03Imports
import java.io.ByteArrayInputStream
import java.io.File
import java.io.FileOutputStream
import java.nio.channels.FileChannel
import java.nio.file.StandardOpenOption
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

class WasiProbeHostE2ETest {
    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun aotProbeGuestRunsAllMountSuitesOnHostJvm() {
        val rwDir = tempFolder.newFolder("rw").toPath()
        val roDir = tempFolder.newFolder("ro").apply {
            resolve("ro.txt").writeText("READONLY-FILE")
        }.toPath()
        val zipPath = tempFolder.newFile("test.zip")
        ZipOutputStream(FileOutputStream(zipPath)).use { zos ->
            zos.putNextEntry(ZipEntry("hello.txt"))
            zos.write("HELLO-FROM-ZIP".encodeToByteArray())
            zos.closeEntry()
        }
        val memFs = InMemoryFileSystem().apply { putFile("seed.txt", "SEED".encodeToByteArray()) }
        val strictSeqSource = object : ReadOnlyTreeSource {
            override fun list(segments: List<String>) =
                if (segments.isEmpty()) listOf(TreeEntry("compressed.txt", false)) else null
            override fun stat(segments: List<String>) = when (segments) {
                emptyList<String>() -> TreeNodeStat(true, 0L)
                listOf("compressed.txt") -> TreeNodeStat(false, 10L)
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
        val deniedBackend = object : UriContentBackend {
            override fun listEntries() = listOf(UriMountEntry("secret.txt", "content://denied/1", false))
            override fun probeEntryAccess(entry: UriMountEntry, write: Boolean) {
                throw SecurityException("Revoked")
            }
            override fun statEntry(entry: UriMountEntry) = UriStatInfo(0L)
            override fun openEntry(entry: UriMountEntry, write: Boolean, truncate: Boolean): OpenedUriHandle {
                throw SecurityException("Revoked")
            }
        }
        val docDir = tempFolder.newFolder("doc-tree")
        val docBackend = object : DocumentTreeBackend {
            private fun fileFor(id: String) = if (id == "root") docDir else File(docDir, id)
            private fun idFor(f: File) = if (f == docDir) "root" else docDir.toPath().relativize(f.toPath()).toString()
            override fun rootNode() = DocNode("root", "root", true, 0L, 0L)
            override fun listChildren(dirId: String) = fileFor(dirId).listFiles().orEmpty().sortedBy { it.name }.map { f ->
                DocNode(idFor(f), f.name, f.isDirectory, if (f.isFile) f.length() else 0L, f.lastModified())
            }
            override fun stat(nodeId: String): DocNode? {
                val f = fileFor(nodeId)
                return if (f.exists()) DocNode(nodeId, f.name, f.isDirectory, if (f.isFile) f.length() else 0L, f.lastModified()) else null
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
                val opts = buildList {
                    add(StandardOpenOption.READ)
                    if (write) add(StandardOpenOption.WRITE)
                    if (truncate) add(StandardOpenOption.TRUNCATE_EXISTING)
                }
                val ch = FileChannel.open(f.toPath(), *opts.toTypedArray())
                return OpenedUriHandle.SeekableChannel(ch, if (write) ch else null, ch)
            }
            override fun delete(nodeId: String) = fileFor(nodeId).delete()
            override fun rename(parentDirId: String, nodeId: String, newParentDirId: String, newName: String) =
                fileFor(nodeId).renameTo(File(fileFor(newParentDirId), newName))
        }
        val msDir = tempFolder.newFolder("mediastore")
        var msCommitted = false
        val msBackend = object : MediaStoreBackend {
            override fun ensureAccess(write: Boolean) = Unit
            override fun listItems() = msDir.listFiles().orEmpty().mapIndexed { idx, f ->
                MediaCollectionItem(idx.toLong() + 1L, f.name, "content://ms/$idx", f.length(), f.lastModified())
            }
            override fun openRead(item: MediaCollectionItem): OpenedUriHandle {
                val ch = FileChannel.open(File(msDir, item.displayName).toPath(), StandardOpenOption.READ)
                return OpenedUriHandle.SeekableChannel(ch, null, ch)
            }
            override fun createPending(displayName: String): Pair<MediaCollectionItem, OpenedUriHandle> {
                val f = File(msDir, displayName).apply { createNewFile() }
                val ch = FileChannel.open(f.toPath(), StandardOpenOption.READ, StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING)
                val item = MediaCollectionItem(99L, displayName, "content://ms/99", 0L, f.lastModified())
                val handle = OpenedUriHandle.SeekableChannel(
                    readChannel = ch,
                    writeChannel = ch,
                    owner = ch,
                    onCommit = { msCommitted = true },
                )
                return item to handle
            }
            override fun deleteItem(item: MediaCollectionItem) = File(msDir, item.displayName).delete()
        }

        ZipArchiveTreeSource(ZipFile(zipPath)).use { zipSource ->
            val wasiBase = wasi03Imports {
                mounts {
                    readWrite("/path/rw", rwDir)
                    readOnly("/path/ro", roDir)
                    custom("/zip") { ReadOnlyTreeDescriptor.createRoot(zipSource, "zip") }
                    custom("/mem") { memFs.createRootDescriptor(readOnly = false) }
                    custom("/seq") { ReadOnlyTreeDescriptor.createRoot(strictSeqSource, "seq") }
                    custom("/denied") { UriCollectionDescriptor.createRoot(deniedBackend, readOnly = false) }
                    custom("/doc-tree") { DocumentTreeDescriptor.createRoot(docBackend, readOnly = false) }
                    custom("/mediastore") { MediaStoreCollectionDescriptor.createRoot(msBackend, readOnly = false) }
                }
            }
            val appImports = imports(base = wasiBase)
            withSession(WasiFsProbeComponent, appImports) {
                runBlocking {
                    val mounts = listMounts()
                    assertEquals(8, mounts.size)
                    assertEquals(ErrorCode.NotPermitted, mounts.first { it.guestPath == "/denied" }.error)

                    val suites = listOf(
                        probeMount("/path/rw", MountCapability.FULL_READ_WRITE, null),
                        probeMount("/path/ro", MountCapability.READ_ONLY, "ro.txt"),
                        probeMount("/zip", MountCapability.READ_ONLY, "hello.txt"),
                        probeMount("/mem", MountCapability.FULL_READ_WRITE, null),
                        probeMount("/seq", MountCapability.READ_ONLY, "compressed.txt"),
                        probeMount("/denied", MountCapability.DENIED_OR_REVOKED, "secret.txt"),
                        probeMount("/doc-tree", MountCapability.FULL_READ_WRITE, null),
                        probeMount("/mediastore", MountCapability.VIRTUAL_WRITABLE, "pending.txt"),
                    )
                    for (report in suites) {
                        val failures = report.checks.filter { it.outcome == CheckOutcome.FAILED }
                        assertTrue(
                            "Failures in ${report.guestPath}: $failures",
                            failures.isEmpty(),
                        )
                    }
                    assertTrue("MediaStore IS_PENDING commit must execute", msCommitted)
                    assertEquals(ErrorCode.InvalidSeek, readBytes("/seq", "compressed.txt", 4uL, 16u).errorOrNull())
                    assertEquals(ErrorCode.NotPermitted, writeBytes("/denied", "secret.txt", 0uL, byteArrayOf(1), false, false).errorOrNull())
                }
            }
        }
    }
}
