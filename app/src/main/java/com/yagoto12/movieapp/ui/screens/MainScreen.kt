package com.yagoto12.movieapp.ui.screens

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.BugReport
import androidx.compose.material.icons.rounded.Hub
import androidx.compose.material.icons.rounded.Memory
import androidx.compose.material.icons.rounded.Security
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.dp
import com.yagoto12.movieapp.MovieAppApplication
import com.yagoto12.movieapp.ui.permissions.PermissionHelper
import com.yagoto12.movieapp.viewmodel.DeviceRole
import com.yagoto12.movieapp.viewmodel.MainViewModel

@Composable
fun MainScreen(viewModel: MainViewModel) {
    val context = LocalContext.current
    val clipboard = LocalClipboardManager.current
    val state by viewModel.uiState.collectAsState()
    var missingPermissions by remember { mutableStateOf(PermissionHelper.missingPermissions(context)) }
    var lastCrashReport by remember { mutableStateOf(MovieAppApplication.readLastCrash(context)) }

    val permissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestMultiplePermissions()
    ) {
        missingPermissions = PermissionHelper.missingPermissions(context)
    }

    val videoPickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            runCatching {
                context.contentResolver.takePersistableUriPermission(
                    uri,
                    android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION
                )
            }
            viewModel.onVideoSelected(uri)
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .safeDrawingPadding()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 20.dp, vertical = 16.dp),
        verticalArrangement = Arrangement.spacedBy(18.dp)
    ) {
        // Bold Material 3 Expressive Header
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(
                text = "FrameLink 60",
                style = MaterialTheme.typography.displaySmall,
                color = MaterialTheme.colorScheme.onSurface
            )
            Text(
                text = "端末: ${state.localDeviceName} • オフラインP2P分散フレーム補間 (v1.1.0)",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }

        // Previous Crash Report Card (if any)
        lastCrashReport?.let { crashText ->
            Card(
                shape = RoundedCornerShape(24.dp),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.errorContainer)
            ) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(
                            imageVector = Icons.Rounded.BugReport,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onErrorContainer
                        )
                        Spacer(Modifier.width(8.dp))
                        Text(
                            text = "前回のクラッシュログ",
                            style = MaterialTheme.typography.titleMedium,
                            color = MaterialTheme.colorScheme.onErrorContainer
                        )
                    }
                    Text(
                        text = crashText.take(600),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onErrorContainer
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(
                            onClick = { clipboard.setText(AnnotatedString(crashText)) },
                            modifier = Modifier.weight(1f)
                        ) {
                            Text("コピー")
                        }
                        OutlinedButton(
                            onClick = {
                                MovieAppApplication.clearLastCrash(context)
                                lastCrashReport = null
                            },
                            modifier = Modifier.weight(1f)
                        ) {
                            Text("閉じる")
                        }
                    }
                }
            }
        }

        // One-tap Host / Worker Mode Switcher
        SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
            DeviceRole.entries.forEachIndexed { index, role ->
                SegmentedButton(
                    selected = state.role == role,
                    onClick = { viewModel.selectRole(role) },
                    enabled = !state.jobProgress.isRunning,
                    shape = SegmentedButtonDefaults.itemShape(index = index, count = DeviceRole.entries.size),
                    icon = {
                        Icon(
                            imageVector = if (role == DeviceRole.HOST) Icons.Rounded.Hub else Icons.Rounded.Memory,
                            contentDescription = null
                        )
                    }
                ) {
                    Text(role.title)
                }
            }
        }

        // Runtime Permissions Gate (Android 12-16)
        if (missingPermissions.isNotEmpty()) {
            Card(
                shape = RoundedCornerShape(24.dp),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.errorContainer)
            ) {
                Column(
                    modifier = Modifier.padding(18.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(
                            imageVector = Icons.Rounded.Security,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onErrorContainer
                        )
                        Spacer(Modifier.width(8.dp))
                        Text(
                            text = "実行時権限の許可が必要です (${missingPermissions.size}件)",
                            style = MaterialTheme.typography.titleMedium,
                            color = MaterialTheme.colorScheme.onErrorContainer
                        )
                    }
                    Text(
                        text = missingPermissions.joinToString(" / ") { PermissionHelper.humanReadableLabel(it) },
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onErrorContainer.copy(alpha = 0.85f)
                    )
                    Button(
                        onClick = { permissionLauncher.launch(PermissionHelper.requiredPermissions()) },
                        shape = RoundedCornerShape(16.dp),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text("まとめて権限を許可する")
                    }
                }
            }
        }

        // Expressive Spring Transition between Host & Worker Panels
        AnimatedContent(
            targetState = state.role,
            transitionSpec = {
                (fadeIn(spring(stiffness = Spring.StiffnessMediumLow)) +
                    scaleIn(
                        initialScale = 0.95f,
                        animationSpec = spring(
                            dampingRatio = Spring.DampingRatioMediumBouncy,
                            stiffness = Spring.StiffnessLow
                        )
                    )).togetherWith(fadeOut())
            },
            label = "role_panel_transition"
        ) { role ->
            when (role) {
                DeviceRole.HOST -> HostPanel(
                    state = state,
                    onPickVideo = { videoPickerLauncher.launch(arrayOf("video/mp4", "video/*")) },
                    onSelectFps = viewModel::selectTargetFps,
                    onSelectResolution = viewModel::selectOutputResolution,
                    onToggleUltraHdr = viewModel::setUltraHdrEnabled,
                    onSelectEngine = viewModel::selectEngine,
                    onStartNearby = viewModel::startNearbyConnection,
                    onStopNearby = viewModel::stopNearbyConnection,
                    onSendPing = viewModel::sendPingTest,
                    onSendDummyPair = viewModel::sendDummyImagePairTest,
                    onStartJob = viewModel::startDistributedInterpolation,
                    onCancelJob = viewModel::cancelInterpolation
                )
                DeviceRole.WORKER -> WorkerPanel(
                    state = state,
                    onStartDiscovery = viewModel::startNearbyConnection,
                    onStopNearby = viewModel::stopNearbyConnection
                )
            }
        }

        Spacer(Modifier.height(16.dp))
    }
}
