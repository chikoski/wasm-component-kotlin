package wasm2kt.runtime

import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.DelicateCoroutinesApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.GlobalScope
import kotlinx.coroutines.asContextElement
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.withContext
import java.lang.ref.WeakReference
import java.util.WeakHashMap
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.CoroutineContext

/**
 * A live, instantiated component that generated bindings can call into.
 *
 * Values cross this boundary in the binary format of [WitWriter] / [WitReader] (ADR-0015), the same
 * format the Wasmtime bridges use. Function names follow ADR-0011: the fully qualified name
 * (`wasi:http/types@0.2.0#[method]fields.get`), the name of a world-level export, or a shorter name
 * when it is unambiguous.
 *
 * Implementations are not required to be thread-safe; callers serialize access per session.
 */
interface ComponentBackend : AutoCloseable {
    /**
     * The index of an exported function, to pass to [invoke]. Resolve each name once per instance.
     *
     * @throws IllegalArgumentException if no export matches, or the name is ambiguous.
     */
    fun resolve(functionName: String): Int

    /**
     * Calls the export [function] with its arguments in [args] and returns a reader over its
     * results (nothing for a function without results).
     */
    fun invoke(function: Int, args: WitReader): WitReader

    /**
     * Calls [function] like [invoke], but suspends instead of blocking while the component waits
     * (ADR-0019): for an `async` export, the calling thread is free until the component returns.
     * Cancelling the coroutine cancels the component's task. Several calls may be in progress at
     * once. Backends without the async ABI block as [invoke] does.
     */
    suspend fun invokeSuspending(function: Int, args: WitReader): WitReader = invoke(function, args)

    /** Drops a resource handle previously returned to the host, running its destructor. */
    fun dropResource(handle: Int)

    // Streams and futures (#16, ADR-0018, ADR-0019). In the binary format they are `u32` handles: the
    // host's readable end of one the component returned, or one the host created with [newStream] /
    // [newFuture] to pass to the component. Only the Chicory backend implements them.

    /**
     * Reads up to [maxCount] values from the readable end [handle] of a `stream` the component
     * returned, running the component until it writes some or drops its end. Returns the values as
     * a `list` in the binary format, or null once the stream has ended (and then frees [handle]).
     */
    fun readStream(handle: Int, maxCount: Int): WitReader? = throw UnsupportedOperationException("This backend does not support streams")

    /** [readStream], suspending until the component writes values or drops its end. */
    suspend fun readStreamSuspending(handle: Int, maxCount: Int): WitReader? = readStream(handle, maxCount)

    /** Reads the value of the `future` [handle] the component returned (and frees it); null if its writer was dropped. */
    fun readFuture(handle: Int): WitReader? = throw UnsupportedOperationException("This backend does not support futures")

    /** [readFuture], suspending until the component writes the value or drops its end. */
    suspend fun readFutureSuspending(handle: Int): WitReader? = readFuture(handle)

    /** Drops the readable end [handle] of a stream or future the component returned, without reading the rest. */
    fun dropReadable(handle: Int): Unit = throw UnsupportedOperationException("This backend does not support streams or futures")

    /**
     * A `stream` for the host to pass to the component that yields the [count] values in [values]
     * (a `list` of them in the binary format, without the count), then ends.
     */
    fun newStream(values: ByteArray, count: Int): Int = throw UnsupportedOperationException("This backend does not support streams")

    /** A `future` for the host to pass to the component, already resolved to [value] (in the binary format). */
    fun newFuture(value: ByteArray): Int = throw UnsupportedOperationException("This backend does not support futures")

    /**
     * A `stream` for the host to pass to the component whose values [chunks] produces lazily once
     * the component first reads from the stream (ADR-0019): the backend collects the next chunk
     * only once the component has read the previous one. Dropping the stream unread closes any
     * [AutoCloseable] source without collecting [chunks]. The stream ends normally when [chunks]
     * completes; failures from [chunks] are propagated rather than turned into end-of-stream.
     */
    fun newStream(chunks: Flow<WitStreamChunk>): Int = throw UnsupportedOperationException("This backend does not support streams")

    /**
     * A `stream` whose underlying [Flow] may also implement [AutoCloseable]; backends that stop
     * reading early (e.g. guest drop or unstarted cancellation) close [closeable].
     */
    fun newStream(chunks: Flow<WitStreamChunk>, closeable: AutoCloseable?): Int = newStream(
        if (closeable == null) chunks else object : Flow<WitStreamChunk> by chunks, AutoCloseable by closeable {},
    )

