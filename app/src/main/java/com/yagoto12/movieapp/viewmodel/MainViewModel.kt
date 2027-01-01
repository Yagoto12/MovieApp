package com.yagoto12.movieapp.viewmodel

import android.app.Application
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Shader
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.yagoto12.movieapp.distributed.DistributedCoordinator
import com.yagoto12.movieapp.distributed.JobProgressState
import com.yagoto12.movieapp.distributed.OutputResolution
import com.yagoto12.movieapp.distributed.TargetFps
import com.yagoto12.movieapp.distributed.WorkerProcessor
import com.yagoto12.movieapp.distributed.WorkerRuntimeState
import com.yagoto12.movieapp.interpolation.InterpolatorEngineType
import com.yagoto12.movieapp.nearby.NearbyConnectionManager
import com.yagoto12.movieapp.nearby.NearbyConnectionState
import com.yagoto12.movieapp.nearby.NearbyMessage
import com.yagoto12.movieapp.video.VideoInfo
import com.yagoto12.movieapp.video.VideoMetadataReader
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import java.io.File
import java.io.FileOutputStream

enum class DeviceRole(val title: String, val subtitle: String) {
    HOST("親機 (Host)", "動画分割・分配(65%)・再結合"),
    WORKER("子機 (Worker)", "軽量補間ワーカー (Batch=1)")
}

data class MainUiState(
    val role: DeviceRole = DeviceRole.HOST,
    val localDeviceName: String = "",
    val nearbyState: NearbyConnectionState = NearbyConnectionState(),
    val selectedVideo: VideoInfo? = null,
    val targetFps: TargetFps = TargetFps.FPS_60,
    val outputResolution: OutputResolution = OutputResolution.ORIGINAL,
    val enableUltraHdr: Boolean = false,
    val selectedEngine: InterpolatorEngineType = InterpolatorEngineType.ALPHA_BLEND,
    val jobProgress: JobProgressState = JobProgressState(),
    val workerState: WorkerRuntimeState = WorkerRuntimeState(),
    val diagnosticLog: String? = null,
    val isRunningDiagnostic: Boolean = false
)

class MainViewModel(application: Application) : AndroidViewModel(application) {

    private val nearby = NearbyConnectionManager(application)
    private val coordinator = DistributedCoordinator(application, nearby)
    private val workerProcessor = WorkerProcessor(application, nearby)

    private val roleFlow = MutableStateFlow(DeviceRole.HOST)
    private val selectedVideoFlow = MutableStateFlow<VideoInfo?>(null)
    private val targetFpsFlow = MutableStateFlow(TargetFps.FPS_60)
    private val outputResolutionFlow = MutableStateFlow(OutputResolution.ORIGINAL)
    private val ultraHdrFlow = MutableStateFlow(false)
    private val engineFlow = MutableStateFlow(InterpolatorEngineType.ALPHA_BLEND)
    private val diagnosticLogFlow = MutableStateFlow<String?>(null)
    private val runningDiagnosticFlow = MutableStateFlow(false)

    private var pendingTestDeferred: CompletableDeferred<NearbyMessage.FrameResultHeader>? = null

    private val outputConfigFlow = combine(
        targetFpsFlow,
        outputResolutionFlow,
        ultraHdrFlow,
        engineFlow
    ) { fps, res, hdr, engine ->
        OutputConfig(fps, res, hdr, engine)
    }

    private val coreSelectionFlow = combine(
        roleFlow,
        selectedVideoFlow,
        outputConfigFlow,
        diagnosticLogFlow
    ) { role, video, config, diag ->
        CoreSelection(role, video, config, diag)
    }

