package com.yagoto12.movieapp.distributed

import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Log
import androidx.core.content.ContextCompat
import com.yagoto12.movieapp.interpolation.FrameInterpolator
import com.yagoto12.movieapp.interpolation.InterpolatorFactory
import com.yagoto12.movieapp.nearby.NearbyConnectionManager
import com.yagoto12.movieapp.nearby.NearbyMessage
import com.yagoto12.movieapp.service.InterpolationForegroundService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream

data class WorkerRuntimeState(
    val isBusy: Boolean = false,
    val completedFrames: Int = 0,
    val lastTaskId: String? = null,
    val lastElapsedMs: Long = 0L,
    val averageMsPerFrame: Long = 0L,
    val hostSyncPhase: String = "親機からのジョブ待機中",
    val hostSyncCompleted: Int = 0,
    val hostSyncTotal: Int = 0,
    val hostSyncHostDone: Int = 0,
    val hostSyncWorkerDone: Int = 0,
    val hostSyncTargetFps: Int = 60,
    val availableRamMb: Long = 0L,
    val totalRamMb: Long = 0L
)

/**
 * Lightweight Worker processor designed for 4GB RAM sub-Android devices.
 * Enforces strict Batch Size = 1 via a [Mutex], never decodes or encodes MP4 files,
 * and aggressively recycles Bitmaps and deletes temporary cache files after every single pair.
 */
