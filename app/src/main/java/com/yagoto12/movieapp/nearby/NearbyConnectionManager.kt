package com.yagoto12.movieapp.nearby

import android.content.Context
import android.os.Build
import android.util.Log
import com.google.android.gms.nearby.Nearby
import com.google.android.gms.nearby.connection.AdvertisingOptions
import com.google.android.gms.nearby.connection.ConnectionInfo
import com.google.android.gms.nearby.connection.ConnectionLifecycleCallback
import com.google.android.gms.nearby.connection.ConnectionResolution
import com.google.android.gms.nearby.connection.ConnectionsClient
import com.google.android.gms.nearby.connection.ConnectionsStatusCodes
import com.google.android.gms.nearby.connection.DiscoveredEndpointInfo
import com.google.android.gms.nearby.connection.DiscoveryOptions
import com.google.android.gms.nearby.connection.EndpointDiscoveryCallback
import com.google.android.gms.nearby.connection.Payload
import com.google.android.gms.nearby.connection.PayloadCallback
import com.google.android.gms.nearby.connection.PayloadTransferUpdate
import com.google.android.gms.nearby.connection.Strategy
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.ConcurrentHashMap

enum class NearbyConnectionStatus {
    IDLE,
    ADVERTISING,
    DISCOVERING,
    CONNECTING,
    CONNECTED,
    ERROR
}

data class NearbyConnectionState(
    val status: NearbyConnectionStatus = NearbyConnectionStatus.IDLE,
    val connectedEndpointId: String? = null,
    val connectedEndpointName: String? = null,
    val authDigits: String? = null,
    val statusMessage: String = "未接続",
    val lastRttMs: Long? = null,
    val peerAvailableRamMb: Long? = null,
    val peerTotalRamMb: Long? = null
)

data class IncomingControlEvent(
    val endpointId: String,
    val message: NearbyMessage
)

class NearbyConnectionManager(private val context: Context) {

    private val connectionsClient: ConnectionsClient = Nearby.getConnectionsClient(context)
    private val rxDir: File = File(context.cacheDir, "nearby_rx").apply { mkdirs() }

    private val _state = MutableStateFlow(NearbyConnectionState())
    val state: StateFlow<NearbyConnectionState> = _state.asStateFlow()

    private val _messages = MutableSharedFlow<IncomingControlEvent>(extraBufferCapacity = 128)
    val messages: SharedFlow<IncomingControlEvent> = _messages.asSharedFlow()

    private val _disconnectEvents = MutableSharedFlow<String>(extraBufferCapacity = 8)
    val disconnectEvents: SharedFlow<String> = _disconnectEvents.asSharedFlow()

    private val incomingFilePayloads = ConcurrentHashMap<Long, Payload>()
    private val fileDeferreds = ConcurrentHashMap<Long, CompletableDeferred<File>>()

    private var pendingEndpointName: String? = null

    val localDeviceName: String
        get() = "${Build.MANUFACTURER.replaceFirstChar { it.uppercase() }} ${Build.MODEL}"

    val isConnected: Boolean
        get() = _state.value.status == NearbyConnectionStatus.CONNECTED &&
            _state.value.connectedEndpointId != null

    private val payloadCallback = object : PayloadCallback() {
        override fun onPayloadReceived(endpointId: String, payload: Payload) {
            when (payload.type) {
                Payload.Type.BYTES -> {
                    val bytes = payload.asBytes() ?: return
                    val text = String(bytes, Charsets.UTF_8)
                    val parsed = NearbyMessage.fromJson(text)
                    if (parsed != null) {
                        _messages.tryEmit(IncomingControlEvent(endpointId, parsed))
                    } else {
                        Log.w(TAG, "Unknown control payload: $text")
                    }
                }
                Payload.Type.FILE -> {
                    incomingFilePayloads[payload.id] = payload
                    fileDeferreds.computeIfAbsent(payload.id) { CompletableDeferred() }
                }
                else -> Unit
            }
        }

        override fun onPayloadTransferUpdate(endpointId: String, update: PayloadTransferUpdate) {
            when (update.status) {
                PayloadTransferUpdate.Status.SUCCESS -> {
                    val payload = incomingFilePayloads.remove(update.payloadId) ?: return
                    val deferred = fileDeferreds.computeIfAbsent(update.payloadId) { CompletableDeferred() }
                    val targetFile = File(rxDir, "rx_${update.payloadId}.jpg")
                    try {
                        val pfd = payload.asFile()?.asParcelFileDescriptor()
                        if (pfd != null) {
                            pfd.use { descriptor ->
                                android.os.ParcelFileDescriptor.AutoCloseInputStream(descriptor).use { input ->
                                    FileOutputStream(targetFile).use { output ->
                                        input.copyTo(output)
                                    }
                                }
                            }
                            deferred.complete(targetFile)
                        } else {
                            deferred.completeExceptionally(IllegalStateException("Null ParcelFileDescriptor for payload ${update.payloadId}"))
                        }
                    } catch (t: Throwable) {
                        deferred.completeExceptionally(t)
                    }
                }
                PayloadTransferUpdate.Status.FAILURE,
                PayloadTransferUpdate.Status.CANCELED -> {
                    incomingFilePayloads.remove(update.payloadId)
                    fileDeferreds.remove(update.payloadId)?.completeExceptionally(
                        IllegalStateException("Payload ${update.payloadId} transfer failed (status=${update.status})")
                    )
                }
                else -> Unit
            }
        }
    }