    /**
     * A `future` for the host to pass to the component, invoking [value] lazily when the component
     * reads the future (ADR-0019). If the component drops the future unread, [value] is not called.
     * Failures from [value] while the readable end is still live are propagated rather than
     * dropping the future unwritten.
     */
    fun newFuture(value: suspend () -> ByteArray): Int = throw UnsupportedOperationException("This backend does not support futures")

    /** Runs [block] with this backend as [current]. */
    fun <R> bind(block: () -> R): R {
        val previous = CURRENT.get()
        CURRENT.set(this)
        try {
            return block()
        } finally {
            if (previous == null) CURRENT.remove() else CURRENT.set(previous)
        }
    }

    /** Runs the suspending [block] with this backend as [current] wherever the coroutine runs. */
    suspend fun <R> bindSuspending(block: suspend () -> R): R =
        withContext(asContextElement()) { block() }

    /** Makes this backend [current] in a coroutine wherever it runs. */
    fun asContextElement(): CoroutineContext.Element = CURRENT.asContextElement(this)

    companion object {
        private val CURRENT = ThreadLocal<ComponentBackend?>()

        /** The backend bound on this thread, or null. */
        @JvmStatic
        fun currentOrNull(): ComponentBackend? = CURRENT.get()

        /** Binds [backend] on this thread (null unbinds); see [currentOrNull]. */
        @JvmStatic
        fun setCurrent(backend: ComponentBackend?) {
            if (backend == null) CURRENT.remove() else CURRENT.set(backend)
        }

        /** The backend of the session whose call is in progress on this thread. */
        @JvmStatic
        fun current(): ComponentBackend = CURRENT.get()
            ?: throw IllegalStateException("Streams and futures can only be used during a call on an open session")
    }
}

private val futureHandles = WeakHashMap<Deferred<*>, WitReadableHandle>()

/**
 * A readable stream or future handle created by [witStream] or [witFuture]. When passed directly
 * back to the same [ComponentBackend] before being read, awaited, or dropped, generated bindings
 * can transfer the underlying handle without collecting or awaiting it.
 */
interface WitReadableHandle {
    /**
     * Returns the underlying readable handle if it belongs to [backend] and is still untouched
     * (not read, awaited, dropped, or transferred); returns `null` otherwise.
     */
    fun peekHandleFor(backend: ComponentBackend): Int?

    /** Marks the handle as transferred to the component so later close or cancel does not drop it. */
    fun commitTransfer()

    /** Atomically peeks and commits the transfer for [backend], or returns `null`. */
    fun takeHandleFor(backend: ComponentBackend): Int?

    companion object {
        /** Returns the [WitReadableHandle] backing [value] (a [witStream] or [witFuture]), or `null`. */
        @JvmStatic
        fun find(value: Any?): WitReadableHandle? = when (value) {
            is WitReadableHandle -> value
            is Deferred<*> -> synchronized(futureHandles) { futureHandles[value] }
            else -> null
        }
    }
}

