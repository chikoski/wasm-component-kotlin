package com.example.wasm2kt.wasifs

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import com.example.wasm2kt.wasifs.fs.AndroidAssetTreeSource
import com.example.wasm2kt.wasifs.fs.AndroidDocumentTreeBackend
import com.example.wasm2kt.wasifs.fs.AndroidMediaStoreBackend
import com.example.wasm2kt.wasifs.fs.AndroidRawResourceTreeSource
import com.example.wasm2kt.wasifs.fs.AndroidUriContentBackend
import com.example.wasm2kt.wasifs.fs.DocumentTreeDescriptor
import com.example.wasm2kt.wasifs.fs.InMemoryFileSystem
import com.example.wasm2kt.wasifs.fs.MediaCollectionKind
import com.example.wasm2kt.wasifs.fs.MediaStoreCollectionDescriptor
import com.example.wasm2kt.wasifs.fs.ReadOnlyTreeDescriptor
import com.example.wasm2kt.wasifs.fs.UriCollectionDescriptor
import com.example.wasm2kt.wasifs.fs.UriMountEntry
import com.example.wasm2kt.wasifs.fs.ZipArchiveTreeSource
import com.example.wasm2kt.wasifs.probe.WasiFsProbeComponent
import com.example.wasm2kt.wasifs.probe.exports.example.wasi_fs_probe.probe.MountCapability
import com.example.wasm2kt.wasifs.probe.exports.example.wasi_fs_probe.probe.MountInfo
import com.example.wasm2kt.wasifs.probe.exports.example.wasi_fs_probe.probe.MountSuiteReport
import com.example.wasm2kt.wasifs.probe.exports.example.wasi_fs_probe.probe.listMounts
import com.example.wasm2kt.wasifs.probe.exports.example.wasi_fs_probe.probe.probeMount
import com.example.wasm2kt.wasifs.probe.exports.example.wasi_fs_probe.probe.readBytes
import com.example.wasm2kt.wasifs.probe.exports.example.wasi_fs_probe.probe.writeBytes
import com.example.wasm2kt.wasifs.probe.imports
import com.example.wasm2kt.wasifs.probe.withSession
import kotlinx.coroutines.runBlocking
import wasm2kt.wasi.wasi.filesystem.types.ErrorCode
import wasm2kt.wasi.wasi03Imports
import java.io.Closeable
import java.io.File
import java.nio.file.Path
import java.util.zip.ZipFile

enum class MountMode {
    PRE_GATE,
    FORCED,
}

enum class MediaPermissionState {
    GRANTED,
    PARTIAL_VISUAL,
    DENIED,
}

data class StorageConfiguration(
    val mediaPermissionState: MediaPermissionState,
    val photoPickerUris: List<Uri> = emptyList(),
    val safDocumentUris: List<Uri> = emptyList(),
    val safCreatedUri: Uri? = null,
    val safTreeUri: Uri? = null,
    val safTreePersisted: Boolean = false,
    val fileProviderReadUri: Uri? = null,
    val fileProviderWriteUri: Uri? = null,
    val mountMode: MountMode = MountMode.PRE_GATE,
)

data class MountProbeTarget(
    val guestPath: String,
    val label: String,
    val capability: MountCapability,
    val probeFile: String? = null,
)

data class ProbeSuiteExecution(
    val mode: MountMode,
    val preopenedMounts: List<MountInfo>,
    val reports: List<MountSuiteReport>,
    val compressedAssetSeekError: ErrorCode?,
    val uncompressedAssetOffsetBytes: ByteArray?,
    val roUriWriteError: ErrorCode?,
)

