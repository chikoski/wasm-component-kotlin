package com.example.wasm2kt.wasifs.fs

import android.content.res.AssetFileDescriptor
import android.content.res.AssetManager
import android.content.res.Resources
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.withContext
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicReference
import wasm2kt.wasi.Tuple2
import wasm2kt.wasi.WitResult
import wasm2kt.wasi.wasi.filesystem.types.Advice
import wasm2kt.wasi.wasi.filesystem.types.Descriptor
import wasm2kt.wasi.wasi.filesystem.types.DescriptorFlags
import wasm2kt.wasi.wasi.filesystem.types.DescriptorStat
import wasm2kt.wasi.wasi.filesystem.types.DescriptorType
import wasm2kt.wasi.wasi.filesystem.types.DirectoryEntry
import wasm2kt.wasi.wasi.filesystem.types.ErrorCode
import wasm2kt.wasi.wasi.filesystem.types.Filesize
import wasm2kt.wasi.wasi.filesystem.types.MetadataHashValue
import wasm2kt.wasi.wasi.filesystem.types.NewTimestamp
import wasm2kt.wasi.wasi.filesystem.types.OpenFlags
import wasm2kt.wasi.wasi.filesystem.types.PathFlags
import java.io.Closeable
import java.io.FileInputStream
import java.io.FileNotFoundException
import java.io.InputStream
import java.nio.channels.FileChannel
import java.util.zip.ZipFile

/**
 * Abstraction for read-only hierarchical sources (APK AssetManager, res/raw, ZIP archives, or test doubles).
 */
interface ReadOnlyTreeSource {
    fun list(segments: List<String>): List<TreeEntry>?
    fun stat(segments: List<String>): TreeNodeStat?
    fun open(segments: List<String>): OpenedReadOnlyFile?
}

data class TreeEntry(
    val name: String,
    val isDirectory: Boolean,
)

data class TreeNodeStat(
    val isDirectory: Boolean,
    val size: Long,
)

sealed interface OpenedReadOnlyFile : Closeable {
    class SeekableChannel(
        val channel: FileChannel,
        val baseOffset: Long,
        val length: Long,
        private val owner: Closeable,
    ) : OpenedReadOnlyFile {
        override fun close() {
            DescriptorStreamHelpers.closeQuietly(channel)
            DescriptorStreamHelpers.closeQuietly(owner)
        }
    }

    class SequentialStream(
        val openStream: () -> InputStream,
        val policy: NonSeekableReadPolicy = NonSeekableReadPolicy.REJECT_NON_ZERO,
    ) : OpenedReadOnlyFile {
        override fun close() = Unit
    }
}