    private val connectionLifecycleCallback = object : ConnectionLifecycleCallback() {
        override fun onConnectionInitiated(endpointId: String, info: ConnectionInfo) {
            pendingEndpointName = info.endpointName
            _state.value = _state.value.copy(
                status = NearbyConnectionStatus.CONNECTING,
                connectedEndpointName = info.endpointName,
                authDigits = info.authenticationDigits,
                statusMessage = "${info.endpointName} と認証中 (${info.authenticationDigits})..."
            )
            // Automatically accept connections matching our app-specific SERVICE_ID
            connectionsClient.acceptConnection(endpointId, payloadCallback)
                .addOnFailureListener { e ->
                    Log.e(TAG, "acceptConnection failed", e)
                    _state.value = _state.value.copy(
                        status = NearbyConnectionStatus.ERROR,
                        statusMessage = "接続承認に失敗: ${e.localizedMessage}"
                    )
                }
        }

        override fun onConnectionResult(endpointId: String, result: ConnectionResolution) {
            when (result.status.statusCode) {
                ConnectionsStatusCodes.STATUS_OK -> {
                    connectionsClient.stopAdvertising()
                    connectionsClient.stopDiscovery()
                    val peerName = pendingEndpointName ?: endpointId
                    _state.value = _state.value.copy(
                        status = NearbyConnectionStatus.CONNECTED,
                        connectedEndpointId = endpointId,
                        connectedEndpointName = peerName,
                        statusMessage = "$peerName とローカル接続中 (P2P_STAR)"
                    )
                }
                ConnectionsStatusCodes.STATUS_CONNECTION_REJECTED -> {
                    _state.value = _state.value.copy(
                        status = NearbyConnectionStatus.ERROR,
                        connectedEndpointId = null,
                        statusMessage = "相手端末により接続が拒否されました"
                    )
                }
                else -> {
                    _state.value = _state.value.copy(
                        status = NearbyConnectionStatus.ERROR,
                        connectedEndpointId = null,
                        statusMessage = "接続失敗 (code=${result.status.statusCode})"
                    )
                }
            }
        }

        override fun onDisconnected(endpointId: String) {
            failAllPendingFiles("相手端末が切断されました")
            _state.value = NearbyConnectionState(
                status = NearbyConnectionStatus.IDLE,
                statusMessage = "切断されました（再接続可能）"
            )
            _disconnectEvents.tryEmit(endpointId)
        }
    }

    private val endpointDiscoveryCallback = object : EndpointDiscoveryCallback() {
        override fun onEndpointFound(endpointId: String, info: DiscoveredEndpointInfo) {
            if (_state.value.status == NearbyConnectionStatus.CONNECTED ||
                _state.value.status == NearbyConnectionStatus.CONNECTING
            ) {
                return
            }
            pendingEndpointName = info.endpointName
            _state.value = _state.value.copy(
                status = NearbyConnectionStatus.CONNECTING,
                connectedEndpointName = info.endpointName,
                statusMessage = "親機 ${info.endpointName} を発見！接続要求中..."
            )
            connectionsClient.requestConnection(
                localDeviceName,
                endpointId,
                connectionLifecycleCallback
            ).addOnFailureListener { e ->
                Log.e(TAG, "requestConnection failed", e)
                _state.value = _state.value.copy(
                    status = NearbyConnectionStatus.ERROR,
                    statusMessage = "接続要求エラー: ${e.localizedMessage}"
                )
            }
        }

        override fun onEndpointLost(endpointId: String) {
            if (_state.value.status == NearbyConnectionStatus.DISCOVERING) {
                _state.value = _state.value.copy(
                    statusMessage = "親機を再探索中..."
                )
            }
        }
    }