object StoragePermissionHelper {
    fun requiredRuntimePermissions(): Array<String> = when {
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE -> arrayOf(
            Manifest.permission.READ_MEDIA_IMAGES,
            Manifest.permission.READ_MEDIA_VIDEO,
            Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED,
        )
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU -> arrayOf(
            Manifest.permission.READ_MEDIA_IMAGES,
            Manifest.permission.READ_MEDIA_VIDEO,
        )
        else -> arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE)
    }

    fun inspectMediaPermission(context: Context): MediaPermissionState {
        fun granted(perm: String): Boolean =
            ContextCompat.checkSelfPermission(context, perm) == PackageManager.PERMISSION_GRANTED

        return when {
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE -> {
                if (granted(Manifest.permission.READ_MEDIA_IMAGES) || granted(Manifest.permission.READ_MEDIA_VIDEO)) {
                    MediaPermissionState.GRANTED
                } else if (granted(Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED)) {
                    MediaPermissionState.PARTIAL_VISUAL
                } else {
                    MediaPermissionState.DENIED
                }
            }
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU -> {
                if (granted(Manifest.permission.READ_MEDIA_IMAGES) || granted(Manifest.permission.READ_MEDIA_VIDEO)) {
                    MediaPermissionState.GRANTED
                } else {
                    MediaPermissionState.DENIED
                }
            }
            else -> {
                if (granted(Manifest.permission.READ_EXTERNAL_STORAGE)) {
                    MediaPermissionState.GRANTED
                } else {
                    MediaPermissionState.DENIED
                }
            }
        }
    }
}

object SelfFileProviderHelper {
    fun authority(context: Context): String = "${context.packageName}.fileprovider"