/** The future [handle] on [backend]; awaiting it runs the component until it writes the value. */
@OptIn(DelicateCoroutinesApi::class)
fun <T> witFuture(backend: ComponentBackend, handle: Int, decode: (WitReader) -> T): Deferred<T> {
    val ownerBackend = backend
    val resources = HostResourceTable.currentOrNull()
    val consumed = AtomicBoolean(false)
    val transferred = AtomicBoolean(false)
    val deferred = GlobalScope.async(Dispatchers.Unconfined, start = CoroutineStart.LAZY) {
        check(!transferred.get()) { "A future that was transferred to the component cannot be awaited" }
        try {
            val r = backend.bindSuspending {
                if (resources != null) resources.bindSuspending { backend.readFutureSuspending(handle) }
                else backend.readFutureSuspending(handle)
            }
            consumed.set(true)
            val reader = r ?: throw IllegalStateException("The component dropped the future without writing a value")
            backend.bind {
                if (resources != null) resources.bind { decode(reader) } else decode(reader)
            }
        } finally {
            if (!transferred.get() && consumed.compareAndSet(false, true)) {
                runCatching { backend.dropReadable(handle) }
            }
        }
    }
    val deferredRef = WeakReference(deferred)
    val readable = object : WitReadableHandle {
        override fun peekHandleFor(backend: ComponentBackend): Int? {
            if (backend !== ownerBackend) return null
            val d = deferredRef.get() ?: return null
            if (consumed.get() || transferred.get() || d.isActive || d.isCompleted || d.isCancelled) return null
            return handle
        }

        override fun commitTransfer() {
            transferred.set(true)
            consumed.set(true)
            deferredRef.get()?.let { d ->
                synchronized(futureHandles) { futureHandles.remove(d) }
                d.cancel()
            }
        }

        override fun takeHandleFor(backend: ComponentBackend): Int? {
            if (backend !== ownerBackend) return null
            val d = deferredRef.get() ?: return null
            if (consumed.get() || d.isActive || d.isCompleted || d.isCancelled) return null
            if (!transferred.compareAndSet(false, true)) return null
            if (consumed.get() || d.isActive || d.isCompleted || d.isCancelled) {
                transferred.set(false)
                return null
            }
            consumed.set(true)
            synchronized(futureHandles) { futureHandles.remove(d) }
            d.cancel()
            return handle
        }
    }
    synchronized(futureHandles) { futureHandles[deferred] = readable }
    deferred.invokeOnCompletion { cause ->
        deferredRef.get()?.let { d -> synchronized(futureHandles) { futureHandles.remove(d) } }
        if (cause != null && !transferred.get() && consumed.compareAndSet(false, true)) {
            runCatching { backend.dropReadable(handle) }
        }
    }
    return deferred
}

/** The stream [handle] on [backend], read in chunks as it is collected; it can be collected once. */
fun <T> witStream(backend: ComponentBackend, handle: Int, decode: (WitReader) -> List<T>): Flow<T> {
    val ownerBackend = backend
    val collected = AtomicBoolean(false)
    val dropped = AtomicBoolean(false)
    val transferred = AtomicBoolean(false)
    val resources = HostResourceTable.currentOrNull()
    val delegate = flow {
        check(!transferred.get()) { "A stream that was transferred to the component cannot be collected" }
        check(collected.compareAndSet(false, true)) { "A stream returned by the component can be collected only once" }
        var ended = false
        try {
            while (true) {
                if (dropped.get() || transferred.get()) break
                val r = backend.bindSuspending {
                    if (resources != null) resources.bindSuspending { backend.readStreamSuspending(handle, 64) }
                    else backend.readStreamSuspending(handle, 64)
                }
                if (r == null) {
                    ended = true
                    break
                }
                val chunk = backend.bind {
                    if (resources != null) resources.bind { decode(r) } else decode(r)
                }
                for (v in chunk) emit(v)
            }
        } finally {
            // Stopped early: tell the component, which sees its writes fail with DROPPED.
            if (!ended && !transferred.get() && dropped.compareAndSet(false, true)) {
                runCatching { backend.dropReadable(handle) }
            }
        }
    }
    return object : Flow<T> by delegate, AutoCloseable, WitReadableHandle {
        override fun close() {
            if (!transferred.get() && dropped.compareAndSet(false, true)) {
                runCatching { backend.dropReadable(handle) }
            }
        }

        override fun peekHandleFor(backend: ComponentBackend): Int? {
            if (backend !== ownerBackend) return null
            if (collected.get() || dropped.get() || transferred.get()) return null
            return handle
        }

        override fun commitTransfer() {
            transferred.set(true)
            dropped.set(true)
        }

        override fun takeHandleFor(backend: ComponentBackend): Int? {
            if (backend !== ownerBackend) return null
            if (collected.get() || dropped.get()) return null
            if (!transferred.compareAndSet(false, true)) return null
            if (collected.get() || dropped.get()) {
                transferred.set(false)
                return null
            }
            dropped.set(true)
            return handle
        }
    }
}

/** [count] values of a stream, in the binary format of [WitWriter] (a `list` of them without the count). */
class WitStreamChunk(val count: Int, val values: ByteArray)

/**
 * Something that can instantiate a [ComponentBackend], e.g. a component whose core modules were
 * compiled at build time. Host imports are dispatched through [imports].
 */
fun interface ComponentBackendFactory {
    fun instantiate(imports: WitHostImportDispatcher?): ComponentBackend
}
