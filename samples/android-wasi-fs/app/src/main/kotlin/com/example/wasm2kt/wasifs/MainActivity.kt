package com.example.wasm2kt.wasifs

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.getValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle

class MainActivity : ComponentActivity() {
    private val viewModel: WasiFsViewModel by viewModels()

    private val requestMediaPermissionsLauncher =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
            viewModel.refreshPermissions()
        }

    private val pickSingleMediaLauncher =
        registerForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
            viewModel.onPhotoPickerResult(listOfNotNull(uri))
        }

    private val pickMultipleMediaLauncher =
        registerForActivityResult(ActivityResultContracts.PickMultipleVisualMedia()) { uris ->
            viewModel.onPhotoPickerResult(uris)
        }

    private val openDocumentLauncher =
        registerForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
            viewModel.onSafDocumentsPicked(uris)
        }

    private val createDocumentLauncher =
        registerForActivityResult(ActivityResultContracts.CreateDocument("text/plain")) { uri ->
            viewModel.onSafDocumentCreated(uri)
        }

    private val openDocumentTreeLauncher =
        registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
            viewModel.onSafTreePicked(uri)
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        viewModel.handleIncomingSharedIntent(intent)

        setContent {
            MaterialTheme {
                val state by viewModel.uiState.collectAsStateWithLifecycle()
                WasiFsScreen(
                    state = state,
                    onRequestMediaPermissions = {
                        requestMediaPermissionsLauncher.launch(StoragePermissionHelper.requiredRuntimePermissions())
                    },
                    onPickSinglePhoto = {
                        pickSingleMediaLauncher.launch(
                            PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageAndVideo),
                        )
                    },
                    onPickMultiplePhotos = {
                        pickMultipleMediaLauncher.launch(
                            PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageAndVideo),
                        )
                    },
                    onOpenSafDocument = { openDocumentLauncher.launch(arrayOf("*/*")) },
                    onCreateSafDocument = { createDocumentLauncher.launch("wasi_saf_probe.txt") },
                    onOpenSafTree = { openDocumentTreeLauncher.launch(null) },
                    onReleaseSafTree = { viewModel.releaseSafTreePermission() },
                    onIssueFileProvider = {
                        val (_, rwUri) = viewModel.prepareSelfFileProviderUris()
                        startActivity(SelfFileProviderHelper.buildSelfShareIntent(this, rwUri, writable = true))
                    },
                    onRevokeFileProvider = { viewModel.revokeFileProviderUris() },
                    onResetAll = { viewModel.resetAllSelections() },
                    onToggleMountMode = { mode -> viewModel.setMountMode(mode) },
                    onRunSuite = { viewModel.runProbeSuite() },
                )
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        viewModel.handleIncomingSharedIntent(intent)
    }

    override fun onResume() {
        super.onResume()
        viewModel.refreshPermissions()
    }
}