    fun prepareSelfSharedUris(context: Context): Pair<Uri, Uri> {
        val sharedDir = File(context.filesDir, "shared").apply { mkdirs() }
        val roFile = File(sharedDir, "shared_ro.txt").apply {
            writeText("FILEPROVIDER-RO-CONTENT-0123456789")
        }
        val rwFile = File(sharedDir, "shared_rw.txt").apply {
            writeText("FILEPROVIDER-RW-INITIAL")
        }
        val auth = authority(context)
        val roUri = FileProvider.getUriForFile(context, auth, roFile)
        val rwUri = FileProvider.getUriForFile(context, auth, rwFile)
        context.grantUriPermission(context.packageName, roUri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        context.grantUriPermission(
            context.packageName,
            rwUri,
            Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION,
        )
        return roUri to rwUri
    }

    fun buildSelfShareIntent(context: Context, uri: Uri, writable: Boolean): Intent {
        val flags = Intent.FLAG_GRANT_READ_URI_PERMISSION or
            if (writable) Intent.FLAG_GRANT_WRITE_URI_PERMISSION else 0
        return Intent("com.example.wasm2kt.wasifs.OPEN_SHARED_URI").apply {
            setPackage(context.packageName)
            setDataAndType(uri, "text/plain")
            addFlags(flags)
        }
    }

    fun revokeSelfSharedUris(context: Context, vararg uris: Uri?) {
        for (uri in uris) {
            if (uri != null) {
                runCatching {
                    context.revokeUriPermission(
                        uri,
                        Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION,
                    )
                }
            }
        }
    }
}

object WasiProbeRunner {
    fun ensureMediaStoreSeedFile(context: Context): Path? {
        val resolver = context.contentResolver
        val baseUri = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            MediaStore.Downloads.EXTERNAL_CONTENT_URI
        } else {
            return null
        }
        val seedName = "wasi_fs_seed.txt"
        val projection = arrayOf(MediaStore.MediaColumns._ID, MediaStore.MediaColumns.DATA)
        val existingPath = resolver.query(
            baseUri,
            projection,
            "${MediaStore.MediaColumns.DISPLAY_NAME} = ?",
            arrayOf(seedName),
            null,
        )?.use { c ->
            if (c.moveToFirst()) c.getString(1) else null
        }
        val filePath = existingPath ?: run {
            val values = android.content.ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, seedName)
                put(MediaStore.MediaColumns.MIME_TYPE, "text/plain")
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }
            val uri = resolver.insert(baseUri, values) ?: return null
            try {
                resolver.openOutputStream(uri)?.use { out ->
                    out.write("MEDIASTORE-SEED-CONTENT".encodeToByteArray())
                } ?: error("Null OutputStream for $uri")
                val done = android.content.ContentValues().apply {
                    put(MediaStore.MediaColumns.IS_PENDING, 0)
                }
                resolver.update(uri, done, null, null)
            } catch (t: Throwable) {
                runCatching { resolver.delete(uri, null, null) }
                throw t
            }
            resolver.query(uri, arrayOf(MediaStore.MediaColumns.DATA), null, null, null)?.use { c ->
                if (c.moveToFirst()) c.getString(0) else null
            }
        }
        return filePath?.let { Path.of(it).parent }
    }

    fun executeSuite(
        context: Context,
        config: StorageConfiguration,
    ): ProbeSuiteExecution {
        val cleanup = mutableListOf<Closeable>()
        try {
            val targets = mutableListOf<MountProbeTarget>()
            val appFiles = context.filesDir.toPath()
            val appCache = context.cacheDir.toPath()
            val noBackup = context.noBackupFilesDir.toPath()
            val codeCache = context.codeCacheDir.toPath()
            val nativeLib = Path.of(context.applicationInfo.nativeLibraryDir)
            val extFiles = context.getExternalFilesDir(null)?.toPath()
            val extCache = context.externalCacheDir?.toPath()
            @Suppress("DEPRECATION")
            val extMedia = context.externalMediaDirs.firstOrNull()?.toPath()

            // Materialize ZIP archive from res/raw into cache for ZipArchiveTreeSource.
            val zipCacheFile = File(context.cacheDir, "archive_sample.zip")
            context.resources.openRawResource(R.raw.archive_sample).use { input ->
                zipCacheFile.outputStream().use { out -> input.copyTo(out) }
            }
            val zipSource = ZipArchiveTreeSource(ZipFile(zipCacheFile))
            cleanup += zipSource

            val inMemoryFs = InMemoryFileSystem().apply {
                putFile("hello.txt", "IN-MEMORY-HELLO".encodeToByteArray())
            }

            val mediaDownloadsDir = ensureMediaStoreSeedFile(context)
            val mediaPermGranted = config.mediaPermissionState != MediaPermissionState.DENIED

            val assetSource = AndroidAssetTreeSource(context.assets, "probe")
            val rawSource = AndroidRawResourceTreeSource(
                context.resources,
                mapOf("raw_sample.txt" to R.raw.raw_sample),
            )

            val fpEntries = buildList {
                config.fileProviderReadUri?.let { add(UriMountEntry("shared_ro.txt", it.toString(), writable = false)) }
                config.fileProviderWriteUri?.let { add(UriMountEntry("shared_rw.txt", it.toString(), writable = true)) }
            }

            val safDocEntries = buildList {
                config.safDocumentUris.forEachIndexed { idx, uri ->
                    add(UriMountEntry("doc_$idx.bin", uri.toString(), writable = false))
                }
                config.safCreatedUri?.let { add(UriMountEntry("created.txt", it.toString(), writable = true)) }
            }

            val wasiBase = wasi03Imports {
                mounts {
                    // 1. WasiPathDescriptor real filesystem regions
                    readWrite("/internal/files", appFiles)
                    targets += MountProbeTarget("/internal/files", "Internal filesDir", MountCapability.FULL_READ_WRITE)

                    readWrite("/internal/cache", appCache)
                    targets += MountProbeTarget("/internal/cache", "Internal cacheDir", MountCapability.FULL_READ_WRITE)

                    readWrite("/internal/nobackup", noBackup)
                    targets += MountProbeTarget("/internal/nobackup", "Internal noBackupFilesDir", MountCapability.FULL_READ_WRITE)

                    readWrite("/internal/codecache", codeCache)
                    targets += MountProbeTarget("/internal/codecache", "Code Cache", MountCapability.FULL_READ_WRITE)

                    if (nativeLib.toFile().exists()) {
                        readOnly("/native-lib", nativeLib)
                        targets += MountProbeTarget("/native-lib", "Native Lib Dir (RO)", MountCapability.READ_ONLY)
                    }

                    extFiles?.let {
                        readWrite("/external/files", it)
                        targets += MountProbeTarget("/external/files", "External filesDir", MountCapability.FULL_READ_WRITE)
                    }
                    extCache?.let {
                        readWrite("/external/cache", it)
                        targets += MountProbeTarget("/external/cache", "External cacheDir", MountCapability.FULL_READ_WRITE)
                    }
                    extMedia?.let {
                        readWrite("/external/media", it)
                        targets += MountProbeTarget("/external/media", "External mediaDir", MountCapability.FULL_READ_WRITE)
                    }
                    mediaDownloadsDir?.let {
                        readOnly("/mediastore/direct", it)
                        targets += MountProbeTarget(
                            "/mediastore/direct",
                            "MediaStore Direct Path",
                            MountCapability.READ_ONLY,
                            probeFile = "wasi_fs_seed.txt",
                        )
                    }

                    // 2. App-bundled & virtual regions
                    custom("/assets") {
                        ReadOnlyTreeDescriptor.createRoot(assetSource, "assets")
                    }
                    targets += MountProbeTarget("/assets", "APK AssetManager", MountCapability.READ_ONLY, "uncompressed.bin")

                    custom("/res-raw") {
                        ReadOnlyTreeDescriptor.createRoot(rawSource, "res-raw")
                    }
                    targets += MountProbeTarget("/res-raw", "APK res/raw", MountCapability.READ_ONLY, "raw_sample.txt")

                    custom("/zip") {
                        ReadOnlyTreeDescriptor.createRoot(zipSource, "zip")
                    }
                    targets += MountProbeTarget("/zip", "ZIP Archive", MountCapability.READ_ONLY, "hello.txt")

                    custom("/memory") {
                        inMemoryFs.createRootDescriptor(readOnly = false)
                    }
                    targets += MountProbeTarget("/memory", "In-Memory VFS", MountCapability.FULL_READ_WRITE)

                    // 3. URI / Provider regions (pre-gate vs forced mount)
                    if (config.photoPickerUris.isNotEmpty()) {
                        val photoEntries = config.photoPickerUris.mapIndexed { idx, uri ->
                            UriMountEntry("photo_$idx", uri.toString(), writable = false)
                        }
                        val backend = AndroidUriContentBackend(context.contentResolver) { photoEntries }
                        custom("/photo-picker") { UriCollectionDescriptor.createRoot(backend, readOnly = true) }
                        targets += MountProbeTarget("/photo-picker", "Photo Picker URIs", MountCapability.READ_ONLY, "photo_0")
                    }

                    if (safDocEntries.isNotEmpty()) {
                        val backend = AndroidUriContentBackend(context.contentResolver) { safDocEntries }
                        val hasWrite = config.safCreatedUri != null
                        custom("/saf/docs") { UriCollectionDescriptor.createRoot(backend, readOnly = !hasWrite) }
                        targets += MountProbeTarget(
                            "/saf/docs",
                            "SAF Documents",
                            if (hasWrite) MountCapability.VIRTUAL_WRITABLE else MountCapability.READ_ONLY,
                            if (hasWrite) "created.txt" else "doc_0.bin",
                        )
                    }

                    val treeUri = config.safTreeUri
                    if (treeUri != null && (config.safTreePersisted || config.mountMode == MountMode.FORCED)) {
                        val treeBackend = AndroidDocumentTreeBackend(context, treeUri)
                        custom("/saf/tree") { DocumentTreeDescriptor.createRoot(treeBackend, readOnly = false) }
                        targets += MountProbeTarget(
                            "/saf/tree",
                            "SAF DocumentTree",
                            if (config.safTreePersisted) MountCapability.FULL_READ_WRITE else MountCapability.DENIED_OR_REVOKED,
                        )
                    }

                    if (fpEntries.isNotEmpty()) {
                        val roOnly = config.fileProviderReadUri?.let {
                            listOf(UriMountEntry("shared_ro.txt", it.toString(), writable = false))
                        }.orEmpty()
                        if (roOnly.isNotEmpty()) {
                            val roBackend = AndroidUriContentBackend(context.contentResolver) { roOnly }
                            custom("/fileprovider/ro") { UriCollectionDescriptor.createRoot(roBackend, readOnly = true) }
                            targets += MountProbeTarget("/fileprovider/ro", "FileProvider (RO)", MountCapability.READ_ONLY, "shared_ro.txt")

                            // Explicit mismatch mount: RO URI configured as writable to verify SecurityException -> NotPermitted.
                            if (config.mountMode == MountMode.FORCED) {
                                custom("/fileprovider/ro-mismatch") {
                                    UriCollectionDescriptor.createRoot(roBackend, readOnly = false)
                                }
                            }
                        }
                        config.fileProviderWriteUri?.let { wUri ->
                            val rwBackend = AndroidUriContentBackend(context.contentResolver) {
                                listOf(UriMountEntry("shared_rw.txt", wUri.toString(), writable = true))
                            }
                            custom("/fileprovider/rw") { UriCollectionDescriptor.createRoot(rwBackend, readOnly = false) }
                            targets += MountProbeTarget("/fileprovider/rw", "FileProvider (RW)", MountCapability.VIRTUAL_WRITABLE, "shared_rw.txt")
                        }
                    }

                    // MediaStore Downloads is app-writable without storage runtime permission on API 29+.
                    val downloadsBackend = AndroidMediaStoreBackend(context, MediaCollectionKind.DOWNLOADS) { true }
                    custom("/mediastore/downloads") {
                        MediaStoreCollectionDescriptor.createRoot(downloadsBackend, readOnly = false)
                    }
                    targets += MountProbeTarget(
                        "/mediastore/downloads",
                        "MediaStore Downloads",
                        MountCapability.VIRTUAL_WRITABLE,
                        "wasi_probe_dl.txt",
                    )

                    if (mediaPermGranted || config.mountMode == MountMode.FORCED) {
                        val imagesBackend = AndroidMediaStoreBackend(context, MediaCollectionKind.IMAGES) { mediaPermGranted }
                        custom("/mediastore/images") {
                            MediaStoreCollectionDescriptor.createRoot(imagesBackend, readOnly = true)
                        }
                        targets += MountProbeTarget(
                            "/mediastore/images",
                            "MediaStore Images",
                            if (mediaPermGranted) MountCapability.READ_ONLY else MountCapability.DENIED_OR_REVOKED,
                        )
                    }
                }
            }

            // Combine wasi03Imports with the generated `imports(base = ...)` overload (ADR-0022).
            val appImports = imports(base = wasiBase)
            return withSession(WasiFsProbeComponent, appImports) {
                runBlocking {
                    val preopened = listMounts()
                    val reports = targets.map { t ->
                        probeMount(t.guestPath, t.capability, t.probeFile)
                    }
                    val compressedOffsetErr = readBytes("/assets", "compressed.txt", 4uL, 16u).errorOrNull()
                    val uncompressedOffset = readBytes("/assets", "uncompressed.bin", 5uL, 12u).getOrNull()
                    val roWriteErr = if (config.mountMode == MountMode.FORCED && config.fileProviderReadUri != null) {
                        writeBytes(
                            "/fileprovider/ro-mismatch",
                            "shared_ro.txt",
                            0uL,
                            "blocked".encodeToByteArray(),
                            create = false,
                            truncate = false,
                        ).errorOrNull()
                    } else {
                        null
                    }
                    ProbeSuiteExecution(
                        mode = config.mountMode,
                        preopenedMounts = preopened,
                        reports = reports,
                        compressedAssetSeekError = compressedOffsetErr,
                        uncompressedAssetOffsetBytes = uncompressedOffset,
                        roUriWriteError = roWriteErr,
                    )
                }
            }
        } finally {
            cleanup.forEach { runCatching { it.close() } }
        }
    }
}
