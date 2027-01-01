package com.yagoto12.movieapp.distributed

import com.yagoto12.movieapp.video.ExtractedFrame
import java.io.File

enum class TargetFps(val fps: Int, val multiplier: Int, val label: String, val badge: String) {
    FPS_60(60, 2, "60 FPS", "標準 2x"),
    FPS_90(90, 3, "90 FPS", "実験 3x")
}

enum class OutputResolution(
    val shortSideTarget: Int,
    val label: String,
    val fileTag: String
) {
    ORIGINAL(0, "元の解像度", "Orig"),
    WQHD_1440P(1440, "WQHD (1440p)", "WQHD"),
    UHD_4K(2160, "4K UHD (2160p)", "4K");

    fun computeDimensions(srcWidth: Int, srcHeight: Int): Pair<Int, Int> {
        if (shortSideTarget <= 0) return srcWidth to srcHeight
        val shortSide = minOf(srcWidth, srcHeight).coerceAtLeast(16)
        if (shortSide >= shortSideTarget) return srcWidth to srcHeight
        val scale = shortSideTarget.toDouble() / shortSide.toDouble()
        val w = (((srcWidth * scale).toInt() + 8) / 16) * 16
        val h = (((srcHeight * scale).toInt() + 8) / 16) * 16
        return w.coerceAtLeast(16) to h.coerceAtLeast(16)
    }
}

enum class JobPhase(val label: String) {
    IDLE("待機中"),
    EXTRACTING("フレーム抽出中"),
    INTERPOLATING("分散フレーム補間中"),
    ENCODING("動画エンコード・音声再結合中"),
    COMPLETED("完了"),
    FAILED("エラー"),
    CANCELED("キャンセル")
}

data class FramePairTask(
    val taskId: String,
    val pairIndex: Int,
    val subIndex: Int,
    val t: Float,
    val frameA: ExtractedFrame,
    val frameB: ExtractedFrame,
    val outputFile: File
)

data class JobProgressState(
    val phase: JobPhase = JobPhase.IDLE,
    val extractedFrames: Int = 0,
    val totalEstimatedFrames: Int = 0,
    val completedInterpolationTasks: Int = 0,
    val totalInterpolationTasks: Int = 0,
    val hostCompletedCount: Int = 0,
    val workerCompletedCount: Int = 0,
    val requeuedCount: Int = 0,
    val encodedFrames: Int = 0,
    val totalOutputFrames: Int = 0,
    val outputVideoPath: String? = null,
    val savedGalleryUri: String? = null,
    val elapsedMs: Long = 0L,
    val statusDetail: String = "動画を選択して開始してください",
    val errorMessage: String? = null,
    val activeTargetFps: TargetFps = TargetFps.FPS_60
) {
    val isRunning: Boolean
        get() = phase == JobPhase.EXTRACTING ||
            phase == JobPhase.INTERPOLATING ||
            phase == JobPhase.ENCODING

    val overallProgress: Float
        get() = when (phase) {
            JobPhase.IDLE -> 0f
            JobPhase.EXTRACTING -> {
                val ratio = if (totalEstimatedFrames > 0) extractedFrames.toFloat() / totalEstimatedFrames else 0f
                (ratio.coerceIn(0f, 1f)) * 0.20f
            }
            JobPhase.INTERPOLATING -> {
                val ratio = if (totalInterpolationTasks > 0) completedInterpolationTasks.toFloat() / totalInterpolationTasks else 0f
                0.20f + (ratio.coerceIn(0f, 1f)) * 0.60f
            }
            JobPhase.ENCODING -> {
                val ratio = if (totalOutputFrames > 0) encodedFrames.toFloat() / totalOutputFrames else 0f
                0.80f + (ratio.coerceIn(0f, 1f)) * 0.20f
            }
            JobPhase.COMPLETED -> 1f
            JobPhase.FAILED, JobPhase.CANCELED -> 0f
        }

    val hostShareRatio: Float
        get() {
            val total = hostCompletedCount + workerCompletedCount
            return if (total > 0) hostCompletedCount.toFloat() / total else 0.65f
        }

    val workerShareRatio: Float
        get() {
            val total = hostCompletedCount + workerCompletedCount
            return if (total > 0) workerCompletedCount.toFloat() / total else 0.35f
        }
}
