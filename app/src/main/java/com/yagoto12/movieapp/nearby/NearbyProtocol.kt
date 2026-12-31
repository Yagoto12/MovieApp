package com.yagoto12.movieapp.nearby

import org.json.JSONObject

sealed class NearbyMessage {
    abstract fun toJson(): String

    data class Ping(
        val timestampMs: Long,
        val senderName: String
    ) : NearbyMessage() {
        override fun toJson(): String = JSONObject().apply {
            put("type", TYPE_PING)
            put("ts", timestampMs)
            put("sender", senderName)
        }.toString()
    }

    data class Pong(
        val originalTimestampMs: Long,
        val responderName: String,
        val availableRamMb: Long,
        val totalRamMb: Long
    ) : NearbyMessage() {
        override fun toJson(): String = JSONObject().apply {
            put("type", TYPE_PONG)
            put("origTs", originalTimestampMs)
            put("responder", responderName)
            put("availRamMb", availableRamMb)
            put("totalRamMb", totalRamMb)
        }.toString()
    }

    data class FramePairHeader(
        val taskId: String,
        val pairIndex: Int,
        val subIndex: Int,
        val t: Float,
        val payloadIdA: Long,
        val payloadIdB: Long,
        val engineId: String,
        val isTest: Boolean = false
    ) : NearbyMessage() {
        override fun toJson(): String = JSONObject().apply {
            put("type", TYPE_FRAME_PAIR_REQ)
            put("taskId", taskId)
            put("pairIndex", pairIndex)
            put("subIndex", subIndex)
            put("t", t.toDouble())
            put("payloadIdA", payloadIdA)
            put("payloadIdB", payloadIdB)
            put("engineId", engineId)
            put("isTest", isTest)
        }.toString()
    }

    data class FrameResultHeader(
        val taskId: String,
        val pairIndex: Int,
        val subIndex: Int,
        val payloadIdResult: Long,
        val elapsedMs: Long,
        val isTest: Boolean = false
    ) : NearbyMessage() {
        override fun toJson(): String = JSONObject().apply {
            put("type", TYPE_FRAME_RESULT_RES)
            put("taskId", taskId)
            put("pairIndex", pairIndex)
            put("subIndex", subIndex)
            put("payloadIdResult", payloadIdResult)
            put("elapsedMs", elapsedMs)
            put("isTest", isTest)
        }.toString()
    }

    data class ProgressSync(
        val phase: String,
        val completedTasks: Int,
        val totalTasks: Int,
        val hostCompleted: Int,
        val workerCompleted: Int,
        val targetFps: Int
    ) : NearbyMessage() {
        override fun toJson(): String = JSONObject().apply {
            put("type", TYPE_PROGRESS_SYNC)
            put("phase", phase)
            put("completed", completedTasks)
            put("total", totalTasks)
            put("hostCompleted", hostCompleted)
            put("workerCompleted", workerCompleted)
            put("targetFps", targetFps)
        }.toString()
    }

    data class JobControl(
        val action: String,
        val detail: String = ""
    ) : NearbyMessage() {
        override fun toJson(): String = JSONObject().apply {
            put("type", TYPE_JOB_CONTROL)
            put("action", action)
            put("detail", detail)
        }.toString()
    }

    companion object {
        const val TYPE_PING = "PING"
        const val TYPE_PONG = "PONG"
        const val TYPE_FRAME_PAIR_REQ = "FRAME_PAIR_REQ"
        const val TYPE_FRAME_RESULT_RES = "FRAME_RESULT_RES"
        const val TYPE_PROGRESS_SYNC = "PROGRESS_SYNC"
        const val TYPE_JOB_CONTROL = "JOB_CONTROL"

        const val ACTION_START = "START"
        const val ACTION_CANCEL = "CANCEL"
        const val ACTION_COMPLETE = "COMPLETE"
        const val ACTION_WORKER_READY = "WORKER_READY"

        fun fromJson(raw: String): NearbyMessage? = runCatching {
            val obj = JSONObject(raw)
            when (obj.getString("type")) {
                TYPE_PING -> Ping(
                    timestampMs = obj.getLong("ts"),
                    senderName = obj.optString("sender", "Peer")
                )
                TYPE_PONG -> Pong(
                    originalTimestampMs = obj.getLong("origTs"),
                    responderName = obj.optString("responder", "Peer"),
                    availableRamMb = obj.optLong("availRamMb", 0L),
                    totalRamMb = obj.optLong("totalRamMb", 0L)
                )
                TYPE_FRAME_PAIR_REQ -> FramePairHeader(
                    taskId = obj.getString("taskId"),
                    pairIndex = obj.getInt("pairIndex"),
                    subIndex = obj.getInt("subIndex"),
                    t = obj.getDouble("t").toFloat(),
                    payloadIdA = obj.getLong("payloadIdA"),
                    payloadIdB = obj.getLong("payloadIdB"),
                    engineId = obj.optString("engineId", "alpha"),
                    isTest = obj.optBoolean("isTest", false)
                )
                TYPE_FRAME_RESULT_RES -> FrameResultHeader(
                    taskId = obj.getString("taskId"),
                    pairIndex = obj.getInt("pairIndex"),
                    subIndex = obj.getInt("subIndex"),
                    payloadIdResult = obj.getLong("payloadIdResult"),
                    elapsedMs = obj.optLong("elapsedMs", 0L),
                    isTest = obj.optBoolean("isTest", false)
                )
                TYPE_PROGRESS_SYNC -> ProgressSync(
                    phase = obj.optString("phase", ""),
                    completedTasks = obj.optInt("completed", 0),
                    totalTasks = obj.optInt("total", 0),
                    hostCompleted = obj.optInt("hostCompleted", 0),
                    workerCompleted = obj.optInt("workerCompleted", 0),
                    targetFps = obj.optInt("targetFps", 60)
                )
                TYPE_JOB_CONTROL -> JobControl(
                    action = obj.getString("action"),
                    detail = obj.optString("detail", "")
                )
                else -> null
            }
        }.getOrNull()
    }
}