class ReadOnlyTreeDescriptor private constructor(
    private val source: ReadOnlyTreeSource,
    private val sourceTag: String,
    private val segments: List<String>,
    private val isDirectory: Boolean,
    private val flags: DescriptorFlags,
    private val fileHandle: OpenedReadOnlyFile?,
    private val dispatcher: CoroutineDispatcher,
) : Descriptor {

    override fun readViaStream(offset: Filesize): Tuple2<Flow<ByteArray>, Deferred<WitResult<Unit, ErrorCode>>> {
        return when (val handle = fileHandle) {
            null -> {
                val err = if (isDirectory) ErrorCode.IsDirectory else ErrorCode.BadDescriptor
                Tuple2(flow {}, CompletableDeferred(WitResult.Err(err)))
            }
            is OpenedReadOnlyFile.SeekableChannel -> DescriptorStreamHelpers.readFileChannel(
                channel = handle.channel,
                baseOffset = handle.baseOffset,
                lengthLimit = handle.length,
                offset = offset,
                isDirectory = isDirectory,
                flags = flags,
                dispatcher = dispatcher,
            )
            is OpenedReadOnlyFile.SequentialStream -> DescriptorStreamHelpers.readInputStream(
                openStream = handle.openStream,
                offset = offset,
                isDirectory = isDirectory,
                flags = flags,
                dispatcher = dispatcher,
                nonSeekablePolicy = handle.policy,
            )
        }
    }

    override fun writeViaStream(data: Flow<ByteArray>, offset: Filesize): Deferred<WitResult<Unit, ErrorCode>> =
        DescriptorStreamHelpers.launchWrite(data, isDirectory, flags, readOnlyMount = true) {}

    override fun appendViaStream(data: Flow<ByteArray>): Deferred<WitResult<Unit, ErrorCode>> =
        DescriptorStreamHelpers.launchWrite(data, isDirectory, flags, readOnlyMount = true) {}

    override suspend fun advise(offset: Filesize, length: Filesize, advice: Advice): WitResult<Unit, ErrorCode> =
        if (isDirectory || fileHandle == null) WitResult.Err(ErrorCode.BadDescriptor) else WitResult.Ok(Unit)

    override suspend fun syncData(): WitResult<Unit, ErrorCode> = WitResult.Ok(Unit)
    override suspend fun sync(): WitResult<Unit, ErrorCode> = WitResult.Ok(Unit)
    override suspend fun getFlags(): WitResult<DescriptorFlags, ErrorCode> = WitResult.Ok(flags)
    override suspend fun getType(): WitResult<DescriptorType, ErrorCode> =
        WitResult.Ok(if (isDirectory) DescriptorType.Directory else DescriptorType.RegularFile)

    override suspend fun setSize(size: Filesize): WitResult<Unit, ErrorCode> =
        WitResult.Err(if (isDirectory) ErrorCode.IsDirectory else ErrorCode.ReadOnly)

    override suspend fun setTimes(
        dataAccessTimestamp: NewTimestamp,
        dataModificationTimestamp: NewTimestamp,
    ): WitResult<Unit, ErrorCode> = WitResult.Err(ErrorCode.ReadOnly)

    override fun readDirectory(): Tuple2<Flow<DirectoryEntry>, Deferred<WitResult<Unit, ErrorCode>>> {
        val result = CompletableDeferred<WitResult<Unit, ErrorCode>>()
        val stream = flow {
            if (!isDirectory) {
                result.complete(WitResult.Err(ErrorCode.NotDirectory))
                return@flow
            }
            if (!flags.read) {
                result.complete(WitResult.Err(ErrorCode.BadDescriptor))
                return@flow
            }
            try {
                val entries = withContext(dispatcher) {
                    source.list(segments) ?: throw FileNotFoundException("Missing directory")
                }
                for (entry in entries) {
                    val type = if (entry.isDirectory) DescriptorType.Directory else DescriptorType.RegularFile
                    emit(DirectoryEntry(type, entry.name))
                }
                result.complete(WitResult.Ok(Unit))
            } catch (e: CancellationException) {
                result.complete(WitResult.Ok(Unit))
                throw e
            } catch (t: Throwable) {
                result.complete(WitResult.Err(WasiFsErrorMapper.map(t)))
            }
        }
        return Tuple2(stream, result)
    }

    override suspend fun createDirectoryAt(path: String): WitResult<Unit, ErrorCode> =
        checkWriteTarget(path)

    override suspend fun stat(): WitResult<DescriptorStat, ErrorCode> = withContext(dispatcher) {
        try {
            val st = source.stat(segments) ?: return@withContext WitResult.Err(ErrorCode.NoEntry)
            WitResult.Ok(toStat(st))
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            WitResult.Err(WasiFsErrorMapper.map(t))
        }
    }

    override suspend fun statAt(pathFlags: PathFlags, path: String): WitResult<DescriptorStat, ErrorCode> {
        if (!isDirectory) return WitResult.Err(ErrorCode.NotDirectory)
        val resolved = when (val r = SandboxPath.resolve(segments, path)) {
            is WitResult.Ok -> r.value
            is WitResult.Err -> return r
        }
        return withContext(dispatcher) {
            try {
                val st = source.stat(resolved) ?: return@withContext WitResult.Err(ErrorCode.NoEntry)
                if (SandboxPath.hasTrailingSlash(path) && !st.isDirectory) {
                    return@withContext WitResult.Err(ErrorCode.NotDirectory)
                }
                WitResult.Ok(toStat(st))
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                WitResult.Err(WasiFsErrorMapper.map(t))
            }
        }
    }

    override suspend fun setTimesAt(
        pathFlags: PathFlags,
        path: String,
        dataAccessTimestamp: NewTimestamp,
        dataModificationTimestamp: NewTimestamp,
    ): WitResult<Unit, ErrorCode> = checkWriteTarget(path)

    override suspend fun linkAt(
        oldPathFlags: PathFlags,
        oldPath: String,
        newDescriptor: Descriptor,
        newPath: String,
    ): WitResult<Unit, ErrorCode> = WitResult.Err(ErrorCode.ReadOnly)

    override suspend fun openAt(
        pathFlags: PathFlags,
        path: String,
        openFlags: OpenFlags,
        flags: DescriptorFlags,
    ): WitResult<Descriptor, ErrorCode> {
        if (!isDirectory) return WitResult.Err(ErrorCode.NotDirectory)
        if (flags.write || flags.mutateDirectory || openFlags.create || openFlags.truncate) {
            return WitResult.Err(ErrorCode.ReadOnly)
        }
        val resolved = when (val r = SandboxPath.resolve(segments, path)) {
            is WitResult.Ok -> r.value
            is WitResult.Err -> return r
        }
        val openedFile = AtomicReference<OpenedReadOnlyFile?>(null)
        return try {
            withContext(dispatcher) {
                try {
                    val st = source.stat(resolved) ?: return@withContext WitResult.Err(ErrorCode.NoEntry)
                    if (st.isDirectory) {
                        return@withContext WitResult.Ok(
                            ReadOnlyTreeDescriptor(source, sourceTag, resolved, true, flags, null, dispatcher),
                        )
                    }
                    if (openFlags.directory || SandboxPath.hasTrailingSlash(path)) {
                        return@withContext WitResult.Err(ErrorCode.NotDirectory)
                    }
                    val opened = source.open(resolved) ?: return@withContext WitResult.Err(ErrorCode.NoEntry)
                    openedFile.set(opened)
                    ensureActive()
                    WitResult.Ok(
                        ReadOnlyTreeDescriptor(source, sourceTag, resolved, false, flags, opened, dispatcher),
                    )
                } catch (e: CancellationException) {
                    runCatching { openedFile.getAndSet(null)?.close() }
                    throw e
                } catch (t: Throwable) {
                    runCatching { openedFile.getAndSet(null)?.close() }
                    WitResult.Err(WasiFsErrorMapper.map(t))
                }
            }
        } catch (e: CancellationException) {
            runCatching { openedFile.getAndSet(null)?.close() }
            throw e
        }
    }

    override suspend fun readlinkAt(path: String): WitResult<String, ErrorCode> {
        if (!isDirectory) return WitResult.Err(ErrorCode.NotDirectory)
        return when (val r = SandboxPath.resolve(segments, path)) {
            is WitResult.Err -> r
            is WitResult.Ok -> WitResult.Err(ErrorCode.Unsupported)
        }
    }

    override suspend fun removeDirectoryAt(path: String): WitResult<Unit, ErrorCode> = checkWriteTarget(path)

    override suspend fun renameAt(
        oldPath: String,
        newDescriptor: Descriptor,
        newPath: String,
    ): WitResult<Unit, ErrorCode> = checkWriteTarget(oldPath)

    override suspend fun symlinkAt(oldPath: String, newPath: String): WitResult<Unit, ErrorCode> =
        if (!isDirectory) WitResult.Err(ErrorCode.NotDirectory)
        else if (oldPath.startsWith("/") || oldPath.contains("\\")) WitResult.Err(ErrorCode.NotPermitted)
        else WitResult.Err(ErrorCode.ReadOnly)

    override suspend fun unlinkFileAt(path: String): WitResult<Unit, ErrorCode> = checkWriteTarget(path)

    override suspend fun isSameObject(other: Descriptor): Boolean {
        val otherTree = other as? ReadOnlyTreeDescriptor ?: return false
        return source === otherTree.source && segments == otherTree.segments
    }

    override suspend fun metadataHash(): WitResult<MetadataHashValue, ErrorCode> = withContext(dispatcher) {
        try {
            val sz = source.stat(segments)?.size ?: 0L
            WitResult.Ok(SandboxPath.metadataHash("$sourceTag:${segments.joinToString("/")}", sz, 0L))
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            WitResult.Err(WasiFsErrorMapper.map(t))
        }
    }

    override suspend fun metadataHashAt(pathFlags: PathFlags, path: String): WitResult<MetadataHashValue, ErrorCode> {
        if (!isDirectory) return WitResult.Err(ErrorCode.NotDirectory)
        val resolved = when (val r = SandboxPath.resolve(segments, path)) {
            is WitResult.Ok -> r.value
            is WitResult.Err -> return r
        }
        return withContext(dispatcher) {
            try {
                val st = source.stat(resolved) ?: return@withContext WitResult.Err(ErrorCode.NoEntry)
                WitResult.Ok(SandboxPath.metadataHash("$sourceTag:${resolved.joinToString("/")}", st.size, 0L))
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                WitResult.Err(WasiFsErrorMapper.map(t))
            }
        }
    }

    override fun close() {
        DescriptorStreamHelpers.closeQuietly(fileHandle)
    }

    private fun checkWriteTarget(path: String): WitResult<Unit, ErrorCode> {
        if (!isDirectory) return WitResult.Err(ErrorCode.NotDirectory)
        return when (val r = SandboxPath.resolve(segments, path)) {
            is WitResult.Err -> r
            is WitResult.Ok -> WitResult.Err(ErrorCode.ReadOnly)
        }
    }

    private fun toStat(st: TreeNodeStat): DescriptorStat = DescriptorStat(
        type = if (st.isDirectory) DescriptorType.Directory else DescriptorType.RegularFile,
        linkCount = 1uL,
        size = st.size.coerceAtLeast(0L).toULong(),
        dataAccessTimestamp = null,
        dataModificationTimestamp = null,
        statusChangeTimestamp = null,
    )

    companion object {
        fun createRoot(
            source: ReadOnlyTreeSource,
            sourceTag: String,
            dispatcher: CoroutineDispatcher = Dispatchers.IO,
        ): Descriptor = ReadOnlyTreeDescriptor(
            source = source,
            sourceTag = sourceTag,
            segments = emptyList(),
            isDirectory = true,
            flags = DescriptorFlags.READ,
            fileHandle = null,
            dispatcher = dispatcher,
        )
    }
}

