package com.example.wasm2kt.wasifs.fs

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.withContext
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
import java.nio.ByteBuffer
import java.nio.channels.ClosedChannelException

data class DocNode(
    val id: String,
    val name: String,
    val isDirectory: Boolean,
    val size: Long,
    val lastModifiedMillis: Long,
)

interface DocumentTreeBackend {
    fun rootNode(): DocNode
    fun listChildren(dirId: String): List<DocNode>
    fun stat(nodeId: String): DocNode?
    fun createDirectory(parentDirId: String, name: String): DocNode
    fun createFile(parentDirId: String, name: String): DocNode
    fun openFile(nodeId: String, write: Boolean, truncate: Boolean): OpenedUriHandle
    fun delete(nodeId: String): Boolean
    fun rename(parentDirId: String, nodeId: String, newParentDirId: String, newName: String): Boolean
}

/**
 * [Descriptor] implementation over SAF `OpenDocumentTree` directories and [DocumentFile].
 */
class DocumentTreeDescriptor private constructor(
    private val backend: DocumentTreeBackend,
    private val segments: List<String>,
    private val nodeId: String,
    private val isDirectory: Boolean,
    private val readOnlyMount: Boolean,
    private val flags: DescriptorFlags,
    private val handle: OpenedUriHandle?,
    private val dispatcher: CoroutineDispatcher,
) : Descriptor {

    override fun readViaStream(offset: Filesize): Tuple2<Flow<ByteArray>, Deferred<WitResult<Unit, ErrorCode>>> {
        return when (val h = handle) {
            null -> Tuple2(
                flow {},
                CompletableDeferred(WitResult.Err(if (isDirectory) ErrorCode.IsDirectory else ErrorCode.BadDescriptor)),
            )
            is OpenedUriHandle.SeekableChannel -> DescriptorStreamHelpers.readFileChannel(
                channel = h.readChannel,
                baseOffset = 0L,
                lengthLimit = null,
                offset = offset,
                isDirectory = isDirectory,
                flags = flags,
                dispatcher = dispatcher,
            )
            is OpenedUriHandle.SequentialPipe -> {
                val input = h.input
                if (input == null) {
                    Tuple2(flow {}, CompletableDeferred(WitResult.Err(ErrorCode.BadDescriptor)))
                } else {
                    DescriptorStreamHelpers.readInputStream(
                        openStream = { input },
                        offset = offset,
                        isDirectory = isDirectory,
                        flags = flags,
                        dispatcher = dispatcher,
                        closeStream = false,
                    )
                }
            }
        }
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
                    handle == null -> ErrorCode.BadDescriptor
                    startPos < 0L -> ErrorCode.Overflow
                    handle is OpenedUriHandle.SequentialPipe && startPos > 0L -> ErrorCode.InvalidSeek
                    else -> null
                }
            },
        ) {
            when (val h = handle!!) {
                is OpenedUriHandle.SeekableChannel -> {
                    val ch = h.writeChannel ?: throw SecurityException("Descriptor not writable")
                    var pos = startPos
                    data.collect { chunk ->
                        if (chunk.isNotEmpty()) {
                            withContext(dispatcher) {
                                if (!ch.isOpen) throw ClosedChannelException()
                                val buf = ByteBuffer.wrap(chunk)
                                while (buf.hasRemaining()) {
                                    pos += ch.write(buf, pos)
                                }
                            }
                        }
                    }
                }
                is OpenedUriHandle.SequentialPipe -> {
                    val out = h.output ?: throw SecurityException("Descriptor not writable")
                    data.collect { chunk ->
                        if (chunk.isNotEmpty()) {
                            withContext(dispatcher) {
                                out.write(chunk)
                                out.flush()
                            }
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
            validate = { if (handle == null) ErrorCode.BadDescriptor else null },
        ) {
            when (val h = handle!!) {
                is OpenedUriHandle.SeekableChannel -> {
                    val ch = h.writeChannel ?: throw SecurityException("Descriptor not writable")
                    data.collect { chunk ->
                        if (chunk.isNotEmpty()) {
                            withContext(dispatcher) {
                                synchronized(ch) {
                                    if (!ch.isOpen) throw ClosedChannelException()
                                    var pos = ch.size()
                                    val buf = ByteBuffer.wrap(chunk)
                                    while (buf.hasRemaining()) {
                                        pos += ch.write(buf, pos)
                                    }
                                }
                            }
                        }
                    }
                }
                is OpenedUriHandle.SequentialPipe -> {
                    val out = h.output ?: throw SecurityException("Descriptor not writable")
                    data.collect { chunk ->
                        if (chunk.isNotEmpty()) {
                            withContext(dispatcher) {
                                out.write(chunk)
                                out.flush()
                            }
                        }
                    }
                }
            }
        }

    override suspend fun advise(offset: Filesize, length: Filesize, advice: Advice): WitResult<Unit, ErrorCode> =
        if (isDirectory || handle == null) WitResult.Err(ErrorCode.BadDescriptor) else WitResult.Ok(Unit)

    override suspend fun syncData(): WitResult<Unit, ErrorCode> = withContext(dispatcher) {
        try {
            when (val h = handle) {
                is OpenedUriHandle.SeekableChannel -> {
                    val ch = h.writeChannel
                    if (ch != null && flags.write && !readOnlyMount && ch.isOpen) ch.force(false)
                }
                is OpenedUriHandle.SequentialPipe -> h.output?.flush()
                null -> Unit
            }
            WitResult.Ok(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            WitResult.Err(WasiFsErrorMapper.map(t))
        }
    }

    override suspend fun sync(): WitResult<Unit, ErrorCode> = syncData()
    override suspend fun getFlags(): WitResult<DescriptorFlags, ErrorCode> = WitResult.Ok(flags)
    override suspend fun getType(): WitResult<DescriptorType, ErrorCode> =
        WitResult.Ok(if (isDirectory) DescriptorType.Directory else DescriptorType.RegularFile)

    override suspend fun setSize(size: Filesize): WitResult<Unit, ErrorCode> {
        if (isDirectory) return WitResult.Err(ErrorCode.IsDirectory)
        if (readOnlyMount) return WitResult.Err(ErrorCode.ReadOnly)
        if (!flags.write) return WitResult.Err(ErrorCode.BadDescriptor)
        val ch = (handle as? OpenedUriHandle.SeekableChannel)?.writeChannel ?: return WitResult.Err(ErrorCode.InvalidSeek)
        val newSize = size.toLong()
        if (newSize < 0L) return WitResult.Err(ErrorCode.Invalid)
        return withContext(dispatcher) {
            try {
                synchronized(ch) {
                    val cur = ch.size()
                    if (newSize < cur) ch.truncate(newSize) else if (newSize > cur) ch.write(ByteBuffer.allocate(1), newSize - 1)
                }
                WitResult.Ok(Unit)
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                WitResult.Err(WasiFsErrorMapper.map(t))
            }
        }
    }

    override suspend fun setTimes(
        dataAccessTimestamp: NewTimestamp,
        dataModificationTimestamp: NewTimestamp,
    ): WitResult<Unit, ErrorCode> =
        WitResult.Err(if (readOnlyMount) ErrorCode.ReadOnly else ErrorCode.Unsupported)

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
                val children = withContext(dispatcher) { backend.listChildren(nodeId) }
                for (child in children) {
                    emit(
                        DirectoryEntry(
                            if (child.isDirectory) DescriptorType.Directory else DescriptorType.RegularFile,
                            child.name,
                        ),
                    )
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

    override suspend fun createDirectoryAt(path: String): WitResult<Unit, ErrorCode> {
        if (!isDirectory) return WitResult.Err(ErrorCode.NotDirectory)
        if (readOnlyMount || !flags.mutateDirectory) return WitResult.Err(ErrorCode.ReadOnly)
        val resolved = when (val r = SandboxPath.resolve(segments, path)) {
            is WitResult.Ok -> r.value
            is WitResult.Err -> return r
        }
        if (resolved.isEmpty()) return WitResult.Err(ErrorCode.Exist)
        return withContext(dispatcher) {
            try {
                val parent = resolveParentDir(resolved) ?: return@withContext WitResult.Err(ErrorCode.NoEntry)
                val name = resolved.last()
                if (backend.listChildren(parent.id).any { it.name == name }) {
                    return@withContext WitResult.Err(ErrorCode.Exist)
                }
                backend.createDirectory(parent.id, name)
                WitResult.Ok(Unit)
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                WitResult.Err(WasiFsErrorMapper.map(t))
            }
        }
    }

    override suspend fun stat(): WitResult<DescriptorStat, ErrorCode> = withContext(dispatcher) {
        try {
            val node = backend.stat(nodeId) ?: return@withContext WitResult.Err(ErrorCode.NoEntry)
            WitResult.Ok(toStat(node))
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
                val node = resolveNode(resolved) ?: return@withContext WitResult.Err(ErrorCode.NoEntry)
                if (SandboxPath.hasTrailingSlash(path) && !node.isDirectory) {
                    return@withContext WitResult.Err(ErrorCode.NotDirectory)
                }
                WitResult.Ok(toStat(node))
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
    ): WitResult<Unit, ErrorCode> = when (val r = SandboxPath.resolve(segments, path)) {
        is WitResult.Err -> r
        is WitResult.Ok -> WitResult.Err(if (readOnlyMount) ErrorCode.ReadOnly else ErrorCode.Unsupported)
    }

    override suspend fun linkAt(
        oldPathFlags: PathFlags,
        oldPath: String,
        newDescriptor: Descriptor,
        newPath: String,
    ): WitResult<Unit, ErrorCode> =
        WitResult.Err(if (readOnlyMount) ErrorCode.ReadOnly else ErrorCode.Unsupported)

    override suspend fun openAt(
        pathFlags: PathFlags,
        path: String,
        openFlags: OpenFlags,
        flags: DescriptorFlags,
    ): WitResult<Descriptor, ErrorCode> {
        if (!isDirectory) return WitResult.Err(ErrorCode.NotDirectory)
        if (flags.mutateDirectory && !this.flags.mutateDirectory) return WitResult.Err(ErrorCode.ReadOnly)
        val wantWrite = flags.write || openFlags.create || openFlags.truncate || flags.mutateDirectory
        if (wantWrite && (readOnlyMount || !this.flags.mutateDirectory)) {
            return WitResult.Err(ErrorCode.ReadOnly)
        }
        val resolved = when (val r = SandboxPath.resolve(segments, path)) {
            is WitResult.Ok -> r.value
            is WitResult.Err -> return r
        }
        val openedHandle = AtomicReference<OpenedUriHandle?>(null)
        return try {
            withContext(dispatcher) {
                try {
                    if (resolved.isEmpty()) {
                        return@withContext if (openFlags.create || openFlags.truncate || flags.write) {
                            WitResult.Err(ErrorCode.IsDirectory)
                        } else {
                            WitResult.Ok(
                                DocumentTreeDescriptor(
                                    backend, resolved, backend.rootNode().id, true, readOnlyMount, flags, null, dispatcher,
                                ),
                            )
                        }
                    }
                    val parent = resolveParentDir(resolved) ?: return@withContext WitResult.Err(ErrorCode.NoEntry)
                    val name = resolved.last()
                    val existing = backend.listChildren(parent.id).firstOrNull { it.name == name }
                    if (existing != null && existing.isDirectory) {
                        if (openFlags.create || openFlags.truncate || flags.write) {
                            return@withContext WitResult.Err(ErrorCode.IsDirectory)
                        }
                        return@withContext WitResult.Ok(
                            DocumentTreeDescriptor(backend, resolved, existing.id, true, readOnlyMount, flags, null, dispatcher),
                        )
                    }
                    if (openFlags.directory || SandboxPath.hasTrailingSlash(path)) {
                        return@withContext WitResult.Err(
                            if (existing != null) ErrorCode.NotDirectory else ErrorCode.NoEntry,
                        )
                    }
                    val target = if (existing == null) {
                        if (!openFlags.create) return@withContext WitResult.Err(ErrorCode.NoEntry)
                        backend.createFile(parent.id, name)
                    } else {
                        if (openFlags.create && openFlags.exclusive) return@withContext WitResult.Err(ErrorCode.Exist)
                        existing
                    }
                    val opened = backend.openFile(target.id, write = flags.write || openFlags.truncate, truncate = openFlags.truncate)
                    openedHandle.set(opened)
                    ensureActive()
                    WitResult.Ok(
                        DocumentTreeDescriptor(backend, resolved, target.id, false, readOnlyMount, flags, opened, dispatcher),
                    )
                } catch (e: CancellationException) {
                    runCatching { openedHandle.getAndSet(null)?.let { it.markFailed(); it.close() } }
                    throw e
                } catch (t: Throwable) {
                    runCatching { openedHandle.getAndSet(null)?.let { it.markFailed(); it.close() } }
                    WitResult.Err(WasiFsErrorMapper.map(t))
                }
            }
        } catch (e: CancellationException) {
            runCatching { openedHandle.getAndSet(null)?.let { it.markFailed(); it.close() } }
            throw e
        }
    }

    override suspend fun readlinkAt(path: String): WitResult<String, ErrorCode> =
        when (val r = SandboxPath.resolve(segments, path)) {
            is WitResult.Err -> r
            is WitResult.Ok -> WitResult.Err(ErrorCode.Unsupported)
        }

    override suspend fun removeDirectoryAt(path: String): WitResult<Unit, ErrorCode> {
        if (!isDirectory) return WitResult.Err(ErrorCode.NotDirectory)
        if (readOnlyMount || !flags.mutateDirectory) return WitResult.Err(ErrorCode.ReadOnly)
        val resolved = when (val r = SandboxPath.resolve(segments, path)) {
            is WitResult.Ok -> r.value
            is WitResult.Err -> return r
        }
        if (resolved.isEmpty() || resolved == segments) return WitResult.Err(ErrorCode.NotPermitted)
        return withContext(dispatcher) {
            try {
                val target = resolveNode(resolved) ?: return@withContext WitResult.Err(ErrorCode.NoEntry)
                if (!target.isDirectory) return@withContext WitResult.Err(ErrorCode.NotDirectory)
                if (backend.listChildren(target.id).isNotEmpty()) return@withContext WitResult.Err(ErrorCode.NotEmpty)
                if (!backend.delete(target.id)) return@withContext WitResult.Err(ErrorCode.Io)
                WitResult.Ok(Unit)
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                WitResult.Err(WasiFsErrorMapper.map(t))
            }
        }
    }

    override suspend fun renameAt(
        oldPath: String,
        newDescriptor: Descriptor,
        newPath: String,
    ): WitResult<Unit, ErrorCode> {
        if (!isDirectory) return WitResult.Err(ErrorCode.NotDirectory)
        if (readOnlyMount || !flags.mutateDirectory) return WitResult.Err(ErrorCode.ReadOnly)
        val targetDir = newDescriptor as? DocumentTreeDescriptor ?: return WitResult.Err(ErrorCode.CrossDevice)
        if (targetDir.backend !== backend) return WitResult.Err(ErrorCode.CrossDevice)
        if (targetDir.readOnlyMount || !targetDir.flags.mutateDirectory) return WitResult.Err(ErrorCode.ReadOnly)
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
            try {
                val oldParent = resolveParentDir(oldResolved) ?: return@withContext WitResult.Err(ErrorCode.NoEntry)
                val newParent = resolveParentDir(newResolved) ?: return@withContext WitResult.Err(ErrorCode.NoEntry)
                val node = backend.listChildren(oldParent.id).firstOrNull { it.name == oldResolved.last() }
                    ?: return@withContext WitResult.Err(ErrorCode.NoEntry)
                if (!backend.rename(oldParent.id, node.id, newParent.id, newResolved.last())) {
                    return@withContext WitResult.Err(ErrorCode.Unsupported)
                }
                WitResult.Ok(Unit)
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                WitResult.Err(WasiFsErrorMapper.map(t))
            }
        }
    }

    override suspend fun symlinkAt(oldPath: String, newPath: String): WitResult<Unit, ErrorCode> =
        if (oldPath.startsWith("/") || oldPath.contains("\\")) WitResult.Err(ErrorCode.NotPermitted)
        else WitResult.Err(if (readOnlyMount) ErrorCode.ReadOnly else ErrorCode.Unsupported)

    override suspend fun unlinkFileAt(path: String): WitResult<Unit, ErrorCode> {
        if (!isDirectory) return WitResult.Err(ErrorCode.NotDirectory)
        if (readOnlyMount || !flags.mutateDirectory) return WitResult.Err(ErrorCode.ReadOnly)
        val resolved = when (val r = SandboxPath.resolve(segments, path)) {
            is WitResult.Ok -> r.value
            is WitResult.Err -> return r
        }
        if (resolved.isEmpty() || resolved == segments) return WitResult.Err(ErrorCode.NotPermitted)
        return withContext(dispatcher) {
            try {
                val target = resolveNode(resolved) ?: return@withContext WitResult.Err(ErrorCode.NoEntry)
                if (target.isDirectory) return@withContext WitResult.Err(ErrorCode.IsDirectory)
                if (SandboxPath.hasTrailingSlash(path)) return@withContext WitResult.Err(ErrorCode.NotDirectory)
                if (!backend.delete(target.id)) return@withContext WitResult.Err(ErrorCode.Io)
                WitResult.Ok(Unit)
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                WitResult.Err(WasiFsErrorMapper.map(t))
            }
        }
    }

    override suspend fun isSameObject(other: Descriptor): Boolean {
        val o = other as? DocumentTreeDescriptor ?: return false
        return backend === o.backend && nodeId == o.nodeId
    }

    override suspend fun metadataHash(): WitResult<MetadataHashValue, ErrorCode> = withContext(dispatcher) {
        try {
            val st = backend.stat(nodeId)
            WitResult.Ok(SandboxPath.metadataHash("doc:$nodeId", st?.size ?: 0L, st?.lastModifiedMillis ?: 0L))
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            WitResult.Err(WasiFsErrorMapper.map(t))
        }
    }

    override suspend fun metadataHashAt(pathFlags: PathFlags, path: String): WitResult<MetadataHashValue, ErrorCode> {
        val resolved = when (val r = SandboxPath.resolve(segments, path)) {
            is WitResult.Ok -> r.value
            is WitResult.Err -> return r
        }
        return withContext(dispatcher) {
            try {
                val target = resolveNode(resolved) ?: return@withContext WitResult.Err(ErrorCode.NoEntry)
                WitResult.Ok(SandboxPath.metadataHash("doc:${target.id}", target.size, target.lastModifiedMillis))
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                WitResult.Err(WasiFsErrorMapper.map(t))
            }
        }
    }

    override fun close() {
        DescriptorStreamHelpers.closeQuietly(handle)
    }

    private fun resolveParentDir(resolved: List<String>): DocNode? {
        val parentNode = resolveNode(resolved.dropLast(1)) ?: return null
        if (!parentNode.isDirectory) throw java.nio.file.NotDirectoryException(parentNode.name)
        return parentNode
    }

    private fun resolveNode(resolved: List<String>): DocNode? {
        var current = backend.rootNode()
        for (seg in resolved) {
            if (!current.isDirectory) throw java.nio.file.NotDirectoryException(current.name)
            current = backend.listChildren(current.id).firstOrNull { it.name == seg } ?: return null
        }
        return current
    }

    private fun toStat(node: DocNode): DescriptorStat {
        val ts = if (node.lastModifiedMillis > 0L) SandboxPath.instantMillis(node.lastModifiedMillis) else null
        return DescriptorStat(
            type = if (node.isDirectory) DescriptorType.Directory else DescriptorType.RegularFile,
            linkCount = 1uL,
            size = node.size.coerceAtLeast(0L).toULong(),
            dataAccessTimestamp = ts,
            dataModificationTimestamp = ts,
            statusChangeTimestamp = ts,
        )
    }

    companion object {
        fun createRoot(
            backend: DocumentTreeBackend,
            readOnly: Boolean,
            dispatcher: CoroutineDispatcher = Dispatchers.IO,
        ): Descriptor {
            val rootId = runCatching { backend.rootNode().id }.getOrDefault("")
            val flags = if (readOnly) DescriptorFlags.READ else (DescriptorFlags.READ or DescriptorFlags.MUTATE_DIRECTORY)
            return DocumentTreeDescriptor(
                backend = backend,
                segments = emptyList(),
                nodeId = rootId,
                isDirectory = true,
                readOnlyMount = readOnly,
                flags = flags,
                handle = null,
                dispatcher = dispatcher,
            )
        }
    }
}

class AndroidDocumentTreeBackend(
    context: Context,
    private val treeUri: Uri,
) : DocumentTreeBackend {
    private val resolver = context.contentResolver

    private fun rootDocumentUri(): Uri {
        val treeDocId = DocumentsContract.getTreeDocumentId(treeUri)
        return DocumentsContract.buildDocumentUriUsingTree(treeUri, treeDocId)
    }

    override fun rootNode(): DocNode = DocNode(
        id = rootDocumentUri().toString(),
        name = "tree",
        isDirectory = true,
        size = 0L,
        lastModifiedMillis = 0L,
    )

    override fun listChildren(dirId: String): List<DocNode> {
        val dirUri = Uri.parse(dirId)
        val docId = DocumentsContract.getDocumentId(dirUri)
        val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, docId)
        val projection = arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_MIME_TYPE,
            DocumentsContract.Document.COLUMN_SIZE,
            DocumentsContract.Document.COLUMN_LAST_MODIFIED,
        )
        val out = mutableListOf<DocNode>()
        val cursor = resolver.query(childrenUri, projection, null, null, null)
            ?: throw SecurityException("Permission denied querying $childrenUri")
        cursor.use { c ->
            val idIdx = c.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_DOCUMENT_ID)
            val nameIdx = c.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
            val mimeIdx = c.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_MIME_TYPE)
            val sizeIdx = c.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_SIZE)
            val modIdx = c.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_LAST_MODIFIED)
            while (c.moveToNext()) {
                val childDocId = c.getString(idIdx)
                val childUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, childDocId)
                val mime = c.getString(mimeIdx)
                out.add(
                    DocNode(
                        id = childUri.toString(),
                        name = c.getString(nameIdx) ?: childDocId,
                        isDirectory = mime == DocumentsContract.Document.MIME_TYPE_DIR,
                        size = if (c.isNull(sizeIdx)) 0L else c.getLong(sizeIdx),
                        lastModifiedMillis = if (c.isNull(modIdx)) 0L else c.getLong(modIdx),
                    ),
                )
            }
        }
        return out
    }

    override fun stat(nodeId: String): DocNode? {
        val uri = Uri.parse(nodeId)
        val projection = arrayOf(
            DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_MIME_TYPE,
            DocumentsContract.Document.COLUMN_SIZE,
            DocumentsContract.Document.COLUMN_LAST_MODIFIED,
        )
        val cursor = resolver.query(uri, projection, null, null, null) ?: return null
        cursor.use { c ->
            if (!c.moveToFirst()) return null
            val name = c.getString(0) ?: ""
            val mime = c.getString(1)
            val size = if (c.isNull(2)) 0L else c.getLong(2)
            val mod = if (c.isNull(3)) 0L else c.getLong(3)
            return DocNode(
                id = nodeId,
                name = name,
                isDirectory = mime == DocumentsContract.Document.MIME_TYPE_DIR,
                size = size,
                lastModifiedMillis = mod,
            )
        }
    }

    override fun createDirectory(parentDirId: String, name: String): DocNode {
        val created = DocumentsContract.createDocument(
            resolver,
            Uri.parse(parentDirId),
            DocumentsContract.Document.MIME_TYPE_DIR,
            name,
        ) ?: throw SecurityException("Failed to create directory '$name'")
        return DocNode(created.toString(), name, isDirectory = true, size = 0L, lastModifiedMillis = System.currentTimeMillis())
    }

    override fun createFile(parentDirId: String, name: String): DocNode {
        val created = DocumentsContract.createDocument(
            resolver,
            Uri.parse(parentDirId),
            "application/octet-stream",
            name,
        ) ?: throw SecurityException("Failed to create file '$name'")
        return DocNode(created.toString(), name, isDirectory = false, size = 0L, lastModifiedMillis = System.currentTimeMillis())
    }

    override fun openFile(nodeId: String, write: Boolean, truncate: Boolean): OpenedUriHandle =
        openAndroidParcelFd(resolver, Uri.parse(nodeId), write = write, truncate = truncate)

    override fun delete(nodeId: String): Boolean =
        DocumentsContract.deleteDocument(resolver, Uri.parse(nodeId))

    override fun rename(parentDirId: String, nodeId: String, newParentDirId: String, newName: String): Boolean {
        val nodeUri = Uri.parse(nodeId)
        val movedUri = if (parentDirId != newParentDirId) {
            DocumentsContract.moveDocument(resolver, nodeUri, Uri.parse(parentDirId), Uri.parse(newParentDirId))
                ?: return false
        } else {
            nodeUri
        }
        return DocumentsContract.renameDocument(resolver, movedUri, newName) != null
    }
}
