package com.example.wasm2kt.wasifs.fs

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.DelicateCoroutinesApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.GlobalScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.withContext
import wasm2kt.wasi.Tuple2
import wasm2kt.wasi.WitResult
import wasm2kt.wasi.wasi.clocks.system_clock.Instant
import wasm2kt.wasi.wasi.filesystem.types.DescriptorFlags
import wasm2kt.wasi.wasi.filesystem.types.ErrorCode
import wasm2kt.wasi.wasi.filesystem.types.Filesize
import wasm2kt.wasi.wasi.filesystem.types.MetadataHashValue
import java.io.Closeable
import java.io.FileNotFoundException
import java.io.IOException
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.channels.ClosedChannelException
import java.nio.channels.FileChannel
import java.nio.file.AccessDeniedException
import java.nio.file.DirectoryNotEmptyException
import java.nio.file.FileAlreadyExistsException
import java.nio.file.FileSystemLoopException
import java.nio.file.NoSuchFileException
import java.nio.file.NotDirectoryException
import java.util.concurrent.atomic.AtomicBoolean

enum class NonSeekableReadPolicy {
    REJECT_NON_ZERO,
    SKIP_SEQUENTIALLY,
}

internal object SandboxPath {
    fun resolve(
        baseSegments: List<String>,
        subpath: String,
    ): WitResult<List<String>, ErrorCode> {
        if (subpath.isEmpty()) return WitResult.Err(ErrorCode.NoEntry)
        if (subpath.indexOf('\u0000') >= 0) return WitResult.Err(ErrorCode.Invalid)
        if (subpath.startsWith("/") || subpath.indexOf('\\') >= 0) {
            return WitResult.Err(ErrorCode.NotPermitted)
        }
        val stack = baseSegments.toMutableList()
        val baseDepth = stack.size
        for (segment in subpath.split('/')) {
            when (segment) {
                "", "." -> Unit
                ".." -> {
                    if (stack.size <= baseDepth) return WitResult.Err(ErrorCode.NotPermitted)
                    stack.removeAt(stack.lastIndex)
                }
                else -> stack.add(segment)
            }
        }
        return WitResult.Ok(stack.toList())
    }

    fun hasTrailingSlash(path: String): Boolean =
        path.endsWith("/") || path.endsWith("/.")

    fun metadataHash(identity: String, size: Long, mtimeSeconds: Long): MetadataHashValue {
        val offset1 = 14695981039346656037uL
        val offset2 = 1099511628211uL xor 0x9E3779B97F4A7C15uL
        val prime = 1099511628211uL
        var h1 = offset1
        var h2 = offset2
        for (b in identity.toByteArray(Charsets.UTF_8)) {
            val u = b.toULong() and 0xFFuL
            h1 = (h1 xor u) * prime
            h2 = (h2 xor (u shl 1)) * prime
        }
        h1 = (h1 xor size.toULong()) * prime
        h2 = (h2 xor mtimeSeconds.toULong()) * prime
        return MetadataHashValue(lower = h1, upper = h2)
    }

    fun instantMillis(millis: Long): Instant {
        val sec = Math.floorDiv(millis, 1000L)
        val nanos = Math.floorMod(millis, 1000L) * 1_000_000L
        return Instant(seconds = sec, nanoseconds = nanos.toUInt())
    }
}

internal object WasiFsErrorMapper {
    fun map(t: Throwable): ErrorCode = when (t) {
        is ClosedChannelException -> ErrorCode.BadDescriptor
        is SecurityException -> ErrorCode.NotPermitted
        is AccessDeniedException -> ErrorCode.Access
        is NoSuchFileException, is FileNotFoundException -> ErrorCode.NoEntry
        is FileAlreadyExistsException -> ErrorCode.Exist
        is DirectoryNotEmptyException -> ErrorCode.NotEmpty
        is NotDirectoryException -> ErrorCode.NotDirectory
        is FileSystemLoopException -> ErrorCode.Loop
        is UnsupportedOperationException -> ErrorCode.Unsupported
        is IllegalArgumentException -> ErrorCode.Invalid
        is IOException -> {
            val msg = t.message.orEmpty().lowercase()
            when {
                "illegal seek" in msg || "espipe" in msg -> ErrorCode.InvalidSeek
                "read-only" in msg || "readonly" in msg -> ErrorCode.ReadOnly
                "permission denied" in msg || "eacces" in msg -> ErrorCode.Access
                "operation not permitted" in msg || "eperm" in msg -> ErrorCode.NotPermitted
                "not empty" in msg -> ErrorCode.NotEmpty
                "is a directory" in msg -> ErrorCode.IsDirectory
                "not a directory" in msg -> ErrorCode.NotDirectory
                "no such file" in msg || "enoent" in msg -> ErrorCode.NoEntry
                else -> ErrorCode.Io
            }
        }
        else -> ErrorCode.Other(t.message)
    }
}

internal object DescriptorStreamHelpers {
    private const val CHUNK_SIZE = 32 * 1024