/**
 * APK [AssetManager] tree source supporting both uncompressed (`openFd`) random-access reads
 * and compressed (`open`) sequential stream reads.
 */
class AndroidAssetTreeSource(
    private val assetManager: AssetManager,
    private val rootAssetPath: String,
) : ReadOnlyTreeSource {

    private val dirIndex: Map<List<String>, List<TreeEntry>>
    private val nodeIsDir: Map<List<String>, Boolean>
    private val sizeCache = ConcurrentHashMap<List<String>, Long>()

    init {
        val dirs = LinkedHashMap<List<String>, MutableList<TreeEntry>>()
        val types = LinkedHashMap<List<String>, Boolean>()
        types[emptyList()] = true
        scan(emptyList(), dirs, types)
        dirIndex = dirs
        nodeIsDir = types
    }

    private fun assetPathFor(segments: List<String>): String =
        if (segments.isEmpty()) rootAssetPath
        else if (rootAssetPath.isEmpty()) segments.joinToString("/")
        else "$rootAssetPath/${segments.joinToString("/")}"

    private fun scan(
        segments: List<String>,
        dirs: MutableMap<List<String>, MutableList<TreeEntry>>,
        types: MutableMap<List<String>, Boolean>,
    ) {
        val children = assetManager.list(assetPathFor(segments)).orEmpty().sorted()
        val entries = ArrayList<TreeEntry>(children.size)
        for (name in children) {
            val childSegs = segments + name
            val subChildren = assetManager.list(assetPathFor(childSegs)).orEmpty()
            val isDir = subChildren.isNotEmpty()
            entries.add(TreeEntry(name = name, isDirectory = isDir))
            types[childSegs] = isDir
            if (isDir) {
                scan(childSegs, dirs, types)
            }
        }
        dirs[segments] = entries
    }

    private fun measureSize(segments: List<String>): Long {
        val path = assetPathFor(segments)
        return try {
            assetManager.openFd(path).use { afd -> afd.length.coerceAtLeast(0L) }
        } catch (_: FileNotFoundException) {
            runCatching {
                assetManager.open(path).use { input ->
                    val buf = ByteArray(4096)
                    var total = 0L
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) break
                        total += n
                    }
                    total
                }
            }.getOrDefault(0L)
        }
    }

    override fun list(segments: List<String>): List<TreeEntry>? = dirIndex[segments]

    override fun stat(segments: List<String>): TreeNodeStat? {
        val isDir = nodeIsDir[segments] ?: return null
        if (isDir) return TreeNodeStat(isDirectory = true, size = 0L)
        val size = sizeCache.computeIfAbsent(segments) { measureSize(segments) }
        return TreeNodeStat(isDirectory = false, size = size)
    }

    override fun open(segments: List<String>): OpenedReadOnlyFile? {
        val isDir = nodeIsDir[segments] ?: return null
        if (isDir) return null
        val path = assetPathFor(segments)
        return try {
            val afd: AssetFileDescriptor = assetManager.openFd(path)
            val fis = FileInputStream(afd.fileDescriptor)
            OpenedReadOnlyFile.SeekableChannel(
                channel = fis.channel,
                baseOffset = afd.startOffset,
                length = afd.length,
                owner = Closeable {
                    DescriptorStreamHelpers.closeQuietly(fis)
                    DescriptorStreamHelpers.closeQuietly(afd)
                },
            )
        } catch (_: FileNotFoundException) {
            OpenedReadOnlyFile.SequentialStream(
                openStream = { assetManager.open(path) },
                policy = NonSeekableReadPolicy.REJECT_NON_ZERO,
            )
        }
    }
}

