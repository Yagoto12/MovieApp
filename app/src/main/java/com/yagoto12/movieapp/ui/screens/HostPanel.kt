package com.yagoto12.movieapp.ui.screens

import android.content.Context
import android.content.Intent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Devices
import androidx.compose.material.icons.rounded.Hd
import androidx.compose.material.icons.rounded.HdrStrong
import androidx.compose.material.icons.rounded.Movie
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Radar
import androidx.compose.material.icons.rounded.Share
import androidx.compose.material.icons.rounded.Speed
import androidx.compose.material.icons.rounded.Sync
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearWavyProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import com.yagoto12.movieapp.distributed.JobPhase
import com.yagoto12.movieapp.distributed.OutputResolution
import com.yagoto12.movieapp.distributed.TargetFps
import com.yagoto12.movieapp.interpolation.InterpolatorEngineType
import com.yagoto12.movieapp.nearby.NearbyConnectionStatus
import com.yagoto12.movieapp.viewmodel.MainUiState
import java.io.File
import kotlin.math.roundToInt

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun HostPanel(
    state: MainUiState,
    onPickVideo: () -> Unit,
    onSelectFps: (TargetFps) -> Unit,
    onSelectResolution: (OutputResolution) -> Unit,
    onToggleUltraHdr: (Boolean) -> Unit,
    onSelectEngine: (InterpolatorEngineType) -> Unit,
    onStartNearby: () -> Unit,
    onStopNearby: () -> Unit,
    onSendPing: () -> Unit,
    onSendDummyPair: () -> Unit,
    onStartJob: () -> Unit,
    onCancelJob: () -> Unit
) {
    val context = LocalContext.current
    val nearby = state.nearbyState
    val job = state.jobProgress
    val isConnected = nearby.status == NearbyConnectionStatus.CONNECTED

    Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
        // 1. Nearby P2P_STAR Host Connection Card
        Card(
            shape = RoundedCornerShape(28.dp),
            colors = CardDefaults.cardColors(
                containerColor = if (isConnected) {
                    MaterialTheme.colorScheme.primaryContainer
                } else {
                    MaterialTheme.colorScheme.surfaceContainerHigh
                }
            )
        ) {
            Column(
                modifier = Modifier.padding(20.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Surface(
                            shape = CircleShape,
                            color = if (isConnected) {
                                MaterialTheme.colorScheme.primary
                            } else {
                                MaterialTheme.colorScheme.secondaryContainer
                            },
                            modifier = Modifier.size(40.dp)
                        ) {
                            Box(contentAlignment = Alignment.Center) {
                                Icon(
                                    imageVector = if (isConnected) Icons.Rounded.Devices else Icons.Rounded.Radar,
                                    contentDescription = null,
                                    tint = if (isConnected) {
                                        MaterialTheme.colorScheme.onPrimary
                                    } else {
                                        MaterialTheme.colorScheme.onSecondaryContainer
                                    }
                                )
                            }
                        }
                        Spacer(Modifier.width(12.dp))
                        Column {
                            Text(
                                text = if (isConnected) "子機とローカル連携中" else "子機 (Worker) を待機",
                                style = MaterialTheme.typography.titleLarge
                            )
                            Text(
                                text = nearby.statusMessage,
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                }

                if (isConnected) {
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        nearby.lastRttMs?.let { rtt ->
                            AssistChip(
                                onClick = onSendPing,
                                label = { Text("RTT ${rtt}ms") }
                            )
                        }
                        nearby.peerAvailableRamMb?.let { avail ->
                            AssistChip(
                                onClick = {},
                                label = { Text("子機空きRAM ${avail}MB") }
                            )
                        }
                    }
                }

                Row(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    if (nearby.status == NearbyConnectionStatus.IDLE || nearby.status == NearbyConnectionStatus.ERROR) {
                        Button(
                            onClick = onStartNearby,
                            shape = RoundedCornerShape(18.dp),
                            modifier = Modifier.weight(1f)
                        ) {
                            Icon(Icons.Rounded.Radar, contentDescription = null)
                            Spacer(Modifier.width(8.dp))
                            Text("子機の接続を待機")
                        }
                    } else {
                        OutlinedButton(
                            onClick = onStopNearby,
                            shape = RoundedCornerShape(18.dp),
                            enabled = !job.isRunning,
                            modifier = Modifier.weight(1f)
                        ) {
                            Icon(Icons.Rounded.Close, contentDescription = null)
                            Spacer(Modifier.width(6.dp))
                            Text(if (isConnected) "切断" else "待機を停止")
                        }
                    }

                    if (isConnected) {
                        FilledTonalButton(
                            onClick = onSendPing,
                            shape = RoundedCornerShape(18.dp)
                        ) {
                            Text("Ping")
                        }
                    }
                }

                if (isConnected) {
                    FilledTonalButton(
                        onClick = onSendDummyPair,
                        enabled = !state.isRunningDiagnostic && !job.isRunning,
                        shape = RoundedCornerShape(18.dp),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Icon(Icons.Rounded.Sync, contentDescription = null)
                        Spacer(Modifier.width(8.dp))
                        Text(
                            if (state.isRunningDiagnostic) "ダミー画像ペア往復テスト中..."
                            else "ダミー画像ペア送受信テスト (Batch=1)"
                        )
                    }
                }

                state.diagnosticLog?.let { log ->
                    Surface(
                        shape = RoundedCornerShape(14.dp),
                        color = MaterialTheme.colorScheme.surface.copy(alpha = 0.7f),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text(
                            text = log,
                            style = MaterialTheme.typography.bodyMedium,
                            modifier = Modifier.padding(12.dp)
                        )
                    }
                }
            }
        }

        // 2. Video Picker & Output Settings Card
        Card(
            shape = RoundedCornerShape(28.dp),
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer)
        ) {
            Column(
                modifier = Modifier.padding(20.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp)
            ) {
                Text("入力動画 & 補間設定", style = MaterialTheme.typography.titleLarge)

                FilledTonalButton(
                    onClick = onPickVideo,
                    enabled = !job.isRunning,
                    shape = RoundedCornerShape(18.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Icon(Icons.Rounded.Movie, contentDescription = null)
                    Spacer(Modifier.width(8.dp))
                    Text(
                        text = state.selectedVideo?.displayName ?: "MP4動画を選択 (360p〜1080p / 30FPS)",
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }

                state.selectedVideo?.let { video ->
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        InfoPill(video.resolutionLabel)
                        InfoPill("${video.sourceFps.roundToInt()} FPS → ${state.targetFps.label}")
                        InfoPill("${String.format("%.1f", video.durationMs / 1000.0)}秒")
                        InfoPill(if (video.hasAudio) "音声: 無劣化保持" else "音声なし")
                    }
                }

                // Target FPS selector
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(
                        "ターゲットフレームレート",
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        TargetFps.entries.forEach { fps ->
                            FilterChip(
                                selected = state.targetFps == fps,
                                onClick = { onSelectFps(fps) },
                                enabled = !job.isRunning,
                                leadingIcon = {
                                    Icon(Icons.Rounded.Speed, contentDescription = null, modifier = Modifier.size(18.dp))
                                },
                                label = { Text("${fps.label} (${fps.badge})") }
                            )
                        }
                    }
                }

                // Output Resolution Upscaling (1080p -> WQHD / 4K via GPU CAS shader)
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(
                        "出力解像度アップスケール (GPU CAS)",
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        OutputResolution.entries.forEach { res ->
                            FilterChip(
                                selected = state.outputResolution == res,
                                onClick = { onSelectResolution(res) },
                                enabled = !job.isRunning,
                                leadingIcon = {
                                    Icon(Icons.Rounded.Hd, contentDescription = null, modifier = Modifier.size(16.dp))
                                },
                                label = { Text(res.label) }
                            )
                        }
                    }
                    state.selectedVideo?.let { v ->
                        val (tw, th) = state.outputResolution.computeDimensions(v.width, v.height)
                        if (tw != v.width || th != v.height) {
                            Text(
                                text = "出力サイズ: ${v.width}×${v.height} → ${tw}×${th} (GPU シャープニング補間)",
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.primary
                            )
                        }
                    }
                }

                // Ultra HDR (10-bit HEVC / BT.2020 HLG) Toggle
                Surface(
                    shape = RoundedCornerShape(18.dp),
                    color = if (state.enableUltraHdr) {
                        MaterialTheme.colorScheme.tertiaryContainer
                    } else {
                        MaterialTheme.colorScheme.surfaceContainerHigh
                    },
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 14.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier.weight(1f)
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.HdrStrong,
                                contentDescription = null,
                                tint = if (state.enableUltraHdr) {
                                    MaterialTheme.colorScheme.onTertiaryContainer
                                } else {
                                    MaterialTheme.colorScheme.onSurfaceVariant
                                }
                            )
                            Spacer(Modifier.width(10.dp))
                            Column {
                                Text(
                                    text = "Ultra HDR 出力 (10-bit HLG / BT.2020)",
                                    style = MaterialTheme.typography.labelLarge
                                )
                                Text(
                                    text = "HEVC Main10 でハイライト輝度を拡張（Pixel Actua HDR対応）",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }
                        Spacer(Modifier.width(8.dp))
                        Switch(
                            checked = state.enableUltraHdr,
                            onCheckedChange = onToggleUltraHdr,
                            enabled = !job.isRunning
                        )
                    }
                }

                // Interpolator engine selector
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(
                        "補間エンジン (FrameInterpolator)",
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        InterpolatorEngineType.entries.forEach { engine ->
                            FilterChip(
                                selected = state.selectedEngine == engine,
                                onClick = { onSelectEngine(engine) },
                                enabled = !job.isRunning,
                                leadingIcon = {
                                    Icon(Icons.Rounded.AutoAwesome, contentDescription = null, modifier = Modifier.size(16.dp))
                                },
                                label = { Text(engine.label) }
                            )
                        }
                    }
                    Text(
                        text = state.selectedEngine.subtitle,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }

                // Start / Cancel action
                if (job.isRunning) {
                    Button(
                        onClick = onCancelJob,
                        colors = ButtonDefaults.buttonColors(
                            containerColor = MaterialTheme.colorScheme.error,
                            contentColor = MaterialTheme.colorScheme.onError
                        ),
                        shape = RoundedCornerShape(20.dp),
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(56.dp)
                    ) {
                        Icon(Icons.Rounded.Close, contentDescription = null)
                        Spacer(Modifier.width(8.dp))
                        Text("処理をキャンセル", style = MaterialTheme.typography.titleMedium)
                    }
                } else {
                    Button(
                        onClick = onStartJob,
                        enabled = state.selectedVideo != null,
                        shape = RoundedCornerShape(20.dp),
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(56.dp)
                    ) {
                        Icon(Icons.Rounded.PlayArrow, contentDescription = null)
                        Spacer(Modifier.width(8.dp))
                        Text(
                            text = if (isConnected) {
                                "2台分散で ${state.targetFps.label} 補間を開始"
                            } else {
                                "親機単独で ${state.targetFps.label} 補間を開始"
                            },
                            style = MaterialTheme.typography.titleMedium
                        )
                    }
                }
            }
        }

        // 3. Expressive Live Progress & Asymmetric Load Balance Card
        AnimatedVisibility(
            visible = job.phase != JobPhase.IDLE,
            enter = fadeIn(spring()) + expandVertically(spring(dampingRatio = Spring.DampingRatioNoBouncy)),
            exit = fadeOut() + shrinkVertically()
        ) {
            HostProgressCard(
                state = state,
                onShareOutput = { path -> shareVideoFile(context, path) }
            )
        }
    }
}