    val uiState: StateFlow<MainUiState> = combine(
        coreSelectionFlow,
        nearby.state,
        coordinator.progress,
        workerProcessor.state,
        runningDiagnosticFlow
    ) { core, nearbyState, jobProgress, workerState, isDiag ->
        MainUiState(
            role = core.role,
            localDeviceName = nearby.localDeviceName,
            nearbyState = nearbyState,
            selectedVideo = core.video,
            targetFps = core.config.fps,
            outputResolution = core.config.resolution,
            enableUltraHdr = core.config.ultraHdr,
            selectedEngine = core.config.engine,
            jobProgress = jobProgress,
            workerState = workerState,
            diagnosticLog = core.diagLog,
            isRunningDiagnostic = isDiag
        )
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000),
        initialValue = MainUiState(localDeviceName = nearby.localDeviceName)
    )

    init {
        observeNearbyMessages()
        observeNearbyDisconnects()
    }

    private fun observeNearbyMessages() {
        viewModelScope.launch {
            nearby.messages.collect { event ->
                when (val msg = event.message) {
                    is NearbyMessage.Ping -> {
                        val (avail, total) = workerProcessor.getMemorySnapshotMb()
                        nearby.sendMessage(
                            NearbyMessage.Pong(
                                originalTimestampMs = msg.timestampMs,
                                responderName = nearby.localDeviceName,
                                availableRamMb = avail,
                                totalRamMb = total
                            )
                        )
                        diagnosticLogFlow.value = "${msg.senderName} から Ping を受信し応答しました"
                    }
                    is NearbyMessage.Pong -> {
                        val rtt = (System.currentTimeMillis() - msg.originalTimestampMs).coerceAtLeast(1L)
                        nearby.updatePeerDiagnostics(rtt, msg.availableRamMb, msg.totalRamMb)
                        diagnosticLogFlow.value =
                            "Ping 応答成功: RTT ${rtt}ms / 相手RAM 空き ${msg.availableRamMb}MB (計 ${msg.totalRamMb}MB)"
                    }
                    is NearbyMessage.FramePairHeader -> {
                        // Worker receives frame pair request (real or test)
                        launch(Dispatchers.IO) {
                            workerProcessor.handleFramePairRequest(msg)
                        }
                    }
                    is NearbyMessage.FrameResultHeader -> {
                        if (msg.isTest) {
                            pendingTestDeferred?.complete(msg)
                        } else {
                            coordinator.onFrameResultHeader(msg)
                        }
                    }
                    is NearbyMessage.ProgressSync -> {
                        workerProcessor.updateFromHostSync(msg)
                    }
                    is NearbyMessage.JobControl -> {
                        workerProcessor.onJobControl(msg)
                    }
                }
            }
        }
    }

    private fun observeNearbyDisconnects() {
        viewModelScope.launch {
            nearby.disconnectEvents.collect {
                coordinator.onWorkerDisconnected()
                pendingTestDeferred?.completeExceptionally(IllegalStateException("切断されました"))
                diagnosticLogFlow.value = "相手端末が切断されました（処理中の場合は親機が自動フォールバックします）"
            }
        }
    }

    fun selectRole(role: DeviceRole) {
        if (coordinator.progress.value.isRunning) return
        if (roleFlow.value != role) {
            nearby.stopAll()
            roleFlow.value = role
            diagnosticLogFlow.value = null
        }
    }

    fun startNearbyConnection() {
        when (roleFlow.value) {
            DeviceRole.HOST -> nearby.startAdvertising()
            DeviceRole.WORKER -> nearby.startDiscovery()
        }
    }

    fun stopNearbyConnection() {
        nearby.stopAll()
    }

    fun selectTargetFps(fps: TargetFps) {
        if (!coordinator.progress.value.isRunning) {
            targetFpsFlow.value = fps
        }
    }

    fun selectOutputResolution(resolution: OutputResolution) {
        if (!coordinator.progress.value.isRunning) {
            outputResolutionFlow.value = resolution
        }
    }

    fun setUltraHdrEnabled(enabled: Boolean) {
        if (!coordinator.progress.value.isRunning) {
            ultraHdrFlow.value = enabled
        }
    }

    fun selectEngine(engine: InterpolatorEngineType) {
        if (!coordinator.progress.value.isRunning) {
            engineFlow.value = engine
        }
    }

    fun onVideoSelected(uri: Uri) {
        viewModelScope.launch(Dispatchers.IO) {
            val info = runCatching {
                VideoMetadataReader.read(getApplication(), uri)
            }.getOrNull()
            selectedVideoFlow.value = info
            if (info == null) {
                diagnosticLogFlow.value = "動画情報の読み取りに失敗しました"
            } else {
                coordinator.resetState()
                diagnosticLogFlow.value = null
            }
        }
    }

    fun sendPingTest() {
        if (!nearby.isConnected) return
        viewModelScope.launch {
            diagnosticLogFlow.value = "Ping 送信中..."
            nearby.sendMessage(
                NearbyMessage.Ping(
                    timestampMs = System.currentTimeMillis(),
                    senderName = nearby.localDeviceName
                )
            )
        }
    }

    fun sendDummyImagePairTest() {
        if (!nearby.isConnected || runningDiagnosticFlow.value) return
        viewModelScope.launch(Dispatchers.IO) {
            runningDiagnosticFlow.value = true
            diagnosticLogFlow.value = "ダミー画像ペア (320×180 × 2枚) を子機へ送信テスト中..."
            val cacheDir = File(getApplication<Application>().cacheDir, "diag_test").apply { mkdirs() }
            val fileA = File(cacheDir, "dummy_a.jpg")
            val fileB = File(cacheDir, "dummy_b.jpg")
            try {
                createGradientImage(fileA, Color.rgb(67, 56, 202), Color.rgb(14, 165, 233))
                createGradientImage(fileB, Color.rgb(219, 39, 119), Color.rgb(245, 158, 11))

                val start = System.currentTimeMillis()
                val deferred = CompletableDeferred<NearbyMessage.FrameResultHeader>()
                pendingTestDeferred = deferred

                val idA = nearby.sendFile(fileA)
                val idB = nearby.sendFile(fileB)
                val sent = nearby.sendMessage(
                    NearbyMessage.FramePairHeader(
                        taskId = "test_${start}",
                        pairIndex = 0,
                        subIndex = 1,
                        t = 0.5f,
                        payloadIdA = idA,
                        payloadIdB = idB,
                        engineId = engineFlow.value.id,
                        isTest = true
                    )
                )
                require(sent) { "送信に失敗しました" }

                val resHeader = withTimeout(15_000L) { deferred.await() }
                val resFile = nearby.awaitReceivedFile(resHeader.payloadIdResult, 15_000L)
                val sizeKb = resFile.length() / 1024
                val roundTripMs = System.currentTimeMillis() - start
                resFile.delete()

                diagnosticLogFlow.value =
                    "ダミー画像ペア往復成功！ 往復 ${roundTripMs}ms (子機補間 ${resHeader.elapsedMs}ms / 受信 ${sizeKb}KB)"
            } catch (t: Throwable) {
                diagnosticLogFlow.value = "ダミー画像テスト失敗: ${t.localizedMessage}"
            } finally {
                pendingTestDeferred = null
                fileA.delete()
                fileB.delete()
                runningDiagnosticFlow.value = false
            }
        }
    }

    fun startDistributedInterpolation() {
        val video = selectedVideoFlow.value ?: return
        coordinator.startJob(
            scope = viewModelScope,
            videoInfo = video,
            targetFps = targetFpsFlow.value,
            engineType = engineFlow.value,
            outputResolution = outputResolutionFlow.value,
            enableUltraHdr = ultraHdrFlow.value
        )
    }

    fun cancelInterpolation() {
        coordinator.cancelJob()
    }

    private fun createGradientImage(dest: File, startColor: Int, endColor: Int) {
        val bmp = Bitmap.createBitmap(320, 180, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        val paint = Paint().apply {
            shader = LinearGradient(0f, 0f, 320f, 180f, startColor, endColor, Shader.TileMode.CLAMP)
        }
        canvas.drawRect(0f, 0f, 320f, 180f, paint)
        withContextCatching {
            FileOutputStream(dest).use { fos ->
                bmp.compress(Bitmap.CompressFormat.JPEG, 90, fos)
            }
        }
        bmp.recycle()
    }

    private inline fun withContextCatching(block: () -> Unit) {
        runCatching(block)
    }

    override fun onCleared() {
        super.onCleared()
        coordinator.cancelJob()
        workerProcessor.release()
        nearby.stopAll()
    }

    private data class OutputConfig(
        val fps: TargetFps,
        val resolution: OutputResolution,
        val ultraHdr: Boolean,
        val engine: InterpolatorEngineType
    )

    private data class CoreSelection(
        val role: DeviceRole,
        val video: VideoInfo?,
        val config: OutputConfig,
        val diagLog: String?
    )
}