/**
 * APK `res/raw` read-only virtual directory source.
 */
class AndroidRawResourceTreeSource(
    private val resources: Resources,
    private val entries: Map<String, Int>,
) : ReadOnlyTreeSource {
    private val sortedNames = entries.keys.sorted()
    private val sizeCache = ConcurrentHashMap<String, Long>()

    override fun list(segments: List<String>): List<TreeEntry>? =
        if (segments.isEmpty()) sortedNames.map { TreeEntry(it, isDirectory = false) } else null

    override fun stat(segments: List<String>): TreeNodeStat? {
        if (segments.isEmpty()) return TreeNodeStat(isDirectory = true, size = 0L)
        if (segments.size > 1) return null
        val name = segments[0]
        val resId = entries[name] ?: return null
        val size = sizeCache.computeIfAbsent(name) {
            runCatching {
                resources.openRawResourceFd(resId).use { it.length.coerceAtLeast(0L) }
            }.getOrElse {
                resources.openRawResource(resId).use { input ->
                    var total = 0L
                    val buf = ByteArray(4096)
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) break
                        total += n
                    }
                    total
                }
            }
        }
        return TreeNodeStat(isDirectory = false, size = size)
    }

    override fun open(segments: List<String>): OpenedReadOnlyFile? {
        if (segments.size != 1) return null
        val resId = entries[segments[0]] ?: return null
        return try {
            val afd = resources.openRawResourceFd(resId)
            val fis = FileInputStream(afd.fileDescriptor)
            OpenedReadOnlyFile.SeekableChannel(
                channel = fis.channel,
                baseOffset = afd.startOffset,
                length = afd.length,
                owner = Closeable {
                    DescriptorStreamHelpers.closeQuietly(fis)
                    DescriptorStreamHelpers.closeQuietly(afd)
                },
            )
        } catch (_: Resources.NotFoundException) {
            null
        } catch (_: FileNotFoundException) {
            OpenedReadOnlyFile.SequentialStream(
                openStream = { resources.openRawResource(resId) },
                policy = NonSeekableReadPolicy.SKIP_SEQUENTIALLY,
            )
        }
    }
}

