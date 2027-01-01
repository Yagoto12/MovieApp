package com.yagoto12.movieapp.distributed

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.util.Log
import com.yagoto12.movieapp.interpolation.InterpolatorEngineType
import com.yagoto12.movieapp.interpolation.InterpolatorFactory
import com.yagoto12.movieapp.nearby.NearbyConnectionManager
import com.yagoto12.movieapp.nearby.NearbyMessage
import com.yagoto12.movieapp.service.InterpolationForegroundService
import com.yagoto12.movieapp.video.EncodableFrame
import com.yagoto12.movieapp.video.ExtractedFrame
import com.yagoto12.movieapp.video.VideoFrameExtractor
import com.yagoto12.movieapp.video.VideoInfo
import com.yagoto12.movieapp.video.VideoMuxerEncoder
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/**
 * Coordinates asymmetric distributed video interpolation on the Host device (Pixel 8a):
 *  - Extracts frames to disk in cacheDir (never holds all frames in RAM).
 *  - Dispatches ~65% of interpolation tasks to Host and ~35% to Worker (strictly batch=1 in-flight on Worker).
 *  - Automatically requeues Worker's in-flight task to Host if Worker disconnects or times out.
 *  - Encodes exact-PTS 60FPS/90FPS H.264 MP4 + lossless audio passthrough and updates ForegroundService.
 */