    fun readFileChannel(
        channel: FileChannel,
        baseOffset: Long,
        lengthLimit: Long?,
        offset: Filesize,
        isDirectory: Boolean,
        flags: DescriptorFlags,
        dispatcher: CoroutineDispatcher,
    ): Tuple2<Flow<ByteArray>, Deferred<WitResult<Unit, ErrorCode>>> {
        val result = CompletableDeferred<WitResult<Unit, ErrorCode>>()
        val stream = flow {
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
                while (true) {
                    val remaining = lengthLimit?.let { (it - pos).coerceAtLeast(0L) }
                    if (remaining != null && remaining == 0L) break
                    val toRead = remaining?.coerceAtMost(CHUNK_SIZE.toLong())?.toInt() ?: CHUNK_SIZE
                    val chunk = withContext(dispatcher) {
                        if (!channel.isOpen) throw ClosedChannelException()
                        val backing = ByteArray(toRead)
                        val buf = ByteBuffer.wrap(backing)
                        val read = channel.read(buf, baseOffset + pos)
                        if (read <= 0) {
                            null
                        } else {
                            pos += read
                            if (read == backing.size) backing else backing.copyOf(read)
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

    fun readInputStream(
        openStream: () -> InputStream,
        offset: Filesize,
        isDirectory: Boolean,
        flags: DescriptorFlags,
        dispatcher: CoroutineDispatcher,
        nonSeekablePolicy: NonSeekableReadPolicy = NonSeekableReadPolicy.REJECT_NON_ZERO,
        closeStream: Boolean = true,
    ): Tuple2<Flow<ByteArray>, Deferred<WitResult<Unit, ErrorCode>>> {
        val result = CompletableDeferred<WitResult<Unit, ErrorCode>>()
        val stream = flow {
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
            if (startPos > 0L && nonSeekablePolicy == NonSeekableReadPolicy.REJECT_NON_ZERO) {
                result.complete(WitResult.Err(ErrorCode.InvalidSeek))
                return@flow
            }
            var input: InputStream? = null
            try {
                input = withContext(dispatcher) { openStream() }
                if (startPos > 0L) {
                    withContext(dispatcher) {
                        skipExactly(input, startPos)
                    }
                }
                val buf = ByteArray(CHUNK_SIZE)
                while (true) {
                    val chunk = withContext(dispatcher) {
                        val n = input.read(buf)
                        if (n < 0) null else buf.copyOf(n)
                    } ?: break
                    if (chunk.isNotEmpty()) emit(chunk)
                }
                result.complete(WitResult.Ok(Unit))
            } catch (e: CancellationException) {
                result.complete(WitResult.Ok(Unit))
                throw e
            } catch (t: Throwable) {
                result.complete(WitResult.Err(WasiFsErrorMapper.map(t)))
            } finally {
                if (closeStream) {
                    val toClose = input
                    if (toClose != null) {
                        withContext(NonCancellable + dispatcher) {
                            runCatching { toClose.close() }
                        }
                    }
                }
            }
        }
        return Tuple2(stream, result)
    }

    private fun skipExactly(input: InputStream, bytesToSkip: Long) {
        var remaining = bytesToSkip
        val scratch = ByteArray(4096)
        while (remaining > 0L) {
            val skipped = input.skip(remaining)
            if (skipped > 0L) {
                remaining -= skipped
                continue
            }
            val toRead = remaining.coerceAtMost(scratch.size.toLong()).toInt()
            val n = input.read(scratch, 0, toRead)
            if (n < 0) break
            remaining -= n
        }
    }

    @OptIn(DelicateCoroutinesApi::class)
    fun launchWrite(
        data: Flow<ByteArray>,
        isDirectory: Boolean,
        flags: DescriptorFlags,
        readOnlyMount: Boolean,
        validate: () -> ErrorCode? = { null },
        writeBlock: suspend () -> Unit,
    ): Deferred<WitResult<Unit, ErrorCode>> {
        val closed = AtomicBoolean(false)
        fun closeData() {
            if (closed.compareAndSet(false, true)) {
                runCatching { (data as? AutoCloseable)?.close() }
            }
        }
        if (isDirectory) {
            closeData()
            return CompletableDeferred(WitResult.Err(ErrorCode.IsDirectory))
        }
        if (!flags.write) {
            closeData()
            return CompletableDeferred(WitResult.Err(ErrorCode.BadDescriptor))
        }
        if (readOnlyMount) {
            closeData()
            return CompletableDeferred(WitResult.Err(ErrorCode.ReadOnly))
        }
        validate()?.let { err ->
            closeData()
            return CompletableDeferred(WitResult.Err(err))
        }
        // Start eagerly on a background dispatcher: WASI 0.3 guests write to `data` before reading
        // the returned completion future, so collection must not wait for the future to be awaited.
        return GlobalScope.async(Dispatchers.Default) {
            try {
                writeBlock()
                WitResult.Ok(Unit)
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                WitResult.Err(WasiFsErrorMapper.map(t))
            } finally {
                closeData()
            }
        }.also { job ->
            job.invokeOnCompletion { closeData() }
        }
    }

    fun closeQuietly(closeable: Closeable?) {
        runCatching { closeable?.close() }
    }
}