@Composable
private fun HostProgressCard(
    state: MainUiState,
    onShareOutput: (String) -> Unit
) {
    val job = state.jobProgress
    val safeTarget = job.overallProgress.takeIf { it.isFinite() }?.coerceIn(0f, 1f) ?: 0f
    val animatedProgress by animateFloatAsState(
        targetValue = safeTarget,
        animationSpec = spring(
            dampingRatio = Spring.DampingRatioNoBouncy,
            stiffness = Spring.StiffnessLow
        ),
        label = "overall_progress"
    )
    val clampedProgress = animatedProgress.takeIf { it.isFinite() }?.coerceIn(0f, 1f) ?: 0f
    val safeHostTarget = job.hostShareRatio.takeIf { it.isFinite() }?.coerceIn(0.08f, 0.92f) ?: 0.65f
    val animatedHostShare by animateFloatAsState(
        targetValue = safeHostTarget,
        animationSpec = spring(
            dampingRatio = Spring.DampingRatioNoBouncy,
            stiffness = Spring.StiffnessLow
        ),
        label = "host_share"
    )
    val clampedHostShare = animatedHostShare.takeIf { it.isFinite() }?.coerceIn(0.08f, 0.92f) ?: 0.65f

    Card(
        shape = RoundedCornerShape(28.dp),
        colors = CardDefaults.cardColors(
            containerColor = if (job.phase == JobPhase.FAILED) {
                MaterialTheme.colorScheme.errorContainer
            } else {
                MaterialTheme.colorScheme.secondaryContainer
            }
        )
    ) {
        Column(
            modifier = Modifier.padding(20.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.Bottom
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = job.phase.label,
                        style = MaterialTheme.typography.titleLarge,
                        color = if (job.phase == JobPhase.FAILED) {
                            MaterialTheme.colorScheme.onErrorContainer
                        } else {
                            MaterialTheme.colorScheme.onSecondaryContainer
                        }
                    )
                    Text(
                        text = job.statusDetail,
                        style = MaterialTheme.typography.bodyMedium,
                        color = if (job.phase == JobPhase.FAILED) {
                            MaterialTheme.colorScheme.onErrorContainer.copy(alpha = 0.9f)
                        } else {
                            MaterialTheme.colorScheme.onSecondaryContainer.copy(alpha = 0.85f)
                        }
                    )
                }
                Text(
                    text = "${(clampedProgress * 100).roundToInt()}%",
                    style = MaterialTheme.typography.displaySmall,
                    color = if (job.phase == JobPhase.FAILED) {
                        MaterialTheme.colorScheme.onErrorContainer
                    } else {
                        MaterialTheme.colorScheme.onSecondaryContainer
                    }
                )
            }

            if (job.phase != JobPhase.FAILED) {
                // Material 3 Expressive Wavy Progress Indicator
                LinearWavyProgressIndicator(
                    progress = { clampedProgress },
                    modifier = Modifier.fillMaxWidth()
                )
            } else if (!job.errorMessage.isNullOrBlank()) {
                Surface(
                    shape = RoundedCornerShape(14.dp),
                    color = MaterialTheme.colorScheme.surface.copy(alpha = 0.8f),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(
                        text = job.errorMessage,
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.padding(12.dp)
                    )
                }
            }

            // Asymmetric Load Balance Visualizer (Host ~65% vs Worker ~35%)
            val totalInterp = job.hostCompletedCount + job.workerCompletedCount
            if (totalInterp > 0 || job.phase == JobPhase.INTERPOLATING) {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Text(
                            text = "親機 (Host): ${job.hostCompletedCount} 枚 (${(job.hostShareRatio * 100).roundToInt()}%)",
                            style = MaterialTheme.typography.labelMedium,
                            fontWeight = FontWeight.Bold
                        )
                        Text(
                            text = "子機 (Worker): ${job.workerCompletedCount} 枚 (${(job.workerShareRatio * 100).roundToInt()}%)",
                            style = MaterialTheme.typography.labelMedium,
                            fontWeight = FontWeight.Bold
                        )
                    }
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(14.dp)
                            .clip(RoundedCornerShape(99.dp))
                    ) {
                        Box(
                            modifier = Modifier
                                .weight(clampedHostShare)
                                .height(14.dp)
                                .background(MaterialTheme.colorScheme.primary)
                        )
                        Box(
                            modifier = Modifier
                                .weight(1f - clampedHostShare)
                                .height(14.dp)
                                .background(MaterialTheme.colorScheme.tertiary)
                        )
                    }
                    if (job.requeuedCount > 0) {
                        Text(
                            text = "フォールバック再割当: ${job.requeuedCount} ペア（切断保護が作動）",
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.tertiary
                        )
                    }
                }
            }

            if (job.phase == JobPhase.COMPLETED && job.outputVideoPath != null) {
                Surface(
                    shape = RoundedCornerShape(16.dp),
                    color = MaterialTheme.colorScheme.surface.copy(alpha = 0.85f),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(
                        modifier = Modifier.padding(14.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Text(
                            text = "保存先: Movies/FrameLink60",
                            style = MaterialTheme.typography.labelLarge
                        )
                        Text(
                            text = File(job.outputVideoPath).name,
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Button(
                            onClick = { onShareOutput(job.outputVideoPath) },
                            shape = RoundedCornerShape(16.dp),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Icon(Icons.Rounded.Share, contentDescription = null)
                            Spacer(Modifier.width(8.dp))
                            Text("完成動画を共有 / 再生")
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun InfoPill(text: String) {
    Surface(
        shape = RoundedCornerShape(99.dp),
        color = MaterialTheme.colorScheme.surfaceContainerHighest
    ) {
        Text(
            text = text,
            style = MaterialTheme.typography.labelMedium,
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp)
        )
    }
}

private fun shareVideoFile(context: Context, filePath: String) {
    val file = File(filePath)
    if (!file.exists()) return
    val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
    val intent = Intent(Intent.ACTION_SEND).apply {
        type = "video/mp4"
        putExtra(Intent.EXTRA_STREAM, uri)
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }
    context.startActivity(Intent.createChooser(intent, "60/90FPS 動画を共有"))
}
