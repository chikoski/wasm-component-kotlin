package com.example.wasm2kt.wasifs.fs

import android.content.ContentResolver
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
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
import java.io.Closeable
import java.io.FileInputStream
import java.io.FileNotFoundException
import java.io.FileOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.channels.ClosedChannelException
import java.nio.channels.FileChannel

data class UriMountEntry(
    val name: String,
    val uriString: String,
    val writable: Boolean = false,
)

data class UriStatInfo(
    val size: Long,
    val lastModifiedMillis: Long = 0L,
)

private class UriHandleLifecycle(
    private val onCommit: (() -> Unit)?,
    private val onAbort: (() -> Unit)?,
) {
    @Volatile
    private var failed = false

    fun markFailed() {
        failed = true
    }

    fun commit() {
        if (!failed) {
            onCommit?.invoke()
        }
    }

    fun finishOnClose() {
        if (failed) {
            runCatching { onAbort?.invoke() }
        } else {
            runCatching { onCommit?.invoke() }
        }
    }
}

sealed interface OpenedUriHandle : Closeable {
    fun commit()
    fun markFailed()

    class SeekableChannel(
        val readChannel: FileChannel,
        val writeChannel: FileChannel?,
        private val owner: Closeable,
        onCommit: (() -> Unit)? = null,
        onAbort: (() -> Unit)? = null,
    ) : OpenedUriHandle {
        val writable: Boolean get() = writeChannel != null
        private val lifecycle = UriHandleLifecycle(onCommit, onAbort)

        override fun commit() = lifecycle.commit()
        override fun markFailed() = lifecycle.markFailed()

        override fun close() {
            DescriptorStreamHelpers.closeQuietly(owner)
            lifecycle.finishOnClose()
        }
    }

    class SequentialPipe(
        val input: InputStream?,
        val output: OutputStream?,
        private val owner: Closeable,
        onCommit: (() -> Unit)? = null,
        onAbort: (() -> Unit)? = null,
    ) : OpenedUriHandle {
        private val lifecycle = UriHandleLifecycle(onCommit, onAbort)

        override fun commit() = lifecycle.commit()
        override fun markFailed() = lifecycle.markFailed()

        override fun close() {
            DescriptorStreamHelpers.closeQuietly(input)
            DescriptorStreamHelpers.closeQuietly(output)
            DescriptorStreamHelpers.closeQuietly(owner)
            lifecycle.finishOnClose()
        }
    }
}

interface UriContentBackend {
    fun listEntries(): List<UriMountEntry>
    fun probeEntryAccess(entry: UriMountEntry, write: Boolean)
    fun statEntry(entry: UriMountEntry): UriStatInfo
    fun openEntry(entry: UriMountEntry, write: Boolean, truncate: Boolean): OpenedUriHandle
}

/**
 * Virtual directory [Descriptor] exposing selected Photo Picker, SAF OpenDocument/CreateDocument,
 * or FileProvider shared URIs as WASI entries.
 */
