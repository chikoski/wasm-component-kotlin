package com.example.wasm2kt.wasifs

import android.app.Application
import android.content.Intent
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

data class WasiFsUiState(
    val config: StorageConfiguration,
    val isRunning: Boolean = false,
    val lastExecution: ProbeSuiteExecution? = null,
    val lastError: String? = null,
    val statusMessage: String = "Ready",
)

class WasiFsViewModel(application: Application) : AndroidViewModel(application) {
    private val appContext get() = getApplication<Application>()

    private val _uiState = MutableStateFlow(
        WasiFsUiState(
            config = StorageConfiguration(
                mediaPermissionState = StoragePermissionHelper.inspectMediaPermission(application),
            ),
        ),
    )
    val uiState: StateFlow<WasiFsUiState> = _uiState.asStateFlow()

    fun refreshPermissions() {
        val state = StoragePermissionHelper.inspectMediaPermission(appContext)
        _uiState.update { it.copy(config = it.config.copy(mediaPermissionState = state)) }
    }

    fun setMountMode(mode: MountMode) {
        _uiState.update { it.copy(config = it.config.copy(mountMode = mode)) }
    }

    fun onPhotoPickerResult(uris: List<Uri>) {
        if (uris.isEmpty()) {
            _uiState.update { it.copy(statusMessage = "Photo Picker cancelled") }
            return
        }
        _uiState.update {
            it.copy(
                config = it.config.copy(photoPickerUris = uris),
                statusMessage = "Selected ${uris.size} photo(s)",
            )
        }
    }

    fun onSafDocumentsPicked(uris: List<Uri>) {
        if (uris.isEmpty()) {
            _uiState.update { it.copy(statusMessage = "SAF OpenDocument cancelled") }
            return
        }
        for (uri in uris) {
            runCatching {
                appContext.contentResolver.takePersistableUriPermission(
                    uri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION,
                )
            }
        }
        _uiState.update {
            it.copy(
                config = it.config.copy(safDocumentUris = uris),
                statusMessage = "Selected ${uris.size} SAF document(s)",
            )
        }
    }

    fun onSafDocumentCreated(uri: Uri?) {
        if (uri == null) {
            _uiState.update { it.copy(statusMessage = "SAF CreateDocument cancelled") }
            return
        }
        runCatching {
            appContext.contentResolver.takePersistableUriPermission(
                uri,
                Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION,
            )
        }
        _uiState.update {
            it.copy(
                config = it.config.copy(safCreatedUri = uri),
                statusMessage = "Created SAF document URI",
            )
        }
    }

    fun onSafTreePicked(uri: Uri?) {
        if (uri == null) {
            _uiState.update { it.copy(statusMessage = "SAF OpenDocumentTree cancelled") }
            return
        }
        val persisted = runCatching {
            appContext.contentResolver.takePersistableUriPermission(
                uri,
                Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION,
            )
            true
        }.getOrDefault(true)
        _uiState.update {
            it.copy(
                config = it.config.copy(safTreeUri = uri, safTreePersisted = persisted),
                statusMessage = "Persisted SAF tree permission",
            )
        }
    }

    fun releaseSafTreePermission() {
        val uri = _uiState.value.config.safTreeUri ?: return
        runCatching {
            appContext.contentResolver.releasePersistableUriPermission(
                uri,
                Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION,
            )
        }
        _uiState.update {
            it.copy(
                config = it.config.copy(safTreePersisted = false),
                statusMessage = "Released persistable SAF tree permission",
            )
        }
    }

    fun prepareSelfFileProviderUris(): Pair<Uri, Uri> {
        val (roUri, rwUri) = SelfFileProviderHelper.prepareSelfSharedUris(appContext)
        _uiState.update {
            it.copy(
                config = it.config.copy(fileProviderReadUri = roUri, fileProviderWriteUri = rwUri),
                statusMessage = "Issued self FileProvider RO and RW URIs",
            )
        }
        return roUri to rwUri
    }

    fun handleIncomingSharedIntent(intent: Intent?) {
        if (intent == null) return
        val uri = intent.data ?: return
        val writable = (intent.flags and Intent.FLAG_GRANT_WRITE_URI_PERMISSION) != 0
        _uiState.update { state ->
            val updated = if (writable) {
                state.config.copy(fileProviderWriteUri = uri)
            } else {
                state.config.copy(fileProviderReadUri = uri)
            }
            state.copy(
                config = updated,
                statusMessage = "Received shared URI (writable=$writable)",
            )
        }
    }

    fun revokeFileProviderUris() {
        val cfg = _uiState.value.config
        SelfFileProviderHelper.revokeSelfSharedUris(
            appContext,
            cfg.fileProviderReadUri,
            cfg.fileProviderWriteUri,
        )
        _uiState.update {
            it.copy(
                config = it.config.copy(fileProviderReadUri = null, fileProviderWriteUri = null),
                statusMessage = "Revoked FileProvider URI permissions",
            )
        }
    }

    fun resetAllSelections() {
        val cfg = _uiState.value.config
        releaseSafTreePermission()
        SelfFileProviderHelper.revokeSelfSharedUris(
            appContext,
            cfg.fileProviderReadUri,
            cfg.fileProviderWriteUri,
        )
        _uiState.update {
            it.copy(
                config = StorageConfiguration(
                    mediaPermissionState = StoragePermissionHelper.inspectMediaPermission(appContext),
                    mountMode = cfg.mountMode,
                ),
                lastExecution = null,
                lastError = null,
                statusMessage = "Reset all URI selections and permissions",
            )
        }
    }

    fun runProbeSuite() {
        if (_uiState.value.isRunning) return
        refreshPermissions()
        val cfg = _uiState.value.config
        _uiState.update { it.copy(isRunning = true, lastError = null, statusMessage = "Running WASI 0.3 probes…") }
        viewModelScope.launch(Dispatchers.IO) {
            val result = runCatching { WasiProbeRunner.executeSuite(appContext, cfg) }
            _uiState.update { state ->
                result.fold(
                    onSuccess = { exec ->
                        state.copy(
                            isRunning = false,
                            lastExecution = exec,
                            statusMessage = "Completed ${exec.reports.size} mount probe suites",
                        )
                    },
                    onFailure = { err ->
                        state.copy(
                            isRunning = false,
                            lastError = err.stackTraceToString(),
                            statusMessage = "Probe failed: ${err.message}",
                        )
                    },
                )
            }
        }
    }
}