    fun startAdvertising() {
        stopAll()
        val options = AdvertisingOptions.Builder()
            .setStrategy(Strategy.P2P_STAR)
            .build()

        _state.value = NearbyConnectionState(
            status = NearbyConnectionStatus.ADVERTISING,
            statusMessage = "子機からの接続を待機中 (P2P_STAR)..."
        )

        connectionsClient.startAdvertising(
            "Host:${localDeviceName}",
            SERVICE_ID,
            connectionLifecycleCallback,
            options
        ).addOnFailureListener { e ->
            Log.e(TAG, "startAdvertising failed", e)
            _state.value = NearbyConnectionState(
                status = NearbyConnectionStatus.ERROR,
                statusMessage = "アドバタイズ開始失敗: ${e.localizedMessage}"
            )
        }
    }

    fun startDiscovery() {
        stopAll()
        val options = DiscoveryOptions.Builder()
            .setStrategy(Strategy.P2P_STAR)
            .build()

        _state.value = NearbyConnectionState(
            status = NearbyConnectionStatus.DISCOVERING,
            statusMessage = "近くの親機を探索中 (オフラインローカル)..."
        )

        connectionsClient.startDiscovery(
            SERVICE_ID,
            endpointDiscoveryCallback,
            options
        ).addOnFailureListener { e ->
            Log.e(TAG, "startDiscovery failed", e)
            _state.value = NearbyConnectionState(
                status = NearbyConnectionStatus.ERROR,
                statusMessage = "探索開始失敗: ${e.localizedMessage}"
            )
        }
    }

    fun stopAll() {
        connectionsClient.stopAdvertising()
        connectionsClient.stopDiscovery()
        connectionsClient.stopAllEndpoints()
        failAllPendingFiles("接続を終了しました")
        _state.value = NearbyConnectionState(
            status = NearbyConnectionStatus.IDLE,
            statusMessage = "未接続"
        )
    }

    fun updatePeerDiagnostics(rttMs: Long, availRamMb: Long, totalRamMb: Long) {
        _state.value = _state.value.copy(
            lastRttMs = rttMs,
            peerAvailableRamMb = availRamMb,
            peerTotalRamMb = totalRamMb
        )
    }

    suspend fun sendMessage(message: NearbyMessage): Boolean {
        val endpointId = _state.value.connectedEndpointId ?: return false
        return try {
            val payload = Payload.fromBytes(message.toJson().toByteArray(Charsets.UTF_8))
            connectionsClient.sendPayload(endpointId, payload).await()
            true
        } catch (e: Exception) {
            Log.e(TAG, "sendMessage failed", e)
            false
        }
    }

    suspend fun sendFile(file: File): Long {
        val endpointId = _state.value.connectedEndpointId
            ?: throw IllegalStateException("Not connected to peer")
        return withContext(Dispatchers.IO) {
            val payload = Payload.fromFile(file)
            connectionsClient.sendPayload(endpointId, payload).await()
            payload.id
        }
    }

    suspend fun awaitReceivedFile(payloadId: Long, timeoutMs: Long = 20_000L): File {
        val deferred = fileDeferreds.computeIfAbsent(payloadId) { CompletableDeferred() }
        return try {
            withTimeout(timeoutMs) { deferred.await() }
        } finally {
            fileDeferreds.remove(payloadId)
        }
    }

    fun cleanupTempFiles() {
        rxDir.listFiles()?.forEach { it.delete() }
    }

    private fun failAllPendingFiles(reason: String) {
        val ex = IllegalStateException(reason)
        fileDeferreds.values.forEach { it.completeExceptionally(ex) }
        fileDeferreds.clear()
        incomingFilePayloads.clear()
    }

    companion object {
        private const val TAG = "NearbyConnManager"
        const val SERVICE_ID = "com.yagoto12.movieapp.framelink.p2p"
    }
}