class UriCollectionDescriptor private constructor(
    private val backend: UriContentBackend,
    private val readOnlyMount: Boolean,
    private val entry: UriMountEntry?,
    private val handle: OpenedUriHandle?,
    private val flags: DescriptorFlags,
    private val dispatcher: CoroutineDispatcher,
) : Descriptor {

    private val isDirectory: Boolean get() = entry == null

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
                        nonSeekablePolicy = NonSeekableReadPolicy.REJECT_NON_ZERO,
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

    override fun appendViaStream(data: Flow<ByteArray>): Deferred<WitResult<Unit, ErrorCode>> {
        return DescriptorStreamHelpers.launchWrite(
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
    }

    override suspend fun advise(offset: Filesize, length: Filesize, advice: Advice): WitResult<Unit, ErrorCode> =
        if (isDirectory || handle == null) WitResult.Err(ErrorCode.BadDescriptor) else WitResult.Ok(Unit)

    override suspend fun syncData(): WitResult<Unit, ErrorCode> = withContext(dispatcher) {
        try {
            when (val h = handle) {
                is OpenedUriHandle.SeekableChannel -> {
                    val ch = h.writeChannel
                    if (ch != null && flags.write && !readOnlyMount && ch.isOpen) {
                        ch.force(false)
                    }
                    h.commit()
                }
                is OpenedUriHandle.SequentialPipe -> {
                    h.output?.flush()
                    h.commit()
                }
                null -> Unit
            }
            WitResult.Ok(Unit)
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
        val ch = (handle as? OpenedUriHandle.SeekableChannel)?.writeChannel
            ?: return WitResult.Err(ErrorCode.InvalidSeek)
        val newSize = size.toLong()
        if (newSize < 0L) return WitResult.Err(ErrorCode.Invalid)
        return withContext(dispatcher) {
            try {
                synchronized(ch) {
                    val current = ch.size()
                    if (newSize < current) {
                        ch.truncate(newSize)
                    } else if (newSize > current) {
                        ch.write(ByteBuffer.allocate(1), newSize - 1)
                    }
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
    }

    override suspend fun setTimes(
        dataAccessTimestamp: NewTimestamp,
        dataModificationTimestamp: NewTimestamp,
    ): WitResult<Unit, ErrorCode> =
        if (readOnlyMount) WitResult.Err(ErrorCode.ReadOnly) else WitResult.Err(ErrorCode.Unsupported)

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
                    val list = backend.listEntries()
                    list.firstOrNull()?.let { backend.probeEntryAccess(it, write = false) }
                    list
                }
                for (item in entries) {
                    emit(DirectoryEntry(DescriptorType.RegularFile, item.name))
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
        return when (val r = SandboxPath.resolve(emptyList(), path)) {
            is WitResult.Err -> r
            is WitResult.Ok -> WitResult.Err(if (readOnlyMount) ErrorCode.ReadOnly else ErrorCode.Unsupported)
        }
    }

    override suspend fun stat(): WitResult<DescriptorStat, ErrorCode> = withContext(dispatcher) {
        try {
            val target = entry
            if (target == null) {
                val entries = backend.listEntries()
                entries.firstOrNull()?.let { backend.probeEntryAccess(it, write = false) }
                WitResult.Ok(
                    DescriptorStat(
                        type = DescriptorType.Directory,
                        linkCount = 1uL,
                        size = 0uL,
                        dataAccessTimestamp = null,
                        dataModificationTimestamp = null,
                        statusChangeTimestamp = null,
                    ),
                )
            } else {
                val info = backend.statEntry(target)
                val ts = if (info.lastModifiedMillis > 0L) SandboxPath.instantMillis(info.lastModifiedMillis) else null
                WitResult.Ok(
                    DescriptorStat(
                        type = DescriptorType.RegularFile,
                        linkCount = 1uL,
                        size = info.size.coerceAtLeast(0L).toULong(),
                        dataAccessTimestamp = ts,
                        dataModificationTimestamp = ts,
                        statusChangeTimestamp = ts,
                    ),
                )
            }
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            WitResult.Err(WasiFsErrorMapper.map(t))
        }
    }

    override suspend fun statAt(pathFlags: PathFlags, path: String): WitResult<DescriptorStat, ErrorCode> {
        if (!isDirectory) return WitResult.Err(ErrorCode.NotDirectory)
        val resolved = when (val r = SandboxPath.resolve(emptyList(), path)) {
            is WitResult.Ok -> r.value
            is WitResult.Err -> return r
        }
        if (resolved.isEmpty()) return stat()
        if (resolved.size > 1) return WitResult.Err(ErrorCode.NoEntry)
        return withContext(dispatcher) {
            try {
                val target = backend.listEntries().firstOrNull { it.name == resolved[0] }
                    ?: return@withContext WitResult.Err(ErrorCode.NoEntry)
                if (SandboxPath.hasTrailingSlash(path)) return@withContext WitResult.Err(ErrorCode.NotDirectory)
                val info = backend.statEntry(target)
                val ts = if (info.lastModifiedMillis > 0L) SandboxPath.instantMillis(info.lastModifiedMillis) else null
                WitResult.Ok(
                    DescriptorStat(
                        type = DescriptorType.RegularFile,
                        linkCount = 1uL,
                        size = info.size.coerceAtLeast(0L).toULong(),
                        dataAccessTimestamp = ts,
                        dataModificationTimestamp = ts,
                        statusChangeTimestamp = ts,
                    ),
                )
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
    ): WitResult<Unit, ErrorCode> = when (val r = SandboxPath.resolve(emptyList(), path)) {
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
        if (flags.mutateDirectory && !this.flags.mutateDirectory) {
            return WitResult.Err(ErrorCode.ReadOnly)
        }
        val wantWrite = flags.write || openFlags.truncate || openFlags.create
        if ((wantWrite || flags.mutateDirectory) && readOnlyMount) {
            return WitResult.Err(ErrorCode.ReadOnly)
        }
        val resolved = when (val r = SandboxPath.resolve(emptyList(), path)) {
            is WitResult.Ok -> r.value
            is WitResult.Err -> return r
        }
        if (resolved.isEmpty()) {
            return if (wantWrite) {
                WitResult.Err(ErrorCode.IsDirectory)
            } else {
                WitResult.Ok(UriCollectionDescriptor(backend, readOnlyMount, null, null, flags, dispatcher))
            }
        }
        if (resolved.size > 1) return WitResult.Err(ErrorCode.NoEntry)
        val openedHandle = AtomicReference<OpenedUriHandle?>(null)
        return try {
            withContext(dispatcher) {
                try {
                    val target = backend.listEntries().firstOrNull { it.name == resolved[0] }
                        ?: return@withContext WitResult.Err(if (openFlags.create) ErrorCode.Unsupported else ErrorCode.NoEntry)
                    if (openFlags.directory || SandboxPath.hasTrailingSlash(path)) {
                        return@withContext WitResult.Err(ErrorCode.NotDirectory)
                    }
                    if (openFlags.create && openFlags.exclusive) {
                        return@withContext WitResult.Err(ErrorCode.Exist)
                    }
                    val opened = backend.openEntry(target, write = wantWrite, truncate = openFlags.truncate)
                    openedHandle.set(opened)
                    ensureActive()
                    WitResult.Ok(UriCollectionDescriptor(backend, readOnlyMount, target, opened, flags, dispatcher))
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
        when (val r = SandboxPath.resolve(emptyList(), path)) {
            is WitResult.Err -> r
            is WitResult.Ok -> WitResult.Err(ErrorCode.Unsupported)
        }

    override suspend fun removeDirectoryAt(path: String): WitResult<Unit, ErrorCode> =
        when (val r = SandboxPath.resolve(emptyList(), path)) {
            is WitResult.Err -> r
            is WitResult.Ok -> WitResult.Err(if (readOnlyMount) ErrorCode.ReadOnly else ErrorCode.Unsupported)
        }

    override suspend fun renameAt(
        oldPath: String,
        newDescriptor: Descriptor,
        newPath: String,
    ): WitResult<Unit, ErrorCode> =
        when (val r = SandboxPath.resolve(emptyList(), oldPath)) {
            is WitResult.Err -> r
            is WitResult.Ok -> WitResult.Err(if (readOnlyMount) ErrorCode.ReadOnly else ErrorCode.Unsupported)
        }

    override suspend fun symlinkAt(oldPath: String, newPath: String): WitResult<Unit, ErrorCode> =
        if (oldPath.startsWith("/") || oldPath.contains("\\")) WitResult.Err(ErrorCode.NotPermitted)
        else WitResult.Err(if (readOnlyMount) ErrorCode.ReadOnly else ErrorCode.Unsupported)

    override suspend fun unlinkFileAt(path: String): WitResult<Unit, ErrorCode> =
        when (val r = SandboxPath.resolve(emptyList(), path)) {
            is WitResult.Err -> r
            is WitResult.Ok -> WitResult.Err(if (readOnlyMount) ErrorCode.ReadOnly else ErrorCode.Unsupported)
        }

    override suspend fun isSameObject(other: Descriptor): Boolean {
        val o = other as? UriCollectionDescriptor ?: return false
        return backend === o.backend && entry?.uriString == o.entry?.uriString
    }

    override suspend fun metadataHash(): WitResult<MetadataHashValue, ErrorCode> {
        val target = entry ?: return WitResult.Ok(SandboxPath.metadataHash("uri-root", 0L, 0L))
        return withContext(dispatcher) {
            try {
                val st = backend.statEntry(target)
                WitResult.Ok(SandboxPath.metadataHash(target.uriString, st.size, st.lastModifiedMillis))
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                WitResult.Err(WasiFsErrorMapper.map(t))
            }
        }
    }

    override suspend fun metadataHashAt(pathFlags: PathFlags, path: String): WitResult<MetadataHashValue, ErrorCode> {
        val resolved = when (val r = SandboxPath.resolve(emptyList(), path)) {
            is WitResult.Ok -> r.value
            is WitResult.Err -> return r
        }
        if (resolved.isEmpty()) return metadataHash()
        if (resolved.size > 1) return WitResult.Err(ErrorCode.NoEntry)
        return withContext(dispatcher) {
            try {
                val target = backend.listEntries().firstOrNull { it.name == resolved[0] }
                    ?: return@withContext WitResult.Err(ErrorCode.NoEntry)
                val st = backend.statEntry(target)
                WitResult.Ok(SandboxPath.metadataHash(target.uriString, st.size, st.lastModifiedMillis))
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

    companion object {
        fun createRoot(
            backend: UriContentBackend,
            readOnly: Boolean,
            dispatcher: CoroutineDispatcher = Dispatchers.IO,
        ): Descriptor {
            val flags = if (readOnly) {
                DescriptorFlags.READ
            } else {
                DescriptorFlags.READ or DescriptorFlags.MUTATE_DIRECTORY
            }
            return UriCollectionDescriptor(
                backend = backend,
                readOnlyMount = readOnly,
                entry = null,
                handle = null,
                flags = flags,
                dispatcher = dispatcher,
            )
        }
    }
}

class AndroidUriContentBackend(
    private val contentResolver: ContentResolver,
    private val entriesProvider: () -> List<UriMountEntry>,
) : UriContentBackend {
    override fun listEntries(): List<UriMountEntry> = entriesProvider()

    override fun probeEntryAccess(entry: UriMountEntry, write: Boolean) {
        if (write && !entry.writable) {
            throw SecurityException("URI '${entry.name}' does not hold write permission")
        }
        val uri = Uri.parse(entry.uriString)
        val mode = if (write) "rw" else "r"
        val pfd = contentResolver.openFileDescriptor(uri, mode)
            ?: throw FileNotFoundException("Null ParcelFileDescriptor for $uri")
        pfd.close()
    }

    override fun statEntry(entry: UriMountEntry): UriStatInfo {
        val uri = Uri.parse(entry.uriString)
        val pfd = contentResolver.openFileDescriptor(uri, "r")
            ?: throw FileNotFoundException("Null ParcelFileDescriptor for $uri")
        return pfd.use {
            UriStatInfo(size = it.statSize.coerceAtLeast(0L))
        }
    }

    override fun openEntry(entry: UriMountEntry, write: Boolean, truncate: Boolean): OpenedUriHandle {
        if (write && !entry.writable) {
            throw SecurityException("URI '${entry.name}' does not hold write permission")
        }
        val uri = Uri.parse(entry.uriString)
        return openAndroidParcelFd(
            contentResolver = contentResolver,
            uri = uri,
            write = write,
            truncate = truncate,
        )
    }
}

internal fun openAndroidParcelFd(
    contentResolver: ContentResolver,
    uri: Uri,
    write: Boolean,
    truncate: Boolean,
    onCommit: (() -> Unit)? = null,
    onAbort: (() -> Unit)? = null,
): OpenedUriHandle {
    val pfd: ParcelFileDescriptor = (if (write && truncate) {
        try {
            contentResolver.openFileDescriptor(uri, "rwt")
        } catch (_: Exception) {
            contentResolver.openFileDescriptor(uri, "rw")
        }
    } else if (write) {
        contentResolver.openFileDescriptor(uri, "rw")
    } else {
        contentResolver.openFileDescriptor(uri, "r")
    }) ?: throw FileNotFoundException("Null ParcelFileDescriptor for $uri")

    val seekable = isFdSeekable(pfd)
    if (!seekable) {
        val input = if (!write) ParcelFileDescriptor.AutoCloseInputStream(pfd) else null
        val output = if (write) ParcelFileDescriptor.AutoCloseOutputStream(pfd) else null
        return OpenedUriHandle.SequentialPipe(
            input = input,
            output = output,
            owner = pfd,
            onCommit = onCommit,
            onAbort = onAbort,
        )
    }

    return if (write) {
        val fis = FileInputStream(pfd.fileDescriptor)
        val fos = FileOutputStream(pfd.fileDescriptor)
        val writeChannel = fos.channel
        val owner = Closeable {
            DescriptorStreamHelpers.closeQuietly(fos)
            DescriptorStreamHelpers.closeQuietly(fis)
            DescriptorStreamHelpers.closeQuietly(pfd)
        }
        if (truncate) {
            try {
                writeChannel.truncate(0L)
            } catch (t: Throwable) {
                DescriptorStreamHelpers.closeQuietly(owner)
                runCatching { onAbort?.invoke() }
                throw t
            }
        }
        OpenedUriHandle.SeekableChannel(
            readChannel = fis.channel,
            writeChannel = writeChannel,
            owner = owner,
            onCommit = onCommit,
            onAbort = onAbort,
        )
    } else {
        val fis = FileInputStream(pfd.fileDescriptor)
        OpenedUriHandle.SeekableChannel(
            readChannel = fis.channel,
            writeChannel = null,
            owner = Closeable {
                DescriptorStreamHelpers.closeQuietly(fis)
                DescriptorStreamHelpers.closeQuietly(pfd)
            },
            onCommit = onCommit,
            onAbort = onAbort,
        )
    }
}

private fun isFdSeekable(pfd: ParcelFileDescriptor): Boolean {
    return try {
        Os.lseek(pfd.fileDescriptor, 0L, OsConstants.SEEK_CUR)
        true
    } catch (e: ErrnoException) {
        e.errno != OsConstants.ESPIPE
    } catch (_: Throwable) {
        true
    }
}
