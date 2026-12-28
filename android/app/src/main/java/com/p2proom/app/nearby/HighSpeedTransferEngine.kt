package com.p2proom.app.nearby

import android.content.Context
import android.net.Network
import com.p2proom.app.model.NearbyTransfer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

class HighSpeedTransferEngine(
    private val context: Context,
    private val onEvent: (JSONObject) -> Unit,
    private val onTransferUpdate: (NearbyTransfer) -> Unit,
    private val onPeerAuthenticated: (peerName: String, remoteIp: String) -> Unit,
    private val onConnectionClosed: () -> Unit,
    private val onToast: (String, String) -> Unit,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private var controlServer: ServerSocket? = null
    private var dataServer: ServerSocket? = null
    private var controlAcceptJob: Job? = null
    private var dataAcceptJob: Job? = null

    @Volatile private var controlSocket: Socket? = null
    @Volatile private var controlWriter: BufferedWriter? = null
    @Volatile private var controlReadJob: Job? = null
    @Volatile private var remotePeerIp: String? = null
    @Volatile private var remotePeerName: String = "Nearby Peer"
    @Volatile private var sessionToken: String = ""
    @Volatile private var boundNetwork: Network? = null
    @Volatile private var localDeviceName: String = "Android Phone"
    @Volatile private var localDeviceId: String = UUID.randomUUID().toString().take(12)

    private val transfers = ConcurrentHashMap<String, NearbyTransfer>()
    private val pendingOutgoing = ConcurrentHashMap<String, LocalFileDescriptor>()
    private val pausedIds = ConcurrentHashMap.newKeySet<String>()
    private val cancelledIds = ConcurrentHashMap.newKeySet<String>()
    private val pendingResumeOffsets = ConcurrentHashMap<String, Long>()
    private val activeTransfersCount = java.util.concurrent.atomic.AtomicInteger(0)
    private val isConnectedFlag = AtomicBoolean(false)

    val controlPort = CONTROL_PORT
    val dataPort = DATA_PORT

    fun setLocalIdentity(id: String, name: String) {
        localDeviceId = id
        localDeviceName = name
    }

    fun setSessionToken(token: String) {
        sessionToken = token
    }

    fun getSessionToken(): String = sessionToken

    fun setBoundNetwork(network: Network?) {
        boundNetwork = network
    }

    fun isConnected(): Boolean = isConnectedFlag.get()

    fun listTransfers(): List<NearbyTransfer> =
        transfers.values.sortedByDescending { it.updatedAt }

    fun clearCompleted() {
        val toRemove = transfers.values
            .filter { it.status == "completed" || it.status == "failed" || it.status == "cancelled" }
            .map { it.id }
        toRemove.forEach { transfers.remove(it) }
    }

    fun startServers() {
        stopServers()
        runCatching {
            val cServer = ServerSocket().apply {
                reuseAddress = true
                bind(InetSocketAddress(CONTROL_PORT))
            }
            controlServer = cServer
            controlAcceptJob = scope.launch {
                while (isActive && !cServer.isClosed) {
                    val client = runCatching { cServer.accept() }.getOrNull() ?: break
                    handleIncomingControlSocket(client)
                }
            }
        }
        runCatching {
            val dServer = ServerSocket().apply {
                reuseAddress = true
                receiveBufferSize = SOCKET_BUFFER_BYTES
                bind(InetSocketAddress(DATA_PORT))
            }
            dataServer = dServer
            dataAcceptJob = scope.launch {
                while (isActive && !dServer.isClosed) {
                    val client = runCatching { dServer.accept() }.getOrNull() ?: break
                    launch { handleIncomingDataSocket(client) }
                }
            }
        }
    }

    fun stopServers() {
        controlAcceptJob?.cancel()
        dataAcceptJob?.cancel()
        runCatching { controlServer?.close() }
        runCatching { dataServer?.close() }
        controlServer = null
        dataServer = null
    }

    fun connectToHost(hostIp: String, token: String, network: Network? = null) {
        boundNetwork = network
        sessionToken = token
        scope.launch {
            runCatching {
                val socket = createSocket(network).apply {
                    tcpNoDelay = true
                    connect(InetSocketAddress(hostIp, CONTROL_PORT), 8_000)
                }
                attachControlSocket(socket, isServer = false)
                sendControlJson(
                    JSONObject().apply {
                        put("type", "hello")
                        put("id", localDeviceId)
                        put("name", localDeviceName)
                        put("token", token)
                    },
                )
            }.onFailure { err ->
                onToast("Could not connect to peer: ${err.message ?: "timeout"}", "error")
                onConnectionClosed()
            }
        }
    }

    fun disconnect() {
        runCatching {
            sendControlJson(JSONObject().apply { put("type", "bye") })
        }
        isConnectedFlag.set(false)
        controlReadJob?.cancel()
        runCatching { controlSocket?.close() }
        controlSocket = null
        controlWriter = null
        remotePeerIp = null
        NearbyTransferService.stop(context)
    }

    fun cancelAllActive() {
        transfers.values
            .filter {
                it.status == "active" || it.status == "paused" ||
                    it.status == "queued" || it.status == "awaiting-approval"
            }
            .forEach { cancelTransfer(it.id) }
    }

    private fun handleIncomingControlSocket(socket: Socket) {
        runCatching {
            socket.tcpNoDelay = true
            attachControlSocket(socket, isServer = true)
        }
    }

    private fun attachControlSocket(socket: Socket, isServer: Boolean) {
        controlReadJob?.cancel()
        runCatching { controlSocket?.close() }
        controlSocket = socket
        remotePeerIp = socket.inetAddress.hostAddress
        val writer = BufferedWriter(OutputStreamWriter(socket.getOutputStream(), Charsets.UTF_8))
        controlWriter = writer
        val reader = BufferedReader(InputStreamReader(socket.getInputStream(), Charsets.UTF_8))

        controlReadJob = scope.launch {
            try {
                while (isActive && !socket.isClosed) {
                    val line = reader.readLine() ?: break
                    if (line.length > MAX_CONTROL_LINE_CHARS) continue
                    val json = runCatching { JSONObject(line) }.getOrNull() ?: continue
                    handleControlMessage(json, isServer)
                }
            } finally {
                if (controlSocket === socket) {
                    isConnectedFlag.set(false)
                    controlSocket = null
                    controlWriter = null
                    remotePeerIp = null
                    onConnectionClosed()
                }
            }
        }
    }

    private fun handleControlMessage(msg: JSONObject, isServer: Boolean) {
        when (msg.optString("type")) {
            "hello" -> {
                val peerToken = msg.optString("token", "")
                if (isServer && sessionToken.isNotEmpty() && peerToken != sessionToken) {
                    // Reject unauthorized devices on hotspot session
                    runCatching { controlSocket?.close() }
                    return
                }
                remotePeerName = msg.optString("name", "Nearby Peer").take(40)
                isConnectedFlag.set(true)
                if (isServer) {
                    sendControlJson(
                        JSONObject().apply {
                            put("type", "hello-ack")
                            put("id", localDeviceId)
                            put("name", localDeviceName)
                            put("token", sessionToken)
                        },
                    )
                }
                onPeerAuthenticated(remotePeerName, remotePeerIp ?: "")
            }
            "hello-ack" -> {
                remotePeerName = msg.optString("name", "Nearby Peer").take(40)
                isConnectedFlag.set(true)
                onPeerAuthenticated(remotePeerName, remotePeerIp ?: "")
            }
            "bye" -> {
                disconnect()
            }
            "text" -> {
                val text = msg.optString("text", "").take(16_000)
                if (text.isNotEmpty()) {
                    onEvent(
                        JSONObject().apply {
                            put("type", "text-message")
                            put(
                                "data",
                                JSONObject().apply {
                                    put("id", msg.optString("id", UUID.randomUUID().toString()))
                                    put("peerId", msg.optString("fromId", "peer"))
                                    put("peerName", remotePeerName)
                                    put("text", text)
                                    put("ts", System.currentTimeMillis())
                                    put("direction", "in")
                                },
                            )
                        },
                    )
                }
            }
            "room-signal" -> {
                val envelope = msg.optJSONObject("envelope") ?: return
                onEvent(
                    JSONObject().apply {
                        put("type", "room-signal")
                        put("data", envelope)
                    },
                )
            }
            "file-offer" -> {
                val transferId = msg.optString("transferId", "")
                val fileName = FileStorageHelper.sanitizeFileName(msg.optString("fileName", "file"))
                val mimeType = msg.optString("mimeType", "application/octet-stream")
                val totalBytes = msg.optLong("totalBytes", 0L).coerceAtLeast(0L)
                if (transferId.isEmpty()) return

                val transfer = NearbyTransfer(
                    id = transferId,
                    direction = "receive",
                    fileName = fileName,
                    mimeType = mimeType,
                    totalBytes = totalBytes,
                    transferredBytes = 0L,
                    speedBps = 0L,
                    etaSeconds = 0L,
                    status = "awaiting-approval",
                    peerName = remotePeerName,
                )
                transfers[transferId] = transfer
                onTransferUpdate(transfer)

                onEvent(
                    JSONObject().apply {
                        put("type", "incoming-transfer")
                        put(
                            "data",
                            JSONObject().apply {
                                put("transferId", transferId)
                                put("peerId", "peer")
                                put("peerName", remotePeerName)
                                put("fileName", fileName)
                                put("mimeType", mimeType)
                                put("totalBytes", totalBytes)
                            },
                        )
                    },
                )
            }
            "file-accept" -> {
                val transferId = msg.optString("transferId", "")
                val offset = msg.optLong("offset", 0L).coerceAtLeast(0L)
                val desc = pendingOutgoing.remove(transferId) ?: return
                pendingResumeOffsets[transferId] = offset
                scope.launch { sendFileOverDataSocket(transferId, desc, offset) }
            }
            "file-decline" -> {
                val transferId = msg.optString("transferId", "")
                pendingOutgoing.remove(transferId)
                updateTransfer(transferId) {
                    it.copy(status = "cancelled", error = "Declined by recipient", speedBps = 0, etaSeconds = 0)
                }
            }
            "file-pause" -> {
                val transferId = msg.optString("transferId", "")
                pausedIds.add(transferId)
                updateTransfer(transferId) { it.copy(status = "paused", speedBps = 0, etaSeconds = 0) }
            }
            "file-resume" -> {
                val transferId = msg.optString("transferId", "")
                pausedIds.remove(transferId)
                updateTransfer(transferId) { it.copy(status = "active") }
            }
            "file-cancel" -> {
                val transferId = msg.optString("transferId", "")
                cancelledIds.add(transferId)
                pendingOutgoing.remove(transferId)
                updateTransfer(transferId) {
                    it.copy(status = "cancelled", error = "Cancelled", speedBps = 0, etaSeconds = 0)
                }
            }
        }
    }

    fun sendText(text: String) {
        val clean = text.trim().take(16_000)
        if (clean.isEmpty() || !isConnected()) return
        val id = UUID.randomUUID().toString()
        val ok = sendControlJson(
            JSONObject().apply {
                put("type", "text")
                put("id", id)
                put("fromId", localDeviceId)
                put("text", clean)
            },
        )
        if (ok) {
            onEvent(
                JSONObject().apply {
                    put("type", "text-message")
                    put(
                        "data",
                        JSONObject().apply {
                            put("id", id)
                            put("peerId", localDeviceId)
                            put("peerName", localDeviceName)
                            put("text", clean)
                            put("ts", System.currentTimeMillis())
                            put("direction", "out")
                        },
                    )
                },
            )
        }
    }

    fun sendRoomSignal(envelopeJson: String): Boolean {
        if (!isConnected()) return false
        val envelope = runCatching { JSONObject(envelopeJson) }.getOrNull() ?: return false
        return sendControlJson(
            JSONObject().apply {
                put("type", "room-signal")
                put("envelope", envelope)
            },
        )
    }

    fun queueOutgoingFiles(files: List<LocalFileDescriptor>) {
        if (!isConnected()) {
            onToast("Connect to a nearby device first.", "error")
            return
        }
        files.forEach { desc ->
            val transferId = "tx_${UUID.randomUUID().toString().replace("-", "").take(12)}"
            pendingOutgoing[transferId] = desc
            val transfer = NearbyTransfer(
                id = transferId,
                direction = "send",
                fileName = desc.name,
                mimeType = desc.mimeType,
                totalBytes = desc.size,
                transferredBytes = 0L,
                speedBps = 0L,
                etaSeconds = 0L,
                status = "awaiting-approval",
                peerName = remotePeerName,
            )
            transfers[transferId] = transfer
            onTransferUpdate(transfer)
            sendControlJson(
                JSONObject().apply {
                    put("type", "file-offer")
                    put("transferId", transferId)
                    put("fileName", desc.name)
                    put("mimeType", desc.mimeType)
                    put("totalBytes", desc.size)
                },
            )
        }
    }

    fun respondIncomingTransfer(transferId: String, accept: Boolean) {
        if (accept) {
            sendControlJson(
                JSONObject().apply {
                    put("type", "file-accept")
                    put("transferId", transferId)
                    put("offset", 0L)
                },
            )
            updateTransfer(transferId) { it.copy(status = "queued") }
        } else {
            sendControlJson(
                JSONObject().apply {
                    put("type", "file-decline")
                    put("transferId", transferId)
                },
            )
            updateTransfer(transferId) {
                it.copy(status = "cancelled", error = "Declined", speedBps = 0, etaSeconds = 0)
            }
        }
    }

    fun pauseTransfer(transferId: String) {
        pausedIds.add(transferId)
        updateTransfer(transferId) { it.copy(status = "paused", speedBps = 0, etaSeconds = 0) }
        sendControlJson(
            JSONObject().apply {
                put("type", "file-pause")
                put("transferId", transferId)
            },
        )
    }

    fun resumeTransfer(transferId: String) {
        pausedIds.remove(transferId)
        updateTransfer(transferId) { it.copy(status = "active") }
        sendControlJson(
            JSONObject().apply {
                put("type", "file-resume")
                put("transferId", transferId)
            },
        )
    }

    fun cancelTransfer(transferId: String) {
        cancelledIds.add(transferId)
        pausedIds.remove(transferId)
        pendingOutgoing.remove(transferId)
        updateTransfer(transferId) {
            it.copy(status = "cancelled", error = "Cancelled", speedBps = 0, etaSeconds = 0)
        }
        sendControlJson(
            JSONObject().apply {
                put("type", "file-cancel")
                put("transferId", transferId)
            },
        )
    }

    private fun sendFileOverDataSocket(transferId: String, desc: LocalFileDescriptor, startOffset: Long) {
        val targetIp = remotePeerIp ?: return
        activeTransfersCount.incrementAndGet()
        NearbyTransferService.startOrUpdate(
            context,
            "Sending ${desc.name}",
            "Connecting high-speed stream…",
            0,
        )

        var socket: Socket? = null
        try {
            socket = createSocket(boundNetwork).apply {
                tcpNoDelay = true
                sendBufferSize = SOCKET_BUFFER_BYTES
                connect(InetSocketAddress(targetIp, DATA_PORT), 10_000)
            }
            val out = DataOutputStream(socket.getOutputStream())
            val headerBytes = JSONObject().apply {
                put("token", sessionToken)
                put("transferId", transferId)
                put("fileName", desc.name)
                put("mimeType", desc.mimeType)
                put("totalBytes", desc.size)
                put("offset", startOffset)
            }.toString().toByteArray(Charsets.UTF_8)
            out.writeInt(headerBytes.size)
            out.write(headerBytes)
            out.flush()

            val resolver = context.contentResolver
            val input = resolver.openInputStream(desc.uri)
                ?: throw IllegalStateException("Cannot read selected file")

            input.use { stream ->
                if (startOffset > 0L) {
                    var toSkip = startOffset
                    while (toSkip > 0L) {
                        val skipped = stream.skip(toSkip)
                        if (skipped <= 0) break
                        toSkip -= skipped
                    }
                }
                val buffer = ByteArray(STREAM_BUFFER_BYTES)
                var sent = startOffset
                val startedNs = System.nanoTime()
                var lastEmitMs = 0L
                updateTransfer(transferId) { it.copy(status = "active", transferredBytes = sent) }

                while (true) {
                    if (cancelledIds.remove(transferId)) {
                        throw InterruptedException("Cancelled")
                    }
                    while (pausedIds.contains(transferId)) {
                        if (cancelledIds.remove(transferId)) {
                            throw InterruptedException("Cancelled")
                        }
                        Thread.sleep(120)
                    }
                    val n = stream.read(buffer)
                    if (n < 0) break
                    if (n == 0) continue
                    out.write(buffer, 0, n)
                    sent += n

                    val nowMs = System.currentTimeMillis()
                    if (nowMs - lastEmitMs >= EMIT_INTERVAL_MS) {
                        lastEmitMs = nowMs
                        val elapsedSec = ((System.nanoTime() - startedNs) / 1_000_000_000.0).coerceAtLeast(0.05)
                        val speed = ((sent - startOffset) / elapsedSec).toLong().coerceAtLeast(0L)
                        val remaining = (desc.size - sent).coerceAtLeast(0L)
                        val eta = if (speed > 0) remaining / speed else 0L
                        val pct = if (desc.size > 0) ((sent * 100) / desc.size).toInt() else 0
                        updateTransfer(transferId) {
                            it.copy(
                                status = "active",
                                transferredBytes = sent,
                                speedBps = speed,
                                etaSeconds = eta,
                            )
                        }
                        NearbyTransferService.startOrUpdate(
                            context,
                            "Sending ${desc.name}",
                            "${formatSpeedSimple(speed)} · $pct%",
                            pct,
                        )
                    }
                }
                out.flush()
                updateTransfer(transferId) {
                    it.copy(
                        status = "completed",
                        transferredBytes = desc.size.coerceAtLeast(sent),
                        speedBps = 0L,
                        etaSeconds = 0L,
                    )
                }
                onToast("Sent ${desc.name}", "success")
            }
        } catch (err: Exception) {
            if (err !is InterruptedException) {
                updateTransfer(transferId) {
                    it.copy(
                        status = "failed",
                        error = err.message ?: "Transfer interrupted",
                        speedBps = 0L,
                        etaSeconds = 0L,
                    )
                }
                onToast("Failed sending ${desc.name}", "error")
            }
        } finally {
            runCatching { socket?.close() }
            pendingResumeOffsets.remove(transferId)
            pausedIds.remove(transferId)
            if (activeTransfersCount.decrementAndGet() <= 0) {
                NearbyTransferService.stop(context)
            }
        }
    }

    private fun handleIncomingDataSocket(socket: Socket) {
        var transferId = ""
        var outHandle: ReceiveOutputHandle? = null
        activeTransfersCount.incrementAndGet()
        try {
            socket.tcpNoDelay = true
            socket.receiveBufferSize = SOCKET_BUFFER_BYTES
            val input = DataInputStream(socket.getInputStream())
            val headerLen = input.readInt()
            if (headerLen <= 0 || headerLen > 64 * 1024) return
            val headerBuf = ByteArray(headerLen)
            input.readFully(headerBuf)
            val header = JSONObject(String(headerBuf, Charsets.UTF_8))

            val token = header.optString("token", "")
            if (sessionToken.isNotEmpty() && token != sessionToken) return

            transferId = header.optString("transferId", "")
            val fileName = FileStorageHelper.sanitizeFileName(header.optString("fileName", "file"))
            val mimeType = header.optString("mimeType", "application/octet-stream")
            val totalBytes = header.optLong("totalBytes", 0L).coerceAtLeast(0L)
            if (transferId.isEmpty()) return

            outHandle = FileStorageHelper.openReceiveOutput(context, fileName, mimeType)
            val buffer = ByteArray(STREAM_BUFFER_BYTES)
            var received = 0L
            val startedNs = System.nanoTime()
            var lastEmitMs = 0L

            updateTransfer(transferId) {
                it.copy(status = "active", totalBytes = totalBytes, transferredBytes = 0L)
            }
            NearbyTransferService.startOrUpdate(
                context,
                "Receiving $fileName",
                "Streaming to Downloads/P2P Room…",
                0,
            )

            outHandle.outputStream.use { out ->
                while (true) {
                    if (cancelledIds.remove(transferId)) {
                        throw InterruptedException("Cancelled")
                    }
                    while (pausedIds.contains(transferId)) {
                        if (cancelledIds.remove(transferId)) {
                            throw InterruptedException("Cancelled")
                        }
                        Thread.sleep(120)
                    }
                    val n = input.read(buffer)
                    if (n < 0) break
                    if (n == 0) continue
                    out.write(buffer, 0, n)
                    received += n

                    val nowMs = System.currentTimeMillis()
                    if (nowMs - lastEmitMs >= EMIT_INTERVAL_MS) {
                        lastEmitMs = nowMs
                        val elapsedSec = ((System.nanoTime() - startedNs) / 1_000_000_000.0).coerceAtLeast(0.05)
                        val speed = (received / elapsedSec).toLong().coerceAtLeast(0L)
                        val remaining = (totalBytes - received).coerceAtLeast(0L)
                        val eta = if (speed > 0) remaining / speed else 0L
                        val pct = if (totalBytes > 0) ((received * 100) / totalBytes).toInt() else 0
                        updateTransfer(transferId) {
                            it.copy(
                                status = "active",
                                transferredBytes = received,
                                speedBps = speed,
                                etaSeconds = eta,
                            )
                        }
                        NearbyTransferService.startOrUpdate(
                            context,
                            "Receiving $fileName",
                            "${formatSpeedSimple(speed)} · $pct%",
                            pct,
                        )
                    }
                }
                out.flush()
            }

            if (totalBytes > 0L && received < totalBytes) {
                outHandle.discard()
                throw IllegalStateException("Connection dropped early")
            }

            outHandle.finalize()
            val savedUri = outHandle.uri.toString()
            updateTransfer(transferId) {
                it.copy(
                    status = "completed",
                    transferredBytes = received,
                    speedBps = 0L,
                    etaSeconds = 0L,
                    savedUri = savedUri,
                )
            }
            onToast("Saved $fileName to Downloads/P2P Room", "success")
        } catch (err: Exception) {
            outHandle?.discard()
            if (transferId.isNotEmpty() && err !is InterruptedException) {
                updateTransfer(transferId) {
                    it.copy(
                        status = "failed",
                        error = err.message ?: "Receive failed",
                        speedBps = 0L,
                        etaSeconds = 0L,
                    )
                }
                onToast("Failed receiving file", "error")
            }
        } finally {
            runCatching { socket.close() }
            pausedIds.remove(transferId)
            if (activeTransfersCount.decrementAndGet() <= 0) {
                NearbyTransferService.stop(context)
            }
        }
    }

    private fun updateTransfer(id: String, transform: (NearbyTransfer) -> NearbyTransfer) {
        val current = transfers[id] ?: return
        val next = transform(current).copy(updatedAt = System.currentTimeMillis())
        transfers[id] = next
        onTransferUpdate(next)
    }

    private fun sendControlJson(obj: JSONObject): Boolean {
        val writer = controlWriter ?: return false
        return try {
            synchronized(writer) {
                writer.write(obj.toString())
                writer.newLine()
                writer.flush()
            }
            true
        } catch (_: Exception) {
            false
        }
    }

    private fun createSocket(network: Network?): Socket {
        return network?.socketFactory?.createSocket() ?: Socket()
    }

    private fun formatSpeedSimple(bps: Long): String {
        return if (bps >= 1024 * 1024) {
            String.format("%.1f MB/s", bps / (1024.0 * 1024.0))
        } else {
            "${(bps / 1024).coerceAtLeast(1)} KB/s"
        }
    }

    companion object {
        const val CONTROL_PORT = 48210
        const val DATA_PORT = 48211
        private const val STREAM_BUFFER_BYTES = 512 * 1024 // 512 KB native stream buffer
        private const val SOCKET_BUFFER_BYTES = 1024 * 1024 // 1 MB TCP socket buffer
        private const val EMIT_INTERVAL_MS = 250L // ~4 Hz UI updates
        private const val MAX_CONTROL_LINE_CHARS = 256 * 1024
    }
}
