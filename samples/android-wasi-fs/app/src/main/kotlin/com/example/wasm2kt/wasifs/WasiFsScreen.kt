package com.example.wasm2kt.wasifs

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import com.example.wasm2kt.wasifs.probe.exports.example.wasi_fs_probe.probe.CheckOutcome
import com.example.wasm2kt.wasifs.probe.exports.example.wasi_fs_probe.probe.CheckResult
import com.example.wasm2kt.wasifs.probe.exports.example.wasi_fs_probe.probe.MountSuiteReport

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun WasiFsScreen(
    state: WasiFsUiState,
    onRequestMediaPermissions: () -> Unit,
    onPickSinglePhoto: () -> Unit,
    onPickMultiplePhotos: () -> Unit,
    onOpenSafDocument: () -> Unit,
    onCreateSafDocument: () -> Unit,
    onOpenSafTree: () -> Unit,
    onReleaseSafTree: () -> Unit,
    onIssueFileProvider: () -> Unit,
    onRevokeFileProvider: () -> Unit,
    onResetAll: () -> Unit,
    onToggleMountMode: (MountMode) -> Unit,
    onRunSuite: () -> Unit,
) {
    Scaffold(
        topBar = {
            TopAppBar(title = { Text("WASI 0.3 Filesystem Probe") })
        },
    ) { innerPadding ->
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .padding(horizontal = 16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            item {
                Card(modifier = Modifier.fillMaxWidth()) {
                    Column(
                        modifier = Modifier.padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Text("Mode & Execution", style = MaterialTheme.typography.titleMedium)
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    if (state.config.mountMode == MountMode.PRE_GATE) {
                                        "Pre-gate capability filtering"
                                    } else {
                                        "Forced mount error-code probing"
                                    },
                                    style = MaterialTheme.typography.bodyLarge,
                                )
                                Text(
                                    state.statusMessage,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            Switch(
                                checked = state.config.mountMode == MountMode.FORCED,
                                onCheckedChange = { forced ->
                                    onToggleMountMode(if (forced) MountMode.FORCED else MountMode.PRE_GATE)
                                },
                            )
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Button(
                                onClick = onRunSuite,
                                enabled = !state.isRunning,
                            ) {
                                Text(if (state.isRunning) "Running…" else "Run Probe Suite")
                            }
                            OutlinedButton(onClick = onResetAll) {
                                Text("Reset All")
                            }
                        }
                    }
                }
            }

            item {
                Card(modifier = Modifier.fillMaxWidth()) {
                    Column(
                        modifier = Modifier.padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Text("Permissions & Providers", style = MaterialTheme.typography.titleMedium)
                        Text(
                            "Media permission: ${state.config.mediaPermissionState.name}",
                            style = MaterialTheme.typography.bodyMedium,
                        )
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            OutlinedButton(onClick = onRequestMediaPermissions) {
                                Text("Request Media Perm")
                            }
                            OutlinedButton(onClick = onPickSinglePhoto) {
                                Text("Photo Picker (1)")
                            }
                            OutlinedButton(onClick = onPickMultiplePhotos) {
                                Text("Photo Picker (Multi)")
                            }
                            OutlinedButton(onClick = onOpenSafDocument) {
                                Text("SAF OpenDoc")
                            }
                            OutlinedButton(onClick = onCreateSafDocument) {
                                Text("SAF CreateDoc")
                            }
                            OutlinedButton(onClick = onOpenSafTree) {
                                Text("SAF Tree")
                            }
                            OutlinedButton(
                                onClick = onReleaseSafTree,
                                enabled = state.config.safTreeUri != null && state.config.safTreePersisted,
                            ) {
                                Text("Revoke SAF Tree")
                            }
                            OutlinedButton(onClick = onIssueFileProvider) {
                                Text("Self FileProvider")
                            }
                            OutlinedButton(
                                onClick = onRevokeFileProvider,
                                enabled = state.config.fileProviderReadUri != null || state.config.fileProviderWriteUri != null,
                            ) {
                                Text("Revoke FileProvider")
                            }
                        }
                        Text(
                            "Photo=${state.config.photoPickerUris.size}, " +
                                "SafDocs=${state.config.safDocumentUris.size}, " +
                                "SafTree=${if (state.config.safTreeUri != null) (if (state.config.safTreePersisted) "persisted" else "revoked") else "none"}, " +
                                "FileProvider=${state.config.fileProviderWriteUri != null}",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }

            state.lastError?.let { err ->
                item {
                    Card(
                        modifier = Modifier.fillMaxWidth(),
                        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.errorContainer),
                    ) {
                        Text(
                            text = err,
                            modifier = Modifier.padding(12.dp),
                            style = MaterialTheme.typography.bodySmall,
                            fontFamily = FontFamily.Monospace,
                        )
                    }
                }
            }

            state.lastExecution?.let { exec ->
                item {
                    SummaryBanner(exec)
                }
                items(exec.reports, key = { it.guestPath }) { report ->
                    MountReportCard(report)
                }
            }

            item { Spacer(modifier = Modifier.height(16.dp)) }
        }
    }
}

@Composable
private fun SummaryBanner(exec: ProbeSuiteExecution) {
    val allChecks = exec.reports.flatMap { it.checks }
    val passed = allChecks.count { it.outcome == CheckOutcome.PASSED }
    val expectedErr = allChecks.count { it.outcome == CheckOutcome.EXPECTED_ERROR }
    val failed = allChecks.count { it.outcome == CheckOutcome.FAILED }
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Text("Summary (${exec.mode.name})", style = MaterialTheme.typography.titleMedium)
            Text(
                "Preopens: ${exec.preopenedMounts.size} | Suites: ${exec.reports.size} | " +
                    "Passed: $passed | ExpectedErr: $expectedErr | Failed: $failed",
                style = MaterialTheme.typography.bodyMedium,
            )
            Text(
                "Compressed asset offset seek: ${exec.compressedAssetSeekError ?: "OK"} | " +
                    "Uncompressed asset offset bytes: ${exec.uncompressedAssetOffsetBytes?.size ?: 0}",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            exec.roUriWriteError?.let { err ->
                Text(
                    "RO URI write mismatch error: $err",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

@Composable
private fun MountReportCard(report: MountSuiteReport) {
    val failedCount = report.checks.count { it.outcome == CheckOutcome.FAILED }
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = if (failedCount > 0) {
            CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.errorContainer)
        } else {
            CardDefaults.cardColors()
        },
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    report.guestPath,
                    style = MaterialTheme.typography.titleSmall,
                    fontFamily = FontFamily.Monospace,
                )
                FilterChip(
                    selected = failedCount == 0,
                    onClick = {},
                    label = { Text("${report.capability.name} (${report.checks.size})") },
                )
            }
            HorizontalDivider()
            for (check in report.checks) {
                CheckRow(check)
            }
        }
    }
}

@Composable
private fun CheckRow(check: CheckResult) {
    val badge = when (check.outcome) {
        CheckOutcome.PASSED -> "PASS"
        CheckOutcome.EXPECTED_ERROR -> "ERR_OK"
        CheckOutcome.FAILED -> "FAIL"
    }
    Column(modifier = Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text(
                "[$badge] ${check.category.name}: ${check.title}",
                style = MaterialTheme.typography.bodySmall,
                modifier = Modifier.weight(1f),
            )
            check.error?.let { err ->
                Text(
                    err.toString(),
                    style = MaterialTheme.typography.labelSmall,
                    fontFamily = FontFamily.Monospace,
                )
            }
        }
        Text(
            check.detail,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}
