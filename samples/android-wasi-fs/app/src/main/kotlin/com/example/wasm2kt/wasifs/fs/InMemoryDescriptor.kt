package com.example.wasm2kt.wasifs.fs

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.withContext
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
import java.util.concurrent.atomic.AtomicLong

/**
 * Deterministic in-memory virtual filesystem for host JVM unit tests and ART comparison probes.
 */
class InMemoryFileSystem(
    private val clockMillis: () -> Long = System::currentTimeMillis,
) {
    internal sealed class Node(var lastModifiedMillis: Long, var lastAccessMillis: Long) {
        val id: Long = nextId.getAndIncrement()

        class Dir(
            nowMillis: Long,
            val children: MutableMap<String, Node> = LinkedHashMap(),
        ) : Node(nowMillis, nowMillis)

        class File(
            nowMillis: Long,
            var buffer: ByteArray = ByteArray(0),
            var length: Int = 0,
        ) : Node(nowMillis, nowMillis) {
            fun ensureCapacity(needed: Int) {
                if (needed <= buffer.size) return
                val grown = if (buffer.isEmpty()) {
                    needed.coerceAtLeast(INITIAL_CAPACITY)
                } else {
                    val doubled = buffer.size.toLong() * 2L
                    maxOf(doubled, needed.toLong()).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
                }
                buffer = buffer.copyOf(grown)
            }

            fun resize(newLen: Int) {
                if (newLen > length) {
                    val oldLen = length
                    ensureCapacity(newLen)
                    buffer.fill(0, oldLen, newLen)
                }
                length = newLen
            }

            companion object {
                private const val INITIAL_CAPACITY = 256
            }
        }
    }

    private val lock = Any()
    private val root = Node.Dir(clockMillis())

    fun putFile(path: String, bytes: ByteArray) {
        synchronized(lock) {
            val segments = path.split('/').filter { it.isNotEmpty() && it != "." }
            require(segments.isNotEmpty()) { "path must not be empty" }
            var dir = root
            for (seg in segments.dropLast(1)) {
                val child = dir.children.getOrPut(seg) { Node.Dir(clockMillis()) }
                require(child is Node.Dir) { "non-directory segment '$seg' in '$path'" }
                dir = child
            }
            val now = clockMillis()
            dir.children[segments.last()] = Node.File(now, bytes.copyOf(), bytes.size)
        }
    }

    fun readFileOrNull(path: String): ByteArray? = synchronized(lock) {
        val segments = path.split('/').filter { it.isNotEmpty() && it != "." }
        val node = findNodeLocked(segments) as? Node.File ?: return@synchronized null
        node.buffer.copyOf(node.length)
    }

    fun createRootDescriptor(
        readOnly: Boolean = false,
        dispatcher: CoroutineDispatcher = Dispatchers.IO,
    ): Descriptor {
        val flags = if (readOnly) {
            DescriptorFlags.READ
        } else {
            DescriptorFlags.READ or DescriptorFlags.MUTATE_DIRECTORY
        }
        return InMemoryDescriptor(
            fs = this,
            segments = emptyList(),
            node = root,
            flags = flags,
            readOnlyMount = readOnly,
            dispatcher = dispatcher,
        )
    }

    internal fun findNodeLocked(segments: List<String>): Node? {
        var cur: Node = root
        for (seg in segments) {
            val dir = cur as? Node.Dir ?: return null
            cur = dir.children[seg] ?: return null
        }
        return cur
    }

    internal fun checkIntermediateDirsLocked(segments: List<String>): ErrorCode? {
        var cur: Node = root
        for (i in 0 until segments.size - 1) {
            val next = (cur as? Node.Dir)?.children?.get(segments[i]) ?: return ErrorCode.NoEntry
            if (next !is Node.Dir) return ErrorCode.NotDirectory
            cur = next
        }
        return null
    }

    internal inline fun <T> withLock(block: () -> T): T = synchronized(lock) { block() }

    internal fun now(): Long = clockMillis()

    private companion object {
        val nextId = AtomicLong(1L)
    }
}