/**
 * ZIP archive tree source backed by [ZipFile] (compatible with both Host JVM and Android API 26+).
 */
class ZipArchiveTreeSource(
    private val zipFile: ZipFile,
) : ReadOnlyTreeSource, Closeable {
    private val dirs = LinkedHashMap<List<String>, LinkedHashSet<TreeEntry>>()
    private val stats = LinkedHashMap<List<String>, TreeNodeStat>()
    private val entryNames = LinkedHashMap<List<String>, String>()

    init {
        dirs[emptyList()] = LinkedHashSet()
        stats[emptyList()] = TreeNodeStat(isDirectory = true, size = 0L)
        val enumEntries = zipFile.entries()
        while (enumEntries.hasMoreElements()) {
            val ze = enumEntries.nextElement()
            val raw = ze.name
            if (raw.startsWith("/") || raw.contains("\\") || raw.contains("..")) continue
            val segs = raw.split('/').filter { it.isNotEmpty() && it != "." }
            if (segs.isEmpty()) continue
            var acc = emptyList<String>()
            for (i in 0 until segs.size - 1) {
                val parent = acc
                acc = acc + segs[i]
                dirs.getOrPut(parent) { LinkedHashSet() }.add(TreeEntry(segs[i], isDirectory = true))
                dirs.getOrPut(acc) { LinkedHashSet() }
                stats.putIfAbsent(acc, TreeNodeStat(isDirectory = true, size = 0L))
            }
            val leafParent = segs.dropLast(1)
            val leafName = segs.last()
            if (ze.isDirectory) {
                dirs.getOrPut(leafParent) { LinkedHashSet() }.add(TreeEntry(leafName, isDirectory = true))
                dirs.getOrPut(segs) { LinkedHashSet() }
                stats[segs] = TreeNodeStat(isDirectory = true, size = 0L)
            } else {
                dirs.getOrPut(leafParent) { LinkedHashSet() }.add(TreeEntry(leafName, isDirectory = false))
                stats[segs] = TreeNodeStat(isDirectory = false, size = ze.size.coerceAtLeast(0L))
                entryNames[segs] = raw
            }
        }
    }

    override fun list(segments: List<String>): List<TreeEntry>? =
        dirs[segments]?.sortedWith(compareBy({ !it.isDirectory }, { it.name }))

    override fun stat(segments: List<String>): TreeNodeStat? = stats[segments]

    override fun open(segments: List<String>): OpenedReadOnlyFile? {
        val name = entryNames[segments] ?: return null
        val ze = zipFile.getEntry(name) ?: return null
        return OpenedReadOnlyFile.SequentialStream(
            openStream = { zipFile.getInputStream(ze) },
            policy = NonSeekableReadPolicy.SKIP_SEQUENTIALLY,
        )
    }

    override fun close() {
        DescriptorStreamHelpers.closeQuietly(zipFile)
    }
}
