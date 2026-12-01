package com.example.wasm2kt.wasifs

import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.ParcelFileDescriptor
import android.provider.MediaStore
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.example.wasm2kt.wasifs.fs.OpenedUriHandle
import com.example.wasm2kt.wasifs.fs.UriCollectionDescriptor
import com.example.wasm2kt.wasifs.fs.UriContentBackend
import com.example.wasm2kt.wasifs.fs.UriMountEntry
import com.example.wasm2kt.wasifs.fs.UriStatInfo
import com.example.wasm2kt.wasifs.fs.openAndroidParcelFd
import com.example.wasm2kt.wasifs.probe.WasiFsProbeComponent
import com.example.wasm2kt.wasifs.probe.exports.example.wasi_fs_probe.probe.CheckOutcome
import com.example.wasm2kt.wasifs.probe.exports.example.wasi_fs_probe.probe.readBytes
import com.example.wasm2kt.wasifs.probe.exports.example.wasi_fs_probe.probe.writeBytes
import com.example.wasm2kt.wasifs.probe.imports
import com.example.wasm2kt.wasifs.probe.withSession
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import wasm2kt.wasi.wasi.filesystem.types.ErrorCode
import wasm2kt.wasi.wasi03Imports
import java.io.File

@RunWith(AndroidJUnit4::class)
class WasiFsAndroidInstrumentedTest {
    private val context: Context get() = ApplicationProvider.getApplicationContext()