private class InMemoryDescriptor(
    private val fs: InMemoryFileSystem,
    private val segments: List<String>,
    private val node: InMemoryFileSystem.Node,
    private val flags: DescriptorFlags,
    private val readOnlyMount: Boolean,
    private val dispatcher: CoroutineDispatcher,
) : Descriptor {

    @Volatile
    private var closed = false
    private val isDirectory: Boolean get() = node is InMemoryFileSystem.Node.Dir

    override fun readViaStream(offset: Filesize): Tuple2<Flow<ByteArray>, Deferred<WitResult<Unit, ErrorCode>>> {
        val result = CompletableDeferred<WitResult<Unit, ErrorCode>>()
        val stream = flow {
            if (closed) {
                result.complete(WitResult.Err(ErrorCode.BadDescriptor))
                return@flow
            }
            if (isDirectory) {
                result.complete(WitResult.Err(ErrorCode.IsDirectory))
                return@flow
            }
            if (!flags.read) {
                result.complete(WitResult.Err(ErrorCode.BadDescriptor))
                return@flow
            }
            val startPos = offset.toLong()
            if (startPos < 0L) {
                result.complete(WitResult.Err(ErrorCode.Overflow))
                return@flow
            }
            try {
                var pos = startPos
                val chunkSize = 16 * 1024
                while (true) {
                    val chunk = withContext(dispatcher) {
                        fs.withLock {
                            if (closed) throw java.nio.channels.ClosedChannelException()
                            val file = node as InMemoryFileSystem.Node.File
                            if (pos >= file.length) {
                                null
                            } else {
                                val start = pos.toInt()
                                val end = (pos + chunkSize).coerceAtMost(file.length.toLong()).toInt()
                                pos = end.toLong()
                                file.buffer.copyOfRange(start, end)
                            }
                        }
                    } ?: break
                    emit(chunk)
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

    override fun writeViaStream(data: Flow<ByteArray>, offset: Filesize): Deferred<WitResult<Unit, ErrorCode>> {
        val startPos = offset.toLong()
        return DescriptorStreamHelpers.launchWrite(
            data = data,
            isDirectory = isDirectory,
            flags = flags,
            readOnlyMount = readOnlyMount,
            validate = {
                when {
                    closed -> ErrorCode.BadDescriptor
                    startPos < 0L -> ErrorCode.Overflow
                    startPos > Int.MAX_VALUE -> ErrorCode.FileTooLarge
                    else -> null
                }
            },
        ) {
            var pos = startPos.toInt()
            data.collect { chunk ->
                if (chunk.isNotEmpty()) {
                    withContext(dispatcher) {
                        fs.withLock {
                            if (closed) throw java.nio.channels.ClosedChannelException()
                            val file = node as InMemoryFileSystem.Node.File
                            val neededLong = pos.toLong() + chunk.size.toLong()
                            if (neededLong > Int.MAX_VALUE) throw IllegalArgumentException("File too large")
                            val needed = neededLong.toInt()
                            file.ensureCapacity(needed)
                            if (pos > file.length) {
                                file.buffer.fill(0, file.length, pos)
                            }
                            System.arraycopy(chunk, 0, file.buffer, pos, chunk.size)
                            if (needed > file.length) {
                                file.length = needed
                            }
                            pos += chunk.size
                            file.lastModifiedMillis = fs.now()
                        }
                    }
                }
            }
        }
    }

    override fun appendViaStream(data: Flow<ByteArray>): Deferred<WitResult<Unit, ErrorCode>> =
        DescriptorStreamHelpers.launchWrite(
            data = data,
            isDirectory = isDirectory,
            flags = flags,
            readOnlyMount = readOnlyMount,
            validate = { if (closed) ErrorCode.BadDescriptor else null },
        ) {
            data.collect { chunk ->
                if (chunk.isNotEmpty()) {
                    withContext(dispatcher) {
                        fs.withLock {
                            if (closed) throw java.nio.channels.ClosedChannelException()
                            val file = node as InMemoryFileSystem.Node.File
                            val oldLen = file.length
                            val neededLong = oldLen.toLong() + chunk.size.toLong()
                            if (neededLong > Int.MAX_VALUE) throw IllegalArgumentException("File too large")
                            val needed = neededLong.toInt()
                            file.ensureCapacity(needed)
                            System.arraycopy(chunk, 0, file.buffer, oldLen, chunk.size)
                            file.length = needed
                            file.lastModifiedMillis = fs.now()
                        }
                    }
                }
            }
        }

    override suspend fun advise(offset: Filesize, length: Filesize, advice: Advice): WitResult<Unit, ErrorCode> =
        if (closed || isDirectory) WitResult.Err(ErrorCode.BadDescriptor) else WitResult.Ok(Unit)

    override suspend fun syncData(): WitResult<Unit, ErrorCode> =
        if (closed) WitResult.Err(ErrorCode.BadDescriptor) else WitResult.Ok(Unit)

    override suspend fun getFlags(): WitResult<DescriptorFlags, ErrorCode> =
        if (closed) WitResult.Err(ErrorCode.BadDescriptor) else WitResult.Ok(flags)

    override suspend fun getType(): WitResult<DescriptorType, ErrorCode> =
        if (closed) WitResult.Err(ErrorCode.BadDescriptor)
        else WitResult.Ok(if (isDirectory) DescriptorType.Directory else DescriptorType.RegularFile)

    override suspend fun setSize(size: Filesize): WitResult<Unit, ErrorCode> {
        if (closed) return WitResult.Err(ErrorCode.BadDescriptor)
        if (isDirectory) return WitResult.Err(ErrorCode.IsDirectory)
        if (readOnlyMount) return WitResult.Err(ErrorCode.ReadOnly)
        if (!flags.write) return WitResult.Err(ErrorCode.BadDescriptor)
        val newLen = size.toLong()
        if (newLen < 0L || newLen > Int.MAX_VALUE) return WitResult.Err(ErrorCode.Invalid)
        return withContext(dispatcher) {
            fs.withLock {
                val file = node as InMemoryFileSystem.Node.File
                file.resize(newLen.toInt())
                file.lastModifiedMillis = fs.now()
                WitResult.Ok(Unit)
            }
        }
    }

    override suspend fun setTimes(
        dataAccessTimestamp: NewTimestamp,
        dataModificationTimestamp: NewTimestamp,
    ): WitResult<Unit, ErrorCode> {
        if (closed) return WitResult.Err(ErrorCode.BadDescriptor)
        if (readOnlyMount) return WitResult.Err(ErrorCode.ReadOnly)
        if (!isDirectory && !flags.write) return WitResult.Err(ErrorCode.BadDescriptor)
        if (isDirectory && !flags.mutateDirectory) return WitResult.Err(ErrorCode.ReadOnly)
        return withContext(dispatcher) {
            fs.withLock {
                applyTimesLocked(node, dataAccessTimestamp, dataModificationTimestamp)
                WitResult.Ok(Unit)
            }
        }
    }

    override fun readDirectory(): Tuple2<Flow<DirectoryEntry>, Deferred<WitResult<Unit, ErrorCode>>> {
        val result = CompletableDeferred<WitResult<Unit, ErrorCode>>()
        val stream = flow {
            if (closed) {
                result.complete(WitResult.Err(ErrorCode.BadDescriptor))
                return@flow
            }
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
                    fs.withLock {
                        if (closed) throw java.nio.channels.ClosedChannelException()
                        val dir = node as InMemoryFileSystem.Node.Dir
                        dir.children.entries.map { (name, child) ->
                            val type = if (child is InMemoryFileSystem.Node.Dir) {
                                DescriptorType.Directory
                            } else {
                                DescriptorType.RegularFile
                            }
                            DirectoryEntry(type, name)
                        }
                    }
                }
                for (e in entries) emit(e)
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

    override suspend fun sync(): WitResult<Unit, ErrorCode> = syncData()

    override suspend fun createDirectoryAt(path: String): WitResult<Unit, ErrorCode> {
        if (closed) return WitResult.Err(ErrorCode.BadDescriptor)
        if (!isDirectory) return WitResult.Err(ErrorCode.NotDirectory)
        if (readOnlyMount || !flags.mutateDirectory) return WitResult.Err(ErrorCode.ReadOnly)
        val resolved = when (val r = SandboxPath.resolve(segments, path)) {
            is WitResult.Ok -> r.value
            is WitResult.Err -> return r
        }
        if (resolved.isEmpty()) return WitResult.Err(ErrorCode.Exist)
        return withContext(dispatcher) {
            fs.withLock {
                fs.checkIntermediateDirsLocked(resolved)?.let { return@withLock WitResult.Err(it) }
                val parent = fs.findNodeLocked(resolved.dropLast(1)) as? InMemoryFileSystem.Node.Dir
                    ?: return@withLock WitResult.Err(ErrorCode.NoEntry)
                val name = resolved.last()
                if (parent.children.containsKey(name)) {
                    return@withLock WitResult.Err(ErrorCode.Exist)
                }
                parent.children[name] = InMemoryFileSystem.Node.Dir(fs.now())
                WitResult.Ok(Unit)
            }
        }
    }

    override suspend fun stat(): WitResult<DescriptorStat, ErrorCode> {
        if (closed) return WitResult.Err(ErrorCode.BadDescriptor)
        return withContext(dispatcher) {
            fs.withLock { WitResult.Ok(statNode(node)) }
        }
    }

    override suspend fun statAt(pathFlags: PathFlags, path: String): WitResult<DescriptorStat, ErrorCode> {
        if (closed) return WitResult.Err(ErrorCode.BadDescriptor)
        if (!isDirectory) return WitResult.Err(ErrorCode.NotDirectory)
        val resolved = when (val r = SandboxPath.resolve(segments, path)) {
            is WitResult.Ok -> r.value
            is WitResult.Err -> return r
        }
        return withContext(dispatcher) {
            fs.withLock {
                fs.checkIntermediateDirsLocked(resolved)?.let { return@withLock WitResult.Err(it) }
                val target = fs.findNodeLocked(resolved) ?: return@withLock WitResult.Err(ErrorCode.NoEntry)
                if (SandboxPath.hasTrailingSlash(path) && target !is InMemoryFileSystem.Node.Dir) {
                    return@withLock WitResult.Err(ErrorCode.NotDirectory)
                }
                WitResult.Ok(statNode(target))
            }
        }
    }

    override suspend fun setTimesAt(
        pathFlags: PathFlags,
        path: String,
        dataAccessTimestamp: NewTimestamp,
        dataModificationTimestamp: NewTimestamp,
    ): WitResult<Unit, ErrorCode> {
        if (closed) return WitResult.Err(ErrorCode.BadDescriptor)
        if (!isDirectory) return WitResult.Err(ErrorCode.NotDirectory)
        if (readOnlyMount || !flags.mutateDirectory) return WitResult.Err(ErrorCode.ReadOnly)
        val resolved = when (val r = SandboxPath.resolve(segments, path)) {
            is WitResult.Ok -> r.value
            is WitResult.Err -> return r
        }
        return withContext(dispatcher) {
            fs.withLock {
                fs.checkIntermediateDirsLocked(resolved)?.let { return@withLock WitResult.Err(it) }
                val target = fs.findNodeLocked(resolved) ?: return@withLock WitResult.Err(ErrorCode.NoEntry)
                applyTimesLocked(target, dataAccessTimestamp, dataModificationTimestamp)
                WitResult.Ok(Unit)
            }
        }
    }

    override suspend fun linkAt(
        oldPathFlags: PathFlags,
        oldPath: String,
        newDescriptor: Descriptor,
        newPath: String,
    ): WitResult<Unit, ErrorCode> = WitResult.Err(ErrorCode.Unsupported)

    override suspend fun openAt(
        pathFlags: PathFlags,
        path: String,
        openFlags: OpenFlags,
        flags: DescriptorFlags,
    ): WitResult<Descriptor, ErrorCode> {
        if (closed) return WitResult.Err(ErrorCode.BadDescriptor)
        if (!isDirectory) return WitResult.Err(ErrorCode.NotDirectory)
        if (!openFlags.create && openFlags.exclusive) {
            return WitResult.Err(ErrorCode.Invalid)
        }
        if (flags.mutateDirectory && !this.flags.mutateDirectory) {
            return WitResult.Err(ErrorCode.ReadOnly)
        }
        if ((flags.write || flags.mutateDirectory || openFlags.truncate || openFlags.create) &&
            (readOnlyMount || !this.flags.mutateDirectory)
        ) {
            return WitResult.Err(ErrorCode.ReadOnly)
        }
        val resolved = when (val r = SandboxPath.resolve(segments, path)) {
            is WitResult.Ok -> r.value
            is WitResult.Err -> return r
        }
        return withContext(dispatcher) {
            fs.withLock {
                if (resolved.isEmpty()) {
                    if (openFlags.create && openFlags.exclusive) {
                        return@withLock WitResult.Err(ErrorCode.Exist)
                    }
                    return@withLock if (openFlags.create || openFlags.truncate || flags.write) {
                        WitResult.Err(ErrorCode.IsDirectory)
                    } else {
                        WitResult.Ok(
                            InMemoryDescriptor(fs, resolved, fs.findNodeLocked(resolved)!!, flags, readOnlyMount, dispatcher),
                        )
                    }
                }
                fs.checkIntermediateDirsLocked(resolved)?.let { return@withLock WitResult.Err(it) }
                val parent = fs.findNodeLocked(resolved.dropLast(1)) as? InMemoryFileSystem.Node.Dir
                    ?: return@withLock WitResult.Err(ErrorCode.NoEntry)
                val name = resolved.last()
                val existing = parent.children[name]
                if (existing is InMemoryFileSystem.Node.Dir) {
                    if (openFlags.create && openFlags.exclusive) {
                        return@withLock WitResult.Err(ErrorCode.Exist)
                    }
                    if (openFlags.create || openFlags.truncate || flags.write) {
                        return@withLock WitResult.Err(ErrorCode.IsDirectory)
                    }
                    return@withLock WitResult.Ok(
                        InMemoryDescriptor(fs, resolved, existing, flags, readOnlyMount, dispatcher),
                    )
                }
                if (openFlags.directory) {
                    return@withLock WitResult.Err(
                        if (existing != null) ErrorCode.NotDirectory else ErrorCode.NoEntry,
                    )
                }
                if (SandboxPath.hasTrailingSlash(path)) {
                    return@withLock when {
                        existing != null -> ErrorCode.NotDirectory
                        openFlags.create -> ErrorCode.IsDirectory
                        else -> ErrorCode.NoEntry
                    }.let { WitResult.Err(it) }
                }
                if (existing == null) {
                    if (!openFlags.create) return@withLock WitResult.Err(ErrorCode.NoEntry)
                    val created = InMemoryFileSystem.Node.File(fs.now())
                    parent.children[name] = created
                    return@withLock WitResult.Ok(
                        InMemoryDescriptor(fs, resolved, created, flags, readOnlyMount, dispatcher),
                    )
                }
                if (openFlags.create && openFlags.exclusive) {
                    return@withLock WitResult.Err(ErrorCode.Exist)
                }
                val file = existing as InMemoryFileSystem.Node.File
                if (openFlags.truncate) {
                    file.length = 0
                    file.lastModifiedMillis = fs.now()
                }
                WitResult.Ok(
                    InMemoryDescriptor(fs, resolved, file, flags, readOnlyMount, dispatcher),
                )
            }
        }
    }

    override suspend fun readlinkAt(path: String): WitResult<String, ErrorCode> {
        if (!isDirectory) return WitResult.Err(ErrorCode.NotDirectory)
        return when (val r = SandboxPath.resolve(segments, path)) {
            is WitResult.Err -> r
            is WitResult.Ok -> WitResult.Err(ErrorCode.Unsupported)
        }
    }

    override suspend fun removeDirectoryAt(path: String): WitResult<Unit, ErrorCode> {
        if (closed) return WitResult.Err(ErrorCode.BadDescriptor)
        if (!isDirectory) return WitResult.Err(ErrorCode.NotDirectory)
        if (readOnlyMount || !flags.mutateDirectory) return WitResult.Err(ErrorCode.ReadOnly)
        val resolved = when (val r = SandboxPath.resolve(segments, path)) {
            is WitResult.Ok -> r.value
            is WitResult.Err -> return r
        }
        if (resolved.isEmpty() || resolved == segments) return WitResult.Err(ErrorCode.NotPermitted)
        return withContext(dispatcher) {
            fs.withLock {
                fs.checkIntermediateDirsLocked(resolved)?.let { return@withLock WitResult.Err(it) }
                val parent = fs.findNodeLocked(resolved.dropLast(1)) as? InMemoryFileSystem.Node.Dir
                    ?: return@withLock WitResult.Err(ErrorCode.NoEntry)
                val target = parent.children[resolved.last()]
                    ?: return@withLock WitResult.Err(ErrorCode.NoEntry)
                if (target !is InMemoryFileSystem.Node.Dir) {
                    return@withLock WitResult.Err(ErrorCode.NotDirectory)
                }
                if (target.children.isNotEmpty()) {
                    return@withLock WitResult.Err(ErrorCode.NotEmpty)
                }
                parent.children.remove(resolved.last())
                WitResult.Ok(Unit)
            }
        }
    }

    override suspend fun renameAt(
        oldPath: String,
        newDescriptor: Descriptor,
        newPath: String,
    ): WitResult<Unit, ErrorCode> {
        if (closed) return WitResult.Err(ErrorCode.BadDescriptor)
        if (!isDirectory) return WitResult.Err(ErrorCode.NotDirectory)
        if (readOnlyMount || !flags.mutateDirectory) return WitResult.Err(ErrorCode.ReadOnly)
        val targetDir = newDescriptor as? InMemoryDescriptor ?: return WitResult.Err(ErrorCode.CrossDevice)
        if (targetDir.fs !== fs) return WitResult.Err(ErrorCode.CrossDevice)
        if (!targetDir.isDirectory) return WitResult.Err(ErrorCode.NotDirectory)
        if (targetDir.readOnlyMount || !targetDir.flags.mutateDirectory) {
            return WitResult.Err(ErrorCode.ReadOnly)
        }
        val oldResolved = when (val r = SandboxPath.resolve(segments, oldPath)) {
            is WitResult.Ok -> r.value
            is WitResult.Err -> return r
        }
        val newResolved = when (val r = SandboxPath.resolve(targetDir.segments, newPath)) {
            is WitResult.Ok -> r.value
            is WitResult.Err -> return r
        }
        if (oldResolved.isEmpty() || oldResolved == segments || newResolved.isEmpty() || newResolved == targetDir.segments) {
            return WitResult.Err(ErrorCode.NotPermitted)
        }
        return withContext(dispatcher) {
            fs.withLock {
                fs.checkIntermediateDirsLocked(oldResolved)?.let { return@withLock WitResult.Err(it) }
                fs.checkIntermediateDirsLocked(newResolved)?.let { return@withLock WitResult.Err(it) }
                val oldParent = fs.findNodeLocked(oldResolved.dropLast(1)) as? InMemoryFileSystem.Node.Dir
                    ?: return@withLock WitResult.Err(ErrorCode.NoEntry)
                val newParent = fs.findNodeLocked(newResolved.dropLast(1)) as? InMemoryFileSystem.Node.Dir
                    ?: return@withLock WitResult.Err(ErrorCode.NoEntry)
                val moving = oldParent.children[oldResolved.last()]
                    ?: return@withLock WitResult.Err(ErrorCode.NoEntry)
                if (moving is InMemoryFileSystem.Node.Dir &&
                    newResolved.size >= oldResolved.size &&
                    newResolved.subList(0, oldResolved.size) == oldResolved
                ) {
                    return@withLock WitResult.Err(ErrorCode.Invalid)
                }
                val existingDest = newParent.children[newResolved.last()]
                if (existingDest != null && existingDest !== moving) {
                    if (moving is InMemoryFileSystem.Node.Dir && existingDest !is InMemoryFileSystem.Node.Dir) {
                        return@withLock WitResult.Err(ErrorCode.NotDirectory)
                    }
                    if (moving !is InMemoryFileSystem.Node.Dir && existingDest is InMemoryFileSystem.Node.Dir) {
                        return@withLock WitResult.Err(ErrorCode.IsDirectory)
                    }
                    if (existingDest is InMemoryFileSystem.Node.Dir && existingDest.children.isNotEmpty()) {
                        return@withLock WitResult.Err(ErrorCode.NotEmpty)
                    }
                }
                oldParent.children.remove(oldResolved.last())
                newParent.children[newResolved.last()] = moving
                WitResult.Ok(Unit)
            }
        }
    }

    override suspend fun symlinkAt(oldPath: String, newPath: String): WitResult<Unit, ErrorCode> {
        if (!isDirectory) return WitResult.Err(ErrorCode.NotDirectory)
        if (readOnlyMount || !flags.mutateDirectory) return WitResult.Err(ErrorCode.ReadOnly)
        if (oldPath.isEmpty() || oldPath.indexOf('\u0000') >= 0) return WitResult.Err(ErrorCode.Invalid)
        if (oldPath.startsWith("/") || oldPath.contains("\\")) return WitResult.Err(ErrorCode.NotPermitted)
        return WitResult.Err(ErrorCode.Unsupported)
    }

    override suspend fun unlinkFileAt(path: String): WitResult<Unit, ErrorCode> {
        if (closed) return WitResult.Err(ErrorCode.BadDescriptor)
        if (!isDirectory) return WitResult.Err(ErrorCode.NotDirectory)
        if (readOnlyMount || !flags.mutateDirectory) return WitResult.Err(ErrorCode.ReadOnly)
        val resolved = when (val r = SandboxPath.resolve(segments, path)) {
            is WitResult.Ok -> r.value
            is WitResult.Err -> return r
        }
        if (resolved.isEmpty() || resolved == segments) return WitResult.Err(ErrorCode.NotPermitted)
        return withContext(dispatcher) {
            fs.withLock {
                fs.checkIntermediateDirsLocked(resolved)?.let { return@withLock WitResult.Err(it) }
                val parent = fs.findNodeLocked(resolved.dropLast(1)) as? InMemoryFileSystem.Node.Dir
                    ?: return@withLock WitResult.Err(ErrorCode.NoEntry)
                val target = parent.children[resolved.last()]
                    ?: return@withLock WitResult.Err(ErrorCode.NoEntry)
                if (target is InMemoryFileSystem.Node.Dir) {
                    return@withLock WitResult.Err(ErrorCode.IsDirectory)
                }
                if (SandboxPath.hasTrailingSlash(path)) {
                    return@withLock WitResult.Err(ErrorCode.NotDirectory)
                }
                parent.children.remove(resolved.last())
                WitResult.Ok(Unit)
            }
        }
    }

    override suspend fun isSameObject(other: Descriptor): Boolean {
        val otherMem = other as? InMemoryDescriptor ?: return false
        return fs === otherMem.fs && node === otherMem.node
    }

    override suspend fun metadataHash(): WitResult<MetadataHashValue, ErrorCode> {
        if (closed) return WitResult.Err(ErrorCode.BadDescriptor)
        return withContext(dispatcher) {
            fs.withLock {
                val sz = (node as? InMemoryFileSystem.Node.File)?.length?.toLong() ?: 0L
                WitResult.Ok(SandboxPath.metadataHash("mem:${node.id}", sz, node.lastModifiedMillis))
            }
        }
    }

    override suspend fun metadataHashAt(pathFlags: PathFlags, path: String): WitResult<MetadataHashValue, ErrorCode> {
        if (closed) return WitResult.Err(ErrorCode.BadDescriptor)
        if (!isDirectory) return WitResult.Err(ErrorCode.NotDirectory)
        val resolved = when (val r = SandboxPath.resolve(segments, path)) {
            is WitResult.Ok -> r.value
            is WitResult.Err -> return r
        }
        return withContext(dispatcher) {
            fs.withLock {
                val target = fs.findNodeLocked(resolved) ?: return@withLock WitResult.Err(ErrorCode.NoEntry)
                val sz = (target as? InMemoryFileSystem.Node.File)?.length?.toLong() ?: 0L
                WitResult.Ok(SandboxPath.metadataHash("mem:${target.id}", sz, target.lastModifiedMillis))
            }
        }
    }

    override fun close() {
        closed = true
    }

    private fun statNode(target: InMemoryFileSystem.Node): DescriptorStat {
        val type = if (target is InMemoryFileSystem.Node.Dir) DescriptorType.Directory else DescriptorType.RegularFile
        val size = if (target is InMemoryFileSystem.Node.File) target.length.toULong() else 0uL
        val atime = SandboxPath.instantMillis(target.lastAccessMillis)
        val mtime = SandboxPath.instantMillis(target.lastModifiedMillis)
        return DescriptorStat(
            type = type,
            linkCount = 1uL,
            size = size,
            dataAccessTimestamp = atime,
            dataModificationTimestamp = mtime,
            statusChangeTimestamp = mtime,
        )
    }

    private fun applyTimesLocked(
        target: InMemoryFileSystem.Node,
        atime: NewTimestamp,
        mtime: NewTimestamp,
    ) {
        val now = fs.now()
        when (atime) {
            NewTimestamp.NoChange -> Unit
            NewTimestamp.Now -> target.lastAccessMillis = now
            is NewTimestamp.Timestamp -> target.lastAccessMillis = atime.value.seconds * 1000L + atime.value.nanoseconds.toLong() / 1_000_000L
        }
        when (mtime) {
            NewTimestamp.NoChange -> Unit
            NewTimestamp.Now -> target.lastModifiedMillis = now
            is NewTimestamp.Timestamp -> target.lastModifiedMillis = mtime.value.seconds * 1000L + mtime.value.nanoseconds.toLong() / 1_000_000L
        }
    }
}
