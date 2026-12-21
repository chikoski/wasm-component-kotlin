package com.example.wasm2kt.wasifs.fs

import android.content.ContentResolver
import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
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
import java.io.FileNotFoundException
import java.nio.ByteBuffer
import java.nio.channels.ClosedChannelException

enum class MediaCollectionKind {
    IMAGES,
    VIDEO,
    AUDIO,
    DOWNLOADS,
}

data class MediaCollectionItem(
    val id: Long,
    val displayName: String,
    val uriString: String,
    val size: Long,
    val dateModifiedMillis: Long,
)

interface MediaStoreBackend {
    fun ensureAccess(write: Boolean)
    fun listItems(): List<MediaCollectionItem>
    fun openRead(item: MediaCollectionItem): OpenedUriHandle
    fun createPending(displayName: String): Pair<MediaCollectionItem, OpenedUriHandle>
    fun deleteItem(item: MediaCollectionItem): Boolean
}

/**
 * Virtual directory [Descriptor] exposing a MediaStore collection (`Images`, `Video`, `Audio`,
 * or `Downloads`), including `IS_PENDING` staged creation on Android 10+ and permission denial mapping.
 */
class MediaStoreCollectionDescriptor private constructor(
    private val backend: MediaStoreBackend,
    private val readOnlyMount: Boolean,
    private val item: MediaCollectionItem?,
    private val handle: OpenedUriHandle?,
    private val flags: DescriptorFlags,
    private val dispatcher: CoroutineDispatcher,
) : Descriptor {

    private val isDirectory: Boolean get() = item == null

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
                    startPos < 0L -> {
                        handle.markFailed()
                        ErrorCode.Overflow
                    }
                    handle is OpenedUriHandle.SequentialPipe && startPos > 0L -> {
                        handle.markFailed()
                        ErrorCode.InvalidSeek
                    }
                    else -> null
                }
            },
        ) {
            val h = handle!!
            try {
                when (h) {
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
            } catch (t: Throwable) {
                h.markFailed()
                throw t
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
            val h = handle!!
            try {
                when (h) {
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
            } catch (t: Throwable) {
                h.markFailed()
                throw t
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

    override suspend fun setSize(size: Filesize): WitResult<Unit, ErrorCode> =
        WitResult.Err(if (isDirectory) ErrorCode.IsDirectory else if (readOnlyMount) ErrorCode.ReadOnly else ErrorCode.Unsupported)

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
                val items = withContext(dispatcher) {
                    backend.ensureAccess(write = false)
                    backend.listItems()
                }
                for (entry in items) {
                    emit(DirectoryEntry(DescriptorType.RegularFile, entry.displayName))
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
        when (val r = SandboxPath.resolve(emptyList(), path)) {
            is WitResult.Err -> r
            is WitResult.Ok -> withContext(dispatcher) {
                try {
                    backend.ensureAccess(write = true)
                    WitResult.Err(if (readOnlyMount) ErrorCode.ReadOnly else ErrorCode.Unsupported)
                } catch (e: CancellationException) {
                    throw e
                } catch (t: Throwable) {
                    WitResult.Err(WasiFsErrorMapper.map(t))
                }
            }
        }

    override suspend fun stat(): WitResult<DescriptorStat, ErrorCode> = withContext(dispatcher) {
        try {
            backend.ensureAccess(write = false)
            val current = item
            if (current == null) {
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
                val ts = SandboxPath.instantMillis(current.dateModifiedMillis)
                WitResult.Ok(
                    DescriptorStat(
                        type = DescriptorType.RegularFile,
                        linkCount = 1uL,
                        size = current.size.coerceAtLeast(0L).toULong(),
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
                backend.ensureAccess(write = false)
                val target = backend.listItems().firstOrNull { it.displayName == resolved[0] }
                    ?: return@withContext WitResult.Err(ErrorCode.NoEntry)
                if (SandboxPath.hasTrailingSlash(path)) return@withContext WitResult.Err(ErrorCode.NotDirectory)
                val ts = SandboxPath.instantMillis(target.dateModifiedMillis)
                WitResult.Ok(
                    DescriptorStat(
                        type = DescriptorType.RegularFile,
                        linkCount = 1uL,
                        size = target.size.coerceAtLeast(0L).toULong(),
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
        val wantWrite = flags.write || openFlags.create || openFlags.truncate || flags.mutateDirectory
        if (wantWrite && (readOnlyMount || !this.flags.mutateDirectory)) {
            return WitResult.Err(ErrorCode.ReadOnly)
        }
        val resolved = when (val r = SandboxPath.resolve(emptyList(), path)) {
            is WitResult.Ok -> r.value
            is WitResult.Err -> return r
        }
        val openedHandle = AtomicReference<OpenedUriHandle?>(null)
        return try {
            withContext(dispatcher) {
                try {
                    backend.ensureAccess(write = wantWrite)
                    if (resolved.isEmpty()) {
                        return@withContext if (wantWrite) {
                            WitResult.Err(ErrorCode.IsDirectory)
                        } else {
                            WitResult.Ok(MediaStoreCollectionDescriptor(backend, readOnlyMount, null, null, flags, dispatcher))
                        }
                    }
                    if (resolved.size > 1) return@withContext WitResult.Err(ErrorCode.NoEntry)
                    if (openFlags.directory || SandboxPath.hasTrailingSlash(path)) {
                        return@withContext WitResult.Err(ErrorCode.NotDirectory)
                    }
                    val name = resolved[0]
                    val existing = backend.listItems().firstOrNull { it.displayName == name }
                    if (openFlags.create) {
                        if (existing != null && openFlags.exclusive) return@withContext WitResult.Err(ErrorCode.Exist)
                        if (existing != null && !openFlags.truncate) return@withContext WitResult.Err(ErrorCode.Unsupported)
                        val (createdItem, opened) = backend.createPending(name)
                        openedHandle.set(opened)
                        ensureActive()
                        if (existing != null) {
                            val deleted = try {
                                backend.deleteItem(existing)
                            } catch (t: Throwable) {
                                runCatching { openedHandle.getAndSet(null)?.let { it.markFailed(); it.close() } }
                                throw t
                            }
                            if (!deleted) {
                                runCatching { openedHandle.getAndSet(null)?.let { it.markFailed(); it.close() } }
                                return@withContext WitResult.Err(ErrorCode.Access)
                            }
                        }
                        ensureActive()
                        return@withContext WitResult.Ok(
                            MediaStoreCollectionDescriptor(backend, readOnlyMount, createdItem, opened, flags, dispatcher),
                        )
                    }
                    val target = existing ?: return@withContext WitResult.Err(ErrorCode.NoEntry)
                    if (wantWrite) return@withContext WitResult.Err(ErrorCode.Unsupported)
                    val opened = backend.openRead(target)
                    openedHandle.set(opened)
                    ensureActive()
                    WitResult.Ok(
                        MediaStoreCollectionDescriptor(backend, readOnlyMount, target, opened, flags, dispatcher),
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

    override suspend fun unlinkFileAt(path: String): WitResult<Unit, ErrorCode> {
        if (!isDirectory) return WitResult.Err(ErrorCode.NotDirectory)
        if (readOnlyMount || !flags.mutateDirectory) return WitResult.Err(ErrorCode.ReadOnly)
        val resolved = when (val r = SandboxPath.resolve(emptyList(), path)) {
            is WitResult.Ok -> r.value
            is WitResult.Err -> return r
        }
        if (resolved.isEmpty()) return WitResult.Err(ErrorCode.NotPermitted)
        if (resolved.size > 1) return WitResult.Err(ErrorCode.NoEntry)
        return withContext(dispatcher) {
            try {
                backend.ensureAccess(write = true)
                val target = backend.listItems().firstOrNull { it.displayName == resolved[0] }
                    ?: return@withContext WitResult.Err(ErrorCode.NoEntry)
                if (!backend.deleteItem(target)) return@withContext WitResult.Err(ErrorCode.NotPermitted)
                WitResult.Ok(Unit)
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                WitResult.Err(WasiFsErrorMapper.map(t))
            }
        }
    }

    override suspend fun isSameObject(other: Descriptor): Boolean {
        val o = other as? MediaStoreCollectionDescriptor ?: return false
        return backend === o.backend && item?.id == o.item?.id
    }

    override suspend fun metadataHash(): WitResult<MetadataHashValue, ErrorCode> {
        val cur = item ?: return WitResult.Ok(SandboxPath.metadataHash("mediastore-root", 0L, 0L))
        return WitResult.Ok(SandboxPath.metadataHash(cur.uriString, cur.size, cur.dateModifiedMillis))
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
                backend.ensureAccess(write = false)
                val target = backend.listItems().firstOrNull { it.displayName == resolved[0] }
                    ?: return@withContext WitResult.Err(ErrorCode.NoEntry)
                WitResult.Ok(SandboxPath.metadataHash(target.uriString, target.size, target.dateModifiedMillis))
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
            backend: MediaStoreBackend,
            readOnly: Boolean,
            dispatcher: CoroutineDispatcher = Dispatchers.IO,
        ): Descriptor {
            val flags = if (readOnly) DescriptorFlags.READ else (DescriptorFlags.READ or DescriptorFlags.MUTATE_DIRECTORY)
            return MediaStoreCollectionDescriptor(
                backend = backend,
                readOnlyMount = readOnly,
                item = null,
                handle = null,
                flags = flags,
                dispatcher = dispatcher,
            )
        }
    }
}

class AndroidMediaStoreBackend(
    private val context: Context,
    private val collection: MediaCollectionKind,
    private val hasReadPermission: () -> Boolean,
) : MediaStoreBackend {
    private val resolver: ContentResolver = context.contentResolver

    private fun collectionUri(): Uri = when (collection) {
        MediaCollectionKind.IMAGES -> MediaStore.Images.Media.EXTERNAL_CONTENT_URI
        MediaCollectionKind.VIDEO -> MediaStore.Video.Media.EXTERNAL_CONTENT_URI
        MediaCollectionKind.AUDIO -> MediaStore.Audio.Media.EXTERNAL_CONTENT_URI
        MediaCollectionKind.DOWNLOADS -> if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            MediaStore.Downloads.EXTERNAL_CONTENT_URI
        } else {
            MediaStore.Files.getContentUri("external")
        }
    }

    override fun ensureAccess(write: Boolean) {
        if (!write && !hasReadPermission()) {
            throw java.nio.file.AccessDeniedException("Missing storage/media permission for $collection")
        }
    }

    override fun listItems(): List<MediaCollectionItem> {
        val baseUri = collectionUri()
        val projection = arrayOf(
            MediaStore.MediaColumns._ID,
            MediaStore.MediaColumns.DISPLAY_NAME,
            MediaStore.MediaColumns.SIZE,
            MediaStore.MediaColumns.DATE_MODIFIED,
        )
        val out = mutableListOf<MediaCollectionItem>()
        val cursor = resolver.query(baseUri, projection, null, null, "${MediaStore.MediaColumns.DATE_MODIFIED} DESC")
            ?: return emptyList()
        cursor.use { c ->
            val idCol = c.getColumnIndexOrThrow(MediaStore.MediaColumns._ID)
            val nameCol = c.getColumnIndexOrThrow(MediaStore.MediaColumns.DISPLAY_NAME)
            val sizeCol = c.getColumnIndexOrThrow(MediaStore.MediaColumns.SIZE)
            val modCol = c.getColumnIndexOrThrow(MediaStore.MediaColumns.DATE_MODIFIED)
            while (c.moveToNext()) {
                val id = c.getLong(idCol)
                val name = c.getString(nameCol) ?: "item_$id"
                val uri = ContentUris.withAppendedId(baseUri, id)
                out.add(
                    MediaCollectionItem(
                        id = id,
                        displayName = name,
                        uriString = uri.toString(),
                        size = c.getLong(sizeCol),
                        dateModifiedMillis = c.getLong(modCol) * 1000L,
                    ),
                )
            }
        }
        return out
    }

    override fun openRead(item: MediaCollectionItem): OpenedUriHandle =
        openAndroidParcelFd(resolver, Uri.parse(item.uriString), write = false, truncate = false)

    override fun createPending(displayName: String): Pair<MediaCollectionItem, OpenedUriHandle> {
        val baseUri = collectionUri()
        val mime = when (collection) {
            MediaCollectionKind.IMAGES -> "image/png"
            MediaCollectionKind.VIDEO -> "video/mp4"
            MediaCollectionKind.AUDIO -> "audio/mpeg"
            MediaCollectionKind.DOWNLOADS -> "text/plain"
        }
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, displayName)
            put(MediaStore.MediaColumns.MIME_TYPE, mime)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }
        }
        val insertedUri = resolver.insert(baseUri, values)
            ?: throw FileNotFoundException("Failed to insert MediaStore entry '$displayName'")
        val id = ContentUris.parseId(insertedUri)
        val settled = java.util.concurrent.atomic.AtomicBoolean(false)
        val commit: () -> Unit = {
            if (settled.compareAndSet(false, true) && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val done = ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }
                resolver.update(insertedUri, done, null, null)
            }
        }
        val abort: () -> Unit = {
            if (settled.compareAndSet(false, true)) {
                resolver.delete(insertedUri, null, null)
            }
        }
        val handle = try {
            openAndroidParcelFd(
                contentResolver = resolver,
                uri = insertedUri,
                write = true,
                truncate = true,
                onCommit = commit,
                onAbort = abort,
            )
        } catch (t: Throwable) {
            abort()
            throw t
        }
        return MediaCollectionItem(
            id = id,
            displayName = displayName,
            uriString = insertedUri.toString(),
            size = 0L,
            dateModifiedMillis = System.currentTimeMillis(),
        ) to handle
    }

    override fun deleteItem(item: MediaCollectionItem): Boolean =
        resolver.delete(Uri.parse(item.uriString), null, null) > 0
}
