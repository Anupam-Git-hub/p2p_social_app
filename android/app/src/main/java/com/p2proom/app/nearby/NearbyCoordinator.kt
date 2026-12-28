package com.p2proom.app.nearby

import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.WifiManager
import android.net.wifi.WifiNetworkSpecifier
import android.net.wifi.p2p.WifiP2pConfig
import android.net.wifi.p2p.WifiP2pDevice
import android.net.wifi.p2p.WifiP2pInfo
import android.net.wifi.p2p.WifiP2pManager
import android.net.wifi.p2p.WifiP2pWpsInfo
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import com.p2proom.app.model.NearbyDevice
import com.p2proom.app.model.NearbyHotspotInfo
import com.p2proom.app.model.NearbyStateSnapshot
import org.json.JSONObject
import java.net.Inet4Address
import java.net.NetworkInterface
import java.util.UUID

class NearbyCoordinator(
    private val context: Context,
    private val onEvent: (JSONObject) -> Unit,
) {
    private val mainHandler = Handler(Looper.getMainLooper())
    private val wifiManager = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
    private val connectivityManager = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
    private val p2pManager: WifiP2pManager? = context.getSystemService(Context.WIFI_P2P_SERVICE) as? WifiP2pManager
    private var p2pChannel: WifiP2pManager.Channel? = null

    private var deviceId: String = "and_${UUID.randomUUID().toString().replace("-", "").take(8)}"
    private var deviceName: String = Build.MODEL?.take(28) ?: "Android Phone"
    private var isVisible: Boolean = true
    private var isScanning: Boolean = false
    private var activeTransport: String? = null // "wifi-direct" | "hotspot"
    private var connectedPeer: NearbyDevice? = null
    private val discoveredPeers = linkedMapOf<String, NearbyDevice>()
    private var hotspotReservation: WifiManager.LocalOnlyHotspotReservation? = null
    private var hotspotInfo: NearbyHotspotInfo? = null
    private var networkCallback: ConnectivityManager.NetworkCallback? = null
    private val pendingSharedFiles = mutableListOf<LocalFileDescriptor>()
    private var receiverRegistered = false

    val transferEngine = HighSpeedTransferEngine(
        context = context,
        onEvent = onEvent,
        onTransferUpdate = { transfer ->
            onEvent(
                JSONObject().apply {
                    put("type", "transfer")
                    put("data", transfer.toJson())
                },
            )
        },
        onPeerAuthenticated = { peerName, remoteIp ->
            connectedPeer = NearbyDevice(
                id = remoteIp.ifBlank { "peer" },
                name = peerName,
                address = remoteIp,
                transport = activeTransport ?: "wifi-direct",
                status = "connected",
            )
            vibrate("success")
            emitState()
        },
        onConnectionClosed = {
            connectedPeer = null
            emitState()
        },
        onToast = { msg, tone ->
            emitToast(msg, tone)
        },
    )

    private val p2pReceiver = object : BroadcastReceiver() {
        @SuppressLint("MissingPermission")
        override fun onReceive(ctx: Context?, intent: Intent?) {
            when (intent?.action) {
                WifiP2pManager.WIFI_P2P_STATE_CHANGED_ACTION -> {
                    emitState()
                }
                WifiP2pManager.WIFI_P2P_PEERS_CHANGED_ACTION -> {
                    if (!PermissionsHelper.getPermissionsState(context).granted) return
                    p2pManager?.requestPeers(p2pChannel) { peerList ->
                        discoveredPeers.clear()
                        for (device in peerList.deviceList) {
                            val statusStr = when (device.status) {
                                WifiP2pDevice.CONNECTED -> "connected"
                                WifiP2pDevice.INVITED -> "invited"
                                else -> "discovered"
                            }
                            discoveredPeers[device.deviceAddress] = NearbyDevice(
                                id = device.deviceAddress,
                                name = device.deviceName.ifBlank { "Android Device" },
                                address = device.deviceAddress,
                                transport = "wifi-direct",
                                status = statusStr,
                                isGroupOwner = device.isGroupOwner,
                            )
                        }
                        emitState()
                    }
                }
                WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION -> {
                    p2pManager?.requestConnectionInfo(p2pChannel) { info: WifiP2pInfo? ->
                        if (info != null && info.groupFormed) {
                            activeTransport = "wifi-direct"
                            transferEngine.startServers()
                            val goIp = info.groupOwnerAddress?.hostAddress ?: return@requestConnectionInfo
                            if (!info.isGroupOwner) {
                                transferEngine.setSessionToken("")
                                transferEngine.connectToHost(goIp, "", null)
                            }
                            emitState()
                        } else if (activeTransport == "wifi-direct") {
                            connectedPeer = null
                            activeTransport = null
                            emitState()
                        }
                    }
                }
            }
        }
    }

    init {
        transferEngine.setLocalIdentity(deviceId, deviceName)
        p2pChannel = p2pManager?.initialize(context, Looper.getMainLooper(), null)
        NearbyTransferService.onCancelRequested = { transferEngine.cancelAllActive() }
        registerReceiverIfNeeded()
        transferEngine.startServers()
    }

    private fun registerReceiverIfNeeded() {
        if (receiverRegistered) return
        val filter = IntentFilter().apply {
            addAction(WifiP2pManager.WIFI_P2P_STATE_CHANGED_ACTION)
            addAction(WifiP2pManager.WIFI_P2P_PEERS_CHANGED_ACTION)
            addAction(WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION)
        }
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                context.registerReceiver(p2pReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
            } else {
                context.registerReceiver(p2pReceiver, filter)
            }
            receiverRegistered = true
        }
    }

    fun getStateSnapshot(): NearbyStateSnapshot = NearbyStateSnapshot(
        available = true,
        deviceName = deviceName,
        visible = isVisible,
        scanning = isScanning,
        wifiEnabled = wifiManager.isWifiEnabled,
        transport = activeTransport,
        connectedPeer = connectedPeer,
        peers = discoveredPeers.values.toList(),
        transfers = transferEngine.listTransfers(),
        hotspot = hotspotInfo,
        permissions = PermissionsHelper.getPermissionsState(context),
        pendingShareCount = pendingSharedFiles.size,
    )

    fun emitState() {
        onEvent(
            JSONObject().apply {
                put("type", "state")
                put("data", getStateSnapshot().toJson())
            },
        )
    }

    fun emitToast(message: String, tone: String = "info") {
        onEvent(
            JSONObject().apply {
                put("type", "toast")
                put(
                    "data",
                    JSONObject().apply {
                        put("message", message)
                        put("tone", tone)
                    },
                )
            },
        )
    }

    fun setDeviceName(name: String) {
        val clean = name.trim().take(32)
        if (clean.isEmpty()) return
        deviceName = clean
        transferEngine.setLocalIdentity(deviceId, clean)
        emitState()
    }

    fun setVisible(visible: Boolean) {
        isVisible = visible
        if (!visible) stopDiscovery()
        emitState()
    }

    @SuppressLint("MissingPermission")
    fun startDiscovery() {
        val perm = PermissionsHelper.getPermissionsState(context)
        if (!perm.granted || perm.needsLocationToggle) {
            emitState()
            return
        }
        isScanning = true
        transferEngine.startServers()
        p2pManager?.discoverPeers(
            p2pChannel,
            object : WifiP2pManager.ActionListener {
                override fun onSuccess() {
                    emitState()
                }

                override fun onFailure(reason: Int) {
                    isScanning = false
                    val detail = when (reason) {
                        WifiP2pManager.P2P_UNSUPPORTED -> "Wi-Fi Direct not supported on this device. Use Start Hotspot instead."
                        WifiP2pManager.BUSY -> "Wi-Fi Direct is busy. Try again or use Start Hotspot."
                        else -> "Could not start Wi-Fi Direct scan. Use Start Hotspot + QR instead."
                    }
                    emitToast(detail, "error")
                    emitState()
                }
            },
        ) ?: run {
            isScanning = false
            emitToast("Wi-Fi Direct unavailable. Use Start Hotspot instead.", "error")
            emitState()
        }
    }

    @SuppressLint("MissingPermission")
    fun stopDiscovery() {
        isScanning = false
        runCatching { p2pManager?.stopPeerDiscovery(p2pChannel, null) }
        emitState()
    }

    @SuppressLint("MissingPermission")
    fun connectPeer(peerAddress: String) {
        val perm = PermissionsHelper.getPermissionsState(context)
        if (!perm.granted) {
            emitToast("Grant nearby Wi-Fi permissions first.", "error")
            return
        }
        val config = WifiP2pConfig().apply {
            deviceAddress = peerAddress
            wps.setup = WifiP2pWpsInfo.PBC
        }
        discoveredPeers[peerAddress]?.let { existing ->
            discoveredPeers[peerAddress] = existing.copy(status = "connecting")
            emitState()
        }
        p2pManager?.connect(
            p2pChannel,
            config,
            object : WifiP2pManager.ActionListener {
                override fun onSuccess() {
                    emitToast("Pairing request sent…", "info")
                }

                override fun onFailure(reason: Int) {
                    discoveredPeers[peerAddress]?.let { existing ->
                        discoveredPeers[peerAddress] = existing.copy(status = "discovered")
                    }
                    emitToast("Wi-Fi Direct pairing failed. Try Hotspot QR fallback.", "error")
                    emitState()
                }
            },
        )
    }

    fun disconnectPeer() {
        transferEngine.disconnect()
        connectedPeer = null
        if (activeTransport == "wifi-direct") {
            runCatching { p2pManager?.removeGroup(p2pChannel, null) }
        }
        activeTransport = null
        unregisterHotspotNetworkCallback()
        emitState()
    }

    @SuppressLint("MissingPermission")
    fun startHotspot() {
        val perm = PermissionsHelper.getPermissionsState(context)
        if (!perm.granted) {
            emitToast("Grant nearby Wi-Fi permissions to start hotspot.", "error")
            return
        }
        if (hotspotReservation != null && hotspotInfo != null) {
            emitState()
            return
        }
        runCatching {
            wifiManager.startLocalOnlyHotspot(
                object : WifiManager.LocalOnlyHotspotCallback() {
                    override fun onStarted(reservation: WifiManager.LocalOnlyHotspotReservation?) {
                        hotspotReservation = reservation
                        val (ssid, pass) = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                            val config = reservation?.softApConfiguration
                            @Suppress("DEPRECATION")
                            val apSsid = config?.ssid ?: "P2PRoom-Hotspot"
                            val apPass = config?.passphrase ?: ""
                            apSsid to apPass
                        } else {
                            @Suppress("DEPRECATION")
                            val legacyCfg = reservation?.wifiConfiguration
                            @Suppress("DEPRECATION")
                            val apSsid = legacyCfg?.SSID ?: "P2PRoom-Hotspot"
                            @Suppress("DEPRECATION")
                            val apPass = legacyCfg?.preSharedKey ?: ""
                            apSsid to apPass
                        }
                        val token = UUID.randomUUID().toString().replace("-", "").take(16)
                        val hostIp = findLocalHotspotIp() ?: "192.168.43.1"
                        activeTransport = "hotspot"
                        transferEngine.setSessionToken(token)
                        transferEngine.startServers()

                        val qrJson = JSONObject().apply {
                            put("v", 1)
                            put("ssid", ssid)
                            put("pass", pass)
                            put("ip", hostIp)
                            put("cPort", HighSpeedTransferEngine.CONTROL_PORT)
                            put("dPort", HighSpeedTransferEngine.DATA_PORT)
                            put("tok", token)
                            put("name", deviceName)
                        }
                        hotspotInfo = NearbyHotspotInfo(
                            active = true,
                            ssid = ssid,
                            passphrase = pass,
                            hostIp = hostIp,
                            controlPort = HighSpeedTransferEngine.CONTROL_PORT,
                            dataPort = HighSpeedTransferEngine.DATA_PORT,
                            token = token,
                            qrPayload = "P2PNEARBY:$qrJson",
                        )
                        emitToast("Local hotspot ready — show QR to the other phone.", "success")
                        emitState()
                    }

                    override fun onStopped() {
                        hotspotReservation = null
                        hotspotInfo = null
                        emitState()
                    }

                    override fun onFailed(reason: Int) {
                        hotspotReservation = null
                        hotspotInfo = null
                        emitToast("Could not start Local-Only Hotspot (reason $reason).", "error")
                        emitState()
                    }
                },
                mainHandler,
            )
        }.onFailure { err ->
            emitToast("Hotspot failed: ${err.message ?: "unavailable"}", "error")
        }
    }

    fun stopHotspot() {
        runCatching { hotspotReservation?.close() }
        hotspotReservation = null
        hotspotInfo = null
        if (activeTransport == "hotspot") activeTransport = null
        emitState()
    }

    fun joinHotspotQr(qrPayload: String) {
        val raw = qrPayload.trim()
        if (!raw.startsWith("P2PNEARBY:")) {
            emitToast("Invalid hotspot QR code.", "error")
            return
        }
        val json = runCatching { JSONObject(raw.removePrefix("P2PNEARBY:")) }.getOrNull() ?: run {
            emitToast("Could not read hotspot pairing code.", "error")
            return
        }
        val ssid = json.optString("ssid", "")
        val pass = json.optString("pass", "")
        val ip = json.optString("ip", "")
        val token = json.optString("tok", "")
        if (ssid.isEmpty() || ip.isEmpty() || token.isEmpty()) {
            emitToast("Incomplete hotspot pairing data.", "error")
            return
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            unregisterHotspotNetworkCallback()
            val specifier = WifiNetworkSpecifier.Builder()
                .setSsid(ssid)
                .apply { if (pass.isNotEmpty()) setWpa2Passphrase(pass) }
                .build()
            val request = NetworkRequest.Builder()
                .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                .setNetworkSpecifier(specifier)
                .build()
            val cb = object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    activeTransport = "hotspot"
                    transferEngine.connectToHost(ip, token, network)
                    emitState()
                }

                override fun onUnavailable() {
                    emitToast("Could not join hotspot $ssid.", "error")
                    emitState()
                }

                override fun onLost(network: Network) {
                    if (activeTransport == "hotspot") {
                        connectedPeer = null
                        activeTransport = null
                        emitState()
                    }
                }
            }
            networkCallback = cb
            connectivityManager.requestNetwork(request, cb)
        } else {
            emitToast("Connect to Wi-Fi '$ssid' in Settings, then try again.", "info")
        }
    }

    fun queueSharedFiles(files: List<LocalFileDescriptor>) {
        if (files.isEmpty()) return
        pendingSharedFiles.addAll(files)
        val label = if (files.size == 1) files[0].name else "${files.size} files"
        onEvent(
            JSONObject().apply {
                put("type", "shared-files")
                put(
                    "data",
                    JSONObject().apply {
                        put("count", pendingSharedFiles.size)
                        put("label", label)
                    },
                )
            },
        )
        emitState()
    }

    fun sendPendingSharedFiles() {
        if (pendingSharedFiles.isEmpty()) return
        val copy = pendingSharedFiles.toList()
        pendingSharedFiles.clear()
        transferEngine.queueOutgoingFiles(copy)
        emitState()
    }

    fun vibrate(kind: String) {
        runCatching {
            val durationMs = if (kind == "success") 35L else 18L
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val vm = context.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as? VibratorManager
                vm?.defaultVibrator?.vibrate(
                    VibrationEffect.createOneShot(durationMs, VibrationEffect.DEFAULT_AMPLITUDE),
                )
            } else {
                @Suppress("DEPRECATION")
                val v = context.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
                v?.vibrate(VibrationEffect.createOneShot(durationMs, VibrationEffect.DEFAULT_AMPLITUDE))
            }
        }
    }

    private fun unregisterHotspotNetworkCallback() {
        networkCallback?.let { cb ->
            runCatching { connectivityManager.unregisterNetworkCallback(cb) }
        }
        networkCallback = null
    }

    private fun findLocalHotspotIp(): String? {
        runCatching {
            val interfaces = NetworkInterface.getNetworkInterfaces() ?: return null
            for (iface in interfaces) {
                if (!iface.isUp || iface.isLoopback) continue
                if (!iface.name.contains("ap", ignoreCase = true) &&
                    !iface.name.contains("wlan", ignoreCase = true) &&
                    !iface.name.contains("swlan", ignoreCase = true)
                ) continue
                for (addr in iface.inetAddresses) {
                    if (addr is Inet4Address && !addr.isLoopbackAddress) {
                        val ip = addr.hostAddress ?: continue
                        if (ip.startsWith("192.168.")) return ip
                    }
                }
            }
        }
        return null
    }

    fun destroy() {
        stopDiscovery()
        stopHotspot()
        unregisterHotspotNetworkCallback()
        transferEngine.disconnect()
        transferEngine.stopServers()
        if (receiverRegistered) {
            runCatching { context.unregisterReceiver(p2pReceiver) }
            receiverRegistered = false
        }
    }
}