class WorkerProcessor(
    private val context: Context,
    private val nearby: NearbyConnectionManager
) {
    private val _state = MutableStateFlow(refreshRamMetrics(WorkerRuntimeState()))
    val state: StateFlow<WorkerRuntimeState> = _state.asStateFlow()

    // Strict Batch Size = 1 lock to guarantee zero OOM on 4GB RAM Worker devices
    private val batchOneMutex = Mutex()
    private val txDir = File(context.cacheDir, "worker_tx").apply { mkdirs() }

    private var cachedEngineId: String? = null
    private var cachedInterpolator: FrameInterpolator? = null
    private var cumulativeElapsedMs: Long = 0L

    fun updateFromHostSync(sync: NearbyMessage.ProgressSync) {
        _state.value = refreshRamMetrics(
            _state.value.copy(
                hostSyncPhase = sync.phase,
                hostSyncCompleted = sync.completedTasks,
                hostSyncTotal = sync.totalTasks,
                hostSyncHostDone = sync.hostCompleted,
                hostSyncWorkerDone = sync.workerCompleted,
                hostSyncTargetFps = sync.targetFps
            )
        )
    }

    fun onJobControl(control: NearbyMessage.JobControl) {
        when (control.action) {
            NearbyMessage.ACTION_START -> {
                cumulativeElapsedMs = 0L
                _state.value = refreshRamMetrics(
                    WorkerRuntimeState(
                        hostSyncPhase = "分散処理開始 (${control.detail})"
                    )
                )
                updateForegroundNotification("Worker 稼働中 (Batch=1)", "親機からフレームペアを受信中...", 0, 100, true)
            }
            NearbyMessage.ACTION_COMPLETE -> {
                _state.value = refreshRamMetrics(
                    _state.value.copy(
                        isBusy = false,
                        hostSyncPhase = "ジョブ完了: ${control.detail}"
                    )
                )
                stopForegroundNotification()
            }
            NearbyMessage.ACTION_CANCEL -> {
                _state.value = refreshRamMetrics(
                    _state.value.copy(
                        isBusy = false,
                        hostSyncPhase = "親機によりキャンセルされました"
                    )
                )
                stopForegroundNotification()
            }
        }
    }

    suspend fun handleFramePairRequest(req: NearbyMessage.FramePairHeader) = batchOneMutex.withLock {
        val startMs = System.currentTimeMillis()
        _state.value = refreshRamMetrics(
            _state.value.copy(
                isBusy = true,
                lastTaskId = req.taskId
            )
        )

        var fileA: File? = null
        var fileB: File? = null
        var outFile: File? = null
        var bmpA: Bitmap? = null
        var bmpB: Bitmap? = null
        var bmpOut: Bitmap? = null

        try {
            fileA = nearby.awaitReceivedFile(req.payloadIdA, 20_000L)
            fileB = nearby.awaitReceivedFile(req.payloadIdB, 20_000L)

            val decodeOpts = BitmapFactory.Options().apply {
                inPreferredConfig = Bitmap.Config.ARGB_8888
            }
            bmpA = BitmapFactory.decodeFile(fileA.absolutePath, decodeOpts)
            bmpB = BitmapFactory.decodeFile(fileB.absolutePath, decodeOpts)
            require(bmpA != null && bmpB != null) { "受信画像のデコードに失敗しました" }

            val interpolator = getOrCreateInterpolator(req.engineId)
            bmpOut = interpolator.interpolate(bmpA, bmpB, req.t)

            // Free input Bitmaps immediately before compressing output
            bmpA.recycle()
            bmpA = null
            bmpB.recycle()
            bmpB = null

            outFile = File(txDir, "res_${req.taskId}.jpg")
            withContext(Dispatchers.IO) {
                FileOutputStream(outFile).use { fos ->
                    bmpOut!!.compress(Bitmap.CompressFormat.JPEG, 92, fos)
                }
            }
            bmpOut.recycle()
            bmpOut = null

            val elapsed = System.currentTimeMillis() - startMs
            val resultPayloadId = nearby.sendFile(outFile)
            nearby.sendMessage(
                NearbyMessage.FrameResultHeader(
                    taskId = req.taskId,
                    pairIndex = req.pairIndex,
                    subIndex = req.subIndex,
                    payloadIdResult = resultPayloadId,
                    elapsedMs = elapsed,
                    isTest = req.isTest
                )
            )

            val newCount = _state.value.completedFrames + 1
            cumulativeElapsedMs += elapsed
            _state.value = refreshRamMetrics(
                _state.value.copy(
                    isBusy = false,
                    completedFrames = newCount,
                    lastElapsedMs = elapsed,
                    averageMsPerFrame = cumulativeElapsedMs / newCount.coerceAtLeast(1)
                )
            )

            if (!req.isTest) {
                updateForegroundNotification(
                    "Worker 稼働中 (Batch=1)",
                    "補間完了: $newCount 枚 (${elapsed}ms/枚)",
                    _state.value.hostSyncCompleted,
                    _state.value.hostSyncTotal.coerceAtLeast(1),
                    _state.value.hostSyncTotal == 0
                )
            }
        } catch (t: Throwable) {
            Log.e(TAG, "Worker failed task ${req.taskId}", t)
            _state.value = refreshRamMetrics(_state.value.copy(isBusy = false))
        } finally {
            bmpA?.recycle()
            bmpB?.recycle()
            bmpOut?.recycle()
            runCatching { fileA?.delete() }
            runCatching { fileB?.delete() }
            // Keep tx file briefly? Nearby copies/reads asynchronously; cleanup old tx files except recent 3
            pruneOldTxFiles()
        }
    }

    fun getMemorySnapshotMb(): Pair<Long, Long> {
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        val info = ActivityManager.MemoryInfo()
        am.getMemoryInfo(info)
        return (info.availMem / (1024L * 1024L)) to (info.totalMem / (1024L * 1024L))
    }

    fun release() {
        cachedInterpolator?.close()
        cachedInterpolator = null
        cachedEngineId = null
        txDir.listFiles()?.forEach { it.delete() }
        stopForegroundNotification()
    }

    private fun getOrCreateInterpolator(engineId: String): FrameInterpolator {
        if (cachedEngineId == engineId && cachedInterpolator != null) {
            return cachedInterpolator!!
        }
        cachedInterpolator?.close()
        val created = InterpolatorFactory.createById(context, engineId)
        cachedEngineId = engineId
        cachedInterpolator = created
        return created
    }

    private fun refreshRamMetrics(base: WorkerRuntimeState): WorkerRuntimeState {
        val (avail, total) = getMemorySnapshotMb()
        return base.copy(availableRamMb = avail, totalRamMb = total)
    }

    private fun pruneOldTxFiles() {
        val files = txDir.listFiles()?.sortedByDescending { it.lastModified() } ?: return
        files.drop(4).forEach { runCatching { it.delete() } }
    }

    private fun updateForegroundNotification(
        title: String,
        text: String,
        progress: Int,
        max: Int,
        indeterminate: Boolean
    ) {
        val intent = Intent(context, InterpolationForegroundService::class.java).apply {
            action = InterpolationForegroundService.ACTION_UPDATE
            putExtra(InterpolationForegroundService.EXTRA_TITLE, title)
            putExtra(InterpolationForegroundService.EXTRA_TEXT, text)
            putExtra(InterpolationForegroundService.EXTRA_PROGRESS, progress)
            putExtra(InterpolationForegroundService.EXTRA_MAX, max)
            putExtra(InterpolationForegroundService.EXTRA_INDETERMINATE, indeterminate)
        }
        runCatching { ContextCompat.startForegroundService(context, intent) }
    }

    private fun stopForegroundNotification() {
        val intent = Intent(context, InterpolationForegroundService::class.java).apply {
            action = InterpolationForegroundService.ACTION_STOP
        }
        runCatching { context.startService(intent) }
    }

    companion object {
        private const val TAG = "WorkerProcessor"
    }
}