    @Test
    fun preGateModeVerifiesAllDeterministicStorageRegionsOnArt() {
        cleanupMediaStoreProbeFiles()
        try {
            val (roUri, rwUri) = SelfFileProviderHelper.prepareSelfSharedUris(context)
            val roIntent = SelfFileProviderHelper.buildSelfShareIntent(context, roUri, writable = false)
            assertEquals(Intent.FLAG_GRANT_READ_URI_PERMISSION, roIntent.flags and (Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION))

            val config = StorageConfiguration(
                mediaPermissionState = MediaPermissionState.DENIED,
                fileProviderReadUri = roUri,
                fileProviderWriteUri = rwUri,
                mountMode = MountMode.PRE_GATE,
            )
            val execution = WasiProbeRunner.executeSuite(context, config)
            val mountPaths = execution.preopenedMounts.map { it.guestPath }.toSet()

            // Unpermitted MediaStore Images collection must be excluded by pre-gate.
            assertFalse("/mediastore/images" in mountPaths)

            // Core Android storage, bundled assets/raw/zip, in-memory, FileProvider, and MediaStore Downloads must be present.
            val expectedMounts = buildList {
                addAll(
                    listOf(
                        "/internal/files",
                        "/internal/cache",
                        "/internal/nobackup",
                        "/internal/codecache",
                        "/external/files",
                        "/external/cache",
                        "/assets",
                        "/res-raw",
                        "/zip",
                        "/memory",
                        "/fileprovider/ro",
                        "/fileprovider/rw",
                        "/mediastore/downloads",
                    ),
                )
                if (File(context.applicationInfo.nativeLibraryDir).exists()) {
                    add("/native-lib")
                }
            }
            for (expected in expectedMounts) {
                assertTrue("Missing mount $expected in $mountPaths", expected in mountPaths)
            }

            for (report in execution.reports) {
                val failed = report.checks.filter { it.outcome == CheckOutcome.FAILED }
                assertTrue(
                    "Mount ${report.guestPath} had failed checks: $failed",
                    failed.isEmpty(),
                )
            }

            // Verify MediaStore.Downloads entry created by the probe is committed (IS_PENDING == 0) and readable.
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val resolver = context.contentResolver
                val projection = arrayOf(MediaStore.MediaColumns._ID, MediaStore.MediaColumns.IS_PENDING)
                resolver.query(
                    MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                    projection,
                    "${MediaStore.MediaColumns.DISPLAY_NAME} = ?",
                    arrayOf("wasi_probe_dl.txt"),
                    null,
                )?.use { cursor ->
                    assertTrue("Expected committed MediaStore entry wasi_probe_dl.txt", cursor.moveToFirst())
                    assertEquals(0, cursor.getInt(1))
                } ?: error("MediaStore.Downloads query returned null")
            }

            // Compressed asset uses InputStream (rejects non-zero seek), uncompressed asset uses openFd (supports seek).
            assertEquals(ErrorCode.InvalidSeek, execution.compressedAssetSeekError)
            val uncompressedSlice = execution.uncompressedAssetOffsetBytes?.decodeToString().orEmpty()
            assertTrue("Unexpected uncompressed offset slice: $uncompressedSlice", uncompressedSlice.startsWith("UNCOMPRESSED"))
        } finally {
            cleanupMediaStoreProbeFiles()
        }
    }

    private fun cleanupMediaStoreProbeFiles() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            runCatching {
                context.contentResolver.delete(
                    MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                    "${MediaStore.MediaColumns.DISPLAY_NAME} = ?",
                    arrayOf("wasi_probe_dl.txt"),
                )
            }
        }
    }

    @Test
    fun forcedMountModeConvertsDeniedAndMismatchErrorsWithoutTrap() {
        val (roUri, rwUri) = SelfFileProviderHelper.prepareSelfSharedUris(context)
        val config = StorageConfiguration(
            mediaPermissionState = MediaPermissionState.DENIED,
            fileProviderReadUri = roUri,
            fileProviderWriteUri = rwUri,
            mountMode = MountMode.FORCED,
        )
        val execution = WasiProbeRunner.executeSuite(context, config)
        val imagesMount = execution.preopenedMounts.firstOrNull { it.guestPath == "/mediastore/images" }
        assertNotNull("Expected /mediastore/images in forced mode", imagesMount)
        assertEquals(ErrorCode.Access, imagesMount?.error)

        val imagesReport = execution.reports.first { it.guestPath == "/mediastore/images" }
        assertTrue(
            "Expected no Failed checks on /mediastore/images: ${imagesReport.checks}",
            imagesReport.checks.none { it.outcome == CheckOutcome.FAILED },
        )

        // Writing to a read-only FileProvider URI configured as writable must fail with NotPermitted.
        assertEquals(ErrorCode.NotPermitted, execution.roUriWriteError)
    }

    @Test
    fun nonSeekableKernelPipeReturnsInvalidSeekOnNonZeroOffsetOnArt() {
        val backend = object : UriContentBackend {
            override fun listEntries() = listOf(UriMountEntry("pipe.dat", "pipe://kernel/0", writable = false))
            override fun probeEntryAccess(entry: UriMountEntry, write: Boolean) {
                if (write) throw SecurityException("Read-only pipe")
            }
            override fun statEntry(entry: UriMountEntry) = UriStatInfo(size = 0L)
            override fun openEntry(entry: UriMountEntry, write: Boolean, truncate: Boolean): OpenedUriHandle {
                val pipe = ParcelFileDescriptor.createPipe()
                val readFd = pipe[0]
                pipe[1].use { outFd ->
                    ParcelFileDescriptor.AutoCloseOutputStream(outFd).use { os ->
                        os.write("KERNEL-PIPE-PAYLOAD".encodeToByteArray())
                    }
                }
                return OpenedUriHandle.SequentialPipe(
                    input = ParcelFileDescriptor.AutoCloseInputStream(readFd),
                    output = null,
                    owner = readFd,
                )
            }
        }
        val wasiBase = wasi03Imports {
            mounts {
                custom("/pipe") { UriCollectionDescriptor.createRoot(backend, readOnly = true) }
            }
        }
        withSession(WasiFsProbeComponent, imports(base = wasiBase)) {
            runBlocking {
                assertEquals(ErrorCode.InvalidSeek, readBytes("/pipe", "pipe.dat", 4uL, 8u).errorOrNull())
                val bytes = readBytes("/pipe", "pipe.dat", 0uL, 32u).getOrThrow()
                assertEquals("KERNEL-PIPE-PAYLOAD", bytes.decodeToString())
                assertEquals(ErrorCode.ReadOnly, writeBytes("/pipe", "pipe.dat", 0uL, byteArrayOf(1), false, false).errorOrNull())
            }
        }
    }

    @Test
    fun parcelFileDescriptorPipeDetectionWorksWithRealContentUriAndOsLseek() {
        // Verify openAndroidParcelFd detects seekable FileProvider FD as SeekableChannel.
        val (roUri, _) = SelfFileProviderHelper.prepareSelfSharedUris(context)
        openAndroidParcelFd(context.contentResolver, roUri, write = false, truncate = false).use { handle ->
            assertTrue("Expected FileProvider FD to be seekable", handle is OpenedUriHandle.SeekableChannel)
        }
    }
}