class DistributedCoordinator(
    private val context: Context,
    private val nearby: NearbyConnectionManager
) {
    private val _progress = MutableStateFlow(JobProgressState())
    val progress: StateFlow<JobProgressState> = _progress.asStateFlow()

    private val pendingRemoteResults = ConcurrentHashMap<String, CompletableDeferred<NearbyMessage.FrameResultHeader>>()
    private var currentJob: Job? = null

    fun onFrameResultHeader(header: NearbyMessage.FrameResultHeader) {
        pendingRemoteResults[header.taskId]?.complete(header)
    }

    fun onWorkerDisconnected() {
        val ex = IllegalStateException("子機との接続が切断されました")
        pendingRemoteResults.values.forEach { it.completeExceptionally(ex) }
        pendingRemoteResults.clear()
    }

    fun startJob(
        scope: CoroutineScope,
        videoInfo: VideoInfo,
        targetFps: TargetFps,
        engineType: InterpolatorEngineType,
        outputResolution: OutputResolution = OutputResolution.ORIGINAL,
        enableUltraHdr: Boolean = false
    ) {
        cancelJob()
        currentJob = scope.launch(Dispatchers.Default) {
            val startTime = System.currentTimeMillis()
            val workRoot = File(context.cacheDir, "job_${startTime}").apply { mkdirs() }
            val srcDir = File(workRoot, "src").apply { mkdirs() }
            val interpDir = File(workRoot, "interp").apply { mkdirs() }

            val interpolator = InterpolatorFactory.create(context, engineType)

            try {
                InterpolationForegroundService.start(
                    context,
                    "フレーム抽出中",
                    videoInfo.displayName,
                    0,
                    100,
                    true
                )
                _progress.value = JobProgressState(
                    phase = JobPhase.EXTRACTING,
                    totalEstimatedFrames = videoInfo.estimatedFrameCount,
                    statusDetail = "動画からフレームをキャッシュへ順次展開中...",
                    activeTargetFps = targetFps
                )

                if (nearby.isConnected) {
                    nearby.sendMessage(NearbyMessage.JobControl(NearbyMessage.ACTION_START, "${targetFps.fps}FPS"))
                }

                // 1. Stream-extract source frames to cache storage
                val extractor = VideoFrameExtractor(context)
                val extractedFrames = extractor.extractFrames(
                    uri = videoInfo.uri,
                    outputDir = srcDir,
                    targetWidth = videoInfo.width,
                    targetHeight = videoInfo.height,
                    durationMs = videoInfo.durationMs,
                    sourceFps = videoInfo.sourceFps
                ) { frame ->
                    if (frame.index % 5 == 0) {
                        val est = maxOf(videoInfo.estimatedFrameCount, frame.index + 1)
                        _progress.value = _progress.value.copy(
                            extractedFrames = frame.index + 1,
                            totalEstimatedFrames = est,
                            elapsedMs = System.currentTimeMillis() - startTime,
                            statusDetail = "フレーム抽出: ${frame.index + 1} 枚"
                        )
                        val pct = ((frame.index + 1) * 20 / est).coerceIn(0, 20)
                        InterpolationForegroundService.updateNotification(
                            context,
                            "フレーム抽出中",
                            "${frame.index + 1} 枚展開済み",
                            pct,
                            100,
                            false
                        )
                    }
                }

                require(extractedFrames.size >= 2) { "補間には2フレーム以上の動画が必要です" }

                // 2. Build interpolation task queue for 60FPS (t=0.5) or 90FPS (t=1/3, 2/3)
                val subSteps = targetFps.multiplier - 1
                val allTasks = mutableListOf<FramePairTask>()
                val interpFilesByKey = ConcurrentHashMap<Pair<Int, Int>, File>()

                for (i in 0 until extractedFrames.size - 1) {
                    val frameA = extractedFrames[i]
                    val frameB = extractedFrames[i + 1]
                    for (s in 1..subSteps) {
                        val t = s.toFloat() / targetFps.multiplier.toFloat()
                        val outFile = File(interpDir, "mid_%06d_%d.jpg".format(i, s))
                        val task = FramePairTask(
                            taskId = "p${i}_s${s}",
                            pairIndex = i,
                            subIndex = s,
                            t = t,
                            frameA = frameA,
                            frameB = frameB,
                            outputFile = outFile
                        )
                        allTasks += task
                    }
                }

                val totalTasks = allTasks.size
                _progress.value = _progress.value.copy(
                    phase = JobPhase.INTERPOLATING,
                    extractedFrames = extractedFrames.size,
                    totalEstimatedFrames = extractedFrames.size,
                    totalInterpolationTasks = totalTasks,
                    completedInterpolationTasks = 0,
                    elapsedMs = System.currentTimeMillis() - startTime,
                    statusDetail = if (nearby.isConnected) {
                        "親機(65%) + 子機(35%) で分散補間を実行中..."
                    } else {
                        "親機単独でフレーム補間を実行中..."
                    }
                )

                val queueMutex = Mutex()
                val taskQueue = ArrayDeque(allTasks)
                val completedCount = AtomicInteger(0)
                val hostCount = AtomicInteger(0)
                val workerCount = AtomicInteger(0)
                val requeuedCount = AtomicInteger(0)

                suspend fun syncProgressUiAndPeer() {
                    val done = completedCount.get()
                    val hc = hostCount.get()
                    val wc = workerCount.get()
                    val rq = requeuedCount.get()
                    val elapsed = System.currentTimeMillis() - startTime
                    _progress.value = _progress.value.copy(
                        completedInterpolationTasks = done,
                        hostCompletedCount = hc,
                        workerCompletedCount = wc,
                        requeuedCount = rq,
                        elapsedMs = elapsed,
                        statusDetail = "補間進捗 $done / $totalTasks (親機:$hc / 子機:$wc" +
                            (if (rq > 0) " / 再割当:$rq" else "") + ")"
                    )
                    val pct = 20 + (done * 60 / totalTasks.coerceAtLeast(1))
                    InterpolationForegroundService.updateNotification(
                        context,
                        "分散フレーム補間中 (${targetFps.label})",
                        "完了 $done/$totalTasks (親:$hc 子:$wc)",
                        pct.coerceIn(20, 80),
                        100,
                        false
                    )
                    if (nearby.isConnected && (done % 2 == 0 || done == totalTasks)) {
                        nearby.sendMessage(
                            NearbyMessage.ProgressSync(
                                phase = JobPhase.INTERPOLATING.label,
                                completedTasks = done,
                                totalTasks = totalTasks,
                                hostCompleted = hc,
                                workerCompleted = wc,
                                targetFps = targetFps.fps
                            )
                        )
                    }
                }

                // 3. Asymmetric parallel workers:
                //    - Host runs 2 coroutines for lightweight AlphaBlend or <720p, or 1 coroutine for heavy engines at >=720p to prevent OOM
                //    - Remote Worker dispatcher runs only when connected (strictly batch size = 1 in-flight)
                val isHighRes = videoInfo.width.toLong() * videoInfo.height.toLong() >= 1280L * 720L
                val hostConcurrency = if (engineType == InterpolatorEngineType.ALPHA_BLEND || !isHighRes) 2 else 1
                val workerConnectedAtStart = nearby.isConnected

                coroutineScope {
                    val hostWorkers = List(hostConcurrency) { workerIdx ->
                        launch(Dispatchers.Default) {
                            while (isActive) {
                                val task = queueMutex.withLock {
                                    if (taskQueue.isEmpty()) null else taskQueue.removeFirst()
                                } ?: break

                                val bmpA = BitmapFactory.decodeFile(task.frameA.file.absolutePath)
                                val bmpB = BitmapFactory.decodeFile(task.frameB.file.absolutePath)
                                if (bmpA != null && bmpB != null) {
                                    val mid = interpolator.interpolate(bmpA, bmpB, task.t)
                                    bmpA.recycle()
                                    bmpB.recycle()
                                    withContext(Dispatchers.IO) {
                                        FileOutputStream(task.outputFile).use { fos ->
                                            mid.compress(Bitmap.CompressFormat.JPEG, 92, fos)
                                        }
                                    }
                                    mid.recycle()
                                    interpFilesByKey[task.pairIndex to task.subIndex] = task.outputFile
                                } else {
                                    bmpA?.recycle()
                                    bmpB?.recycle()
                                    task.frameA.file.copyTo(task.outputFile, overwrite = true)
                                    interpFilesByKey[task.pairIndex to task.subIndex] = task.outputFile
                                }

                                hostCount.incrementAndGet()
                                completedCount.incrementAndGet()
                                syncProgressUiAndPeer()

                                // Slight yield on second host worker if remote worker is connected so target ratio hovers ~65/35
                                if (workerIdx == 1 && nearby.isConnected) {
                                    delay(10L)
                                }
                            }
                        }
                    }

                    val remoteWorkerDispatcher = if (workerConnectedAtStart) launch(Dispatchers.IO) {
                        while (isActive) {
                            if (!nearby.isConnected) {
                                val empty = queueMutex.withLock { taskQueue.isEmpty() }
                                if (empty) break
                                delay(350L)
                                continue
                            }

                            val task = queueMutex.withLock {
                                if (taskQueue.isEmpty()) null else taskQueue.removeLast()
                            } ?: break

                            val resultDeferred = CompletableDeferred<NearbyMessage.FrameResultHeader>()
                            pendingRemoteResults[task.taskId] = resultDeferred

                            try {
                                val payloadIdA = nearby.sendFile(task.frameA.file)
                                val payloadIdB = nearby.sendFile(task.frameB.file)
                                val sent = nearby.sendMessage(
                                    NearbyMessage.FramePairHeader(
                                        taskId = task.taskId,
                                        pairIndex = task.pairIndex,
                                        subIndex = task.subIndex,
                                        t = task.t,
                                        payloadIdA = payloadIdA,
                                        payloadIdB = payloadIdB,
                                        engineId = engineType.id,
                                        isTest = false
                                    )
                                )
                                if (!sent) {
                                    throw IllegalStateException("子機へのヘッダ送信に失敗")
                                }

                                val resHeader = withTimeout(25_000L) { resultDeferred.await() }
                                val receivedFile = nearby.awaitReceivedFile(resHeader.payloadIdResult, 20_000L)
                                receivedFile.copyTo(task.outputFile, overwrite = true)
                                receivedFile.delete()

                                interpFilesByKey[task.pairIndex to task.subIndex] = task.outputFile
                                workerCount.incrementAndGet()
                                completedCount.incrementAndGet()
                                syncProgressUiAndPeer()
                            } catch (e: CancellationException) {
                                throw e
                            } catch (t: Throwable) {
                                // Disconnect / timeout fallback: requeue back to Host seamlessly!
                                Log.w(TAG, "Worker task ${task.taskId} failed/disconnected; requeuing to Host", t)
                                requeuedCount.incrementAndGet()
                                queueMutex.withLock {
                                    taskQueue.addFirst(task)
                                }
                                syncProgressUiAndPeer()
                                delay(250L)
                            } finally {
                                pendingRemoteResults.remove(task.taskId)
                            }
                        }
                    } else null

                    hostWorkers.forEach { it.join() }
                    remoteWorkerDispatcher?.join()
                }

                // 4. Assemble ordered frame timeline with exact interpolated PTS
                val orderedEncodable = mutableListOf<EncodableFrame>()
                for (i in extractedFrames.indices) {
                    val cur = extractedFrames[i]
                    orderedEncodable += EncodableFrame(file = cur.file, ptsUs = cur.ptsUs, deleteAfterEncode = true)
                    if (i < extractedFrames.size - 1) {
                        val next = extractedFrames[i + 1]
                        val deltaUs = (next.ptsUs - cur.ptsUs).coerceAtLeast(10_000L)
                        for (s in 1..subSteps) {
                            val midFile = interpFilesByKey[i to s]
                            if (midFile != null && midFile.exists()) {
                                val midPts = cur.ptsUs + ((deltaUs * s) / targetFps.multiplier)
                                orderedEncodable += EncodableFrame(file = midFile, ptsUs = midPts, deleteAfterEncode = true)
                            }
                        }
                    }
                }

                // 5. Encode via GPU EGL Surface (BT.709 SDR or 10-bit HEVC BT.2020 HLG Ultra HDR) + Lossless Audio Muxing
                val (targetW, targetH) = outputResolution.computeDimensions(videoInfo.width, videoInfo.height)
                val totalOut = orderedEncodable.size
                val encodeModeLabel = buildString {
                    append("${targetW}×${targetH}")
                    if (enableUltraHdr) append(" Ultra HDR (10-bit HLG)") else append(" BT.709")
                }
                _progress.value = _progress.value.copy(
                    phase = JobPhase.ENCODING,
                    encodedFrames = 0,
                    totalOutputFrames = totalOut,
                    elapsedMs = System.currentTimeMillis() - startTime,
                    statusDetail = "GPU エンコード ($encodeModeLabel) & 無劣化音声結合中..."
                )
                if (nearby.isConnected) {
                    nearby.sendMessage(
                        NearbyMessage.ProgressSync(
                            phase = JobPhase.ENCODING.label,
                            completedTasks = totalTasks,
                            totalTasks = totalTasks,
                            hostCompleted = hostCount.get(),
                            workerCompleted = workerCount.get(),
                            targetFps = targetFps.fps
                        )
                    )
                }

                val timestamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
                val outDir = context.getExternalFilesDir(Environment.DIRECTORY_MOVIES) ?: context.filesDir
                val hdrTag = if (enableUltraHdr) "_UltraHDR" else ""
                val outFile = File(outDir, "FrameLink_${outputResolution.fileTag}${hdrTag}_${targetFps.fps}fps_$timestamp.mp4")

                val encoder = VideoMuxerEncoder(context)
                val encodeResult = encoder.encodeAndMux(
                    frames = orderedEncodable,
                    sourceVideoUri = videoInfo.uri,
                    outputFile = outFile,
                    sourceWidth = videoInfo.width,
                    sourceHeight = videoInfo.height,
                    targetWidth = targetW,
                    targetHeight = targetH,
                    targetFps = targetFps.fps,
                    rotationDegrees = videoInfo.rotationDegrees,
                    enableUltraHdr = enableUltraHdr
                ) { encoded, total ->
                    if (encoded % 5 == 0 || encoded == total) {
                        _progress.value = _progress.value.copy(
                            encodedFrames = encoded,
                            totalOutputFrames = total,
                            elapsedMs = System.currentTimeMillis() - startTime,
                            statusDetail = "GPU エンコード ($encodeModeLabel): $encoded / $total"
                        )
                        val pct = 80 + (encoded * 20 / total.coerceAtLeast(1))
                        InterpolationForegroundService.updateNotification(
                            context,
                            "動画書き出し中 (${targetFps.label} / ${outputResolution.fileTag})",
                            "エンコード $encoded / $total",
                            pct.coerceIn(80, 100),
                            100,
                            false
                        )
                    }
                }

                // Also export to public Movies/FrameLink60 via MediaStore
                val galleryUri = exportToMediaStore(outFile)?.toString()

                val finalElapsed = System.currentTimeMillis() - startTime
                val hdrSummary = if (encodeResult.usedUltraHdrHlg) "Ultra HDR 10-bit HLG" else "SDR BT.709"
                _progress.value = _progress.value.copy(
                    phase = JobPhase.COMPLETED,
                    outputVideoPath = outFile.absolutePath,
                    savedGalleryUri = galleryUri,
                    elapsedMs = finalElapsed,
                    statusDetail = "完了！${encodeResult.actualWidth}×${encodeResult.actualHeight} / ${targetFps.label} / $hdrSummary (${String.format(Locale.US, "%.1f", finalElapsed / 1000.0)}秒)"
                )
                if (nearby.isConnected) {
                    nearby.sendMessage(NearbyMessage.JobControl(NearbyMessage.ACTION_COMPLETE, outFile.name))
                }
            } catch (e: CancellationException) {
                _progress.value = _progress.value.copy(
                    phase = JobPhase.CANCELED,
                    statusDetail = "処理がキャンセルされました"
                )
                if (nearby.isConnected) {
                    nearby.sendMessage(NearbyMessage.JobControl(NearbyMessage.ACTION_CANCEL))
                }
            } catch (t: Throwable) {
                Log.e(TAG, "Distributed interpolation failed", t)
                val detail = "${t.javaClass.simpleName}: ${t.localizedMessage ?: "原因不明"}"
                _progress.value = _progress.value.copy(
                    phase = JobPhase.FAILED,
                    errorMessage = detail + "\n" + t.stackTraceToString().take(800),
                    statusDetail = "エラー: $detail"
                )
            } finally {
                interpolator.close()
                workRoot.deleteRecursively()
                nearby.cleanupTempFiles()
                InterpolationForegroundService.stop(context)
            }
        }
    }

    fun cancelJob() {
        currentJob?.cancel()
        currentJob = null
        pendingRemoteResults.values.forEach { it.cancel() }
        pendingRemoteResults.clear()
        InterpolationForegroundService.stop(context)
    }

    fun resetState() {
        if (!_progress.value.isRunning) {
            _progress.value = JobProgressState()
        }
    }

    private fun exportToMediaStore(file: File): android.net.Uri? {
        return runCatching {
            val values = ContentValues().apply {
                put(MediaStore.Video.Media.DISPLAY_NAME, file.name)
                put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    put(MediaStore.Video.Media.RELATIVE_PATH, "${Environment.DIRECTORY_MOVIES}/FrameLink60")
                    put(MediaStore.Video.Media.IS_PENDING, 1)
                }
            }
            val resolver = context.contentResolver
            val uri = resolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values) ?: return null
            resolver.openOutputStream(uri)?.use { out ->
                FileInputStream(file).use { input ->
                    input.copyTo(out)
                }
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                values.clear()
                values.put(MediaStore.Video.Media.IS_PENDING, 0)
                resolver.update(uri, values, null, null)
            }
            uri
        }.getOrNull()
    }

    companion object {
        private const val TAG = "DistributedCoordinator"
    }
}
