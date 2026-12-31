package com.yagoto12.movieapp.ui.screens

import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Memory
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material.icons.rounded.Verified
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularWavyProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearWavyProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.yagoto12.movieapp.nearby.NearbyConnectionStatus
import com.yagoto12.movieapp.viewmodel.MainUiState
import kotlin.math.roundToInt

@Composable
fun WorkerPanel(
    state: MainUiState,
    onStartDiscovery: () -> Unit,
    onStopNearby: () -> Unit
) {
    val nearby = state.nearbyState
    val worker = state.workerState
    val isConnected = nearby.status == NearbyConnectionStatus.CONNECTED

    val syncProgress by animateFloatAsState(
        targetValue = if (worker.hostSyncTotal > 0) {
            (worker.hostSyncCompleted.toFloat() / worker.hostSyncTotal).coerceIn(0f, 1f)
        } else {
            0f
        },
        animationSpec = spring(stiffness = Spring.StiffnessLow),
        label = "worker_sync_progress"
    )

    Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
        // 1. Worker Discovery & Connection Card
        Card(
            shape = RoundedCornerShape(28.dp),
            colors = CardDefaults.cardColors(
                containerColor = if (isConnected) {
                    MaterialTheme.colorScheme.tertiaryContainer
                } else {
                    MaterialTheme.colorScheme.surfaceContainerHigh
                }
            )
        ) {
            Column(
                modifier = Modifier.padding(20.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp)
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Surface(
                        shape = CircleShape,
                        color = if (isConnected) {
                            MaterialTheme.colorScheme.tertiary
                        } else {
                            MaterialTheme.colorScheme.secondaryContainer
                        },
                        modifier = Modifier.size(44.dp)
                    ) {
                        Box(contentAlignment = Alignment.Center) {
                            Icon(
                                imageVector = if (isConnected) Icons.Rounded.Verified else Icons.Rounded.Search,
                                contentDescription = null,
                                tint = if (isConnected) {
                                    MaterialTheme.colorScheme.onTertiary
                                } else {
                                    MaterialTheme.colorScheme.onSecondaryContainer
                                }
                            )
                        }
                    }
                    Spacer(Modifier.width(12.dp))
                    Column {
                        Text(
                            text = if (isConnected) "親機と接続済み" else "親機 (Host) を探索",
                            style = MaterialTheme.typography.titleLarge
                        )
                        Text(
                            text = nearby.statusMessage,
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }

                // Batch=1 Low-RAM protection badge
                Surface(
                    shape = RoundedCornerShape(16.dp),
                    color = MaterialTheme.colorScheme.surface.copy(alpha = 0.78f),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Row(
                        modifier = Modifier.padding(12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Memory,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.primary
                        )
                        Column {
                            Text(
                                text = "4GB RAM OOM防止モード (Batch Size = 1 固定)",
                                style = MaterialTheme.typography.labelLarge
                            )
                            Text(
                                text = "空きRAM: ${worker.availableRamMb}MB / 総RAM: ${worker.totalRamMb}MB • 動画デコードなし",
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                }

                if (nearby.status == NearbyConnectionStatus.IDLE || nearby.status == NearbyConnectionStatus.ERROR) {
                    Button(
                        onClick = onStartDiscovery,
                        shape = RoundedCornerShape(18.dp),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Icon(Icons.Rounded.Search, contentDescription = null)
                        Spacer(Modifier.width(8.dp))
                        Text("近くの親機を探して接続")
                    }
                } else {
                    OutlinedButton(
                        onClick = onStopNearby,
                        shape = RoundedCornerShape(18.dp),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Icon(Icons.Rounded.Close, contentDescription = null)
                        Spacer(Modifier.width(8.dp))
                        Text(if (isConnected) "接続を解除" else "探索を停止")
                    }
                }
            }
        }

        // 2. Live Worker Processing Activity Card
        Card(
            shape = RoundedCornerShape(28.dp),
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer)
        ) {
            Column(
                modifier = Modifier.padding(20.dp),
                verticalArrangement = Arrangement.spacedBy(16.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = if (worker.isBusy) "中間フレームを生成中..." else worker.hostSyncPhase,
                            style = MaterialTheme.typography.titleLarge
                        )
                        Text(
                            text = worker.lastTaskId?.let { "最新タスク: $it (${worker.lastElapsedMs}ms)" }
                                ?: "親機からフレームペアが届くと自動で処理を開始します",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    if (worker.isBusy) {
                        CircularWavyProgressIndicator(modifier = Modifier.size(44.dp))
                    }
                }

                // Big Expressive Counters
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    StatTile(
                        title = "この子機で補間",
                        value = "${worker.completedFrames}",
                        unit = "枚",
                        modifier = Modifier.weight(1f)
                    )
                    StatTile(
                        title = "平均処理時間",
                        value = if (worker.averageMsPerFrame > 0) "${worker.averageMsPerFrame}" else "--",
                        unit = "ms/枚",
                        modifier = Modifier.weight(1f)
                    )
                }

                if (worker.hostSyncTotal > 0) {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Text(
                                text = "全体進捗 (${worker.hostSyncTargetFps} FPS)",
                                style = MaterialTheme.typography.labelLarge
                            )
                            Text(
                                text = "${(syncProgress * 100).roundToInt()}% (${worker.hostSyncCompleted}/${worker.hostSyncTotal})",
                                style = MaterialTheme.typography.labelLarge
                            )
                        }
                        LinearWavyProgressIndicator(
                            progress = { syncProgress },
                            modifier = Modifier.fillMaxWidth()
                        )
                        Text(
                            text = "内訳: 親機 ${worker.hostSyncHostDone} 枚 / 子機 ${worker.hostSyncWorkerDone} 枚",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }

                state.diagnosticLog?.let { log ->
                    Surface(
                        shape = RoundedCornerShape(14.dp),
                        color = MaterialTheme.colorScheme.surfaceContainerHigh,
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
    }
}

@Composable
private fun StatTile(
    title: String,
    value: String,
    unit: String,
    modifier: Modifier = Modifier
) {
    Surface(
        shape = RoundedCornerShape(20.dp),
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        modifier = modifier
    ) {
        Column(modifier = Modifier.padding(16.dp)) {
            Text(
                text = title,
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Row(verticalAlignment = Alignment.Bottom) {
                Text(
                    text = value,
                    style = MaterialTheme.typography.headlineLarge
                )
                Spacer(Modifier.width(4.dp))
                Text(
                    text = unit,
                    style = MaterialTheme.typography.labelMedium,
                    modifier = Modifier.padding(bottom = 4.dp)
                )
            }
        }
    }
}
