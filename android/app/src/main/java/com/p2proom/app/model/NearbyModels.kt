package com.p2proom.app.model

import org.json.JSONArray
import org.json.JSONObject

data class NearbyDevice(
    val id: String,
    val name: String,
    val address: String,
    val transport: String, // "wifi-direct" | "hotspot"
    val status: String, // "discovered" | "connecting" | "invited" | "connected"
    val isGroupOwner: Boolean = false,
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("id", id)
        put("name", name)
        put("address", address)
        put("transport", transport)
        put("status", status)
        put("isGroupOwner", isGroupOwner)
    }
}

data class NearbyTransfer(
    val id: String,
    val direction: String, // "send" | "receive"
    val fileName: String,
    val mimeType: String,
    val totalBytes: Long,
    val transferredBytes: Long,
    val speedBps: Long,
    val etaSeconds: Long,
    val status: String, // "queued" | "awaiting-approval" | "active" | "paused" | "completed" | "failed" | "cancelled"
    val peerName: String,
    val savedUri: String? = null,
    val error: String? = null,
    val updatedAt: Long = System.currentTimeMillis(),
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("id", id)
        put("direction", direction)
        put("fileName", fileName)
        put("mimeType", mimeType)
        put("totalBytes", totalBytes)
        put("transferredBytes", transferredBytes)
        put("speedBps", speedBps)
        put("etaSeconds", etaSeconds)
        put("status", status)
        put("peerName", peerName)
        if (!savedUri.isNullOrEmpty()) put("savedUri", savedUri)
        if (!error.isNullOrEmpty()) put("error", error)
        put("updatedAt", updatedAt)
    }
}

data class NearbyHotspotInfo(
    val active: Boolean,
    val ssid: String,
    val passphrase: String,
    val hostIp: String,
    val controlPort: Int,
    val dataPort: Int,
    val token: String,
    val qrPayload: String,
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("active", active)
        put("ssid", ssid)
        put("passphrase", passphrase)
        put("hostIp", hostIp)
        put("controlPort", controlPort)
        put("dataPort", dataPort)
        put("token", token)
        put("qrPayload", qrPayload)
    }
}

data class NearbyPermissionsState(
    val granted: Boolean,
    val missing: List<String>,
    val needsLocationToggle: Boolean,
    val androidSdk: Int,
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("granted", granted)
        put("missing", JSONArray(missing))
        put("needsLocationToggle", needsLocationToggle)
        put("androidSdk", androidSdk)
    }
}

data class NearbyStateSnapshot(
    val available: Boolean = true,
    val deviceName: String,
    val visible: Boolean,
    val scanning: Boolean,
    val wifiEnabled: Boolean,
    val transport: String?,
    val connectedPeer: NearbyDevice?,
    val peers: List<NearbyDevice>,
    val transfers: List<NearbyTransfer>,
    val hotspot: NearbyHotspotInfo?,
    val permissions: NearbyPermissionsState,
    val pendingShareCount: Int,
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("available", available)
        put("deviceName", deviceName)
        put("visible", visible)
        put("scanning", scanning)
        put("wifiEnabled", wifiEnabled)
        if (transport != null) put("transport", transport) else put("transport", JSONObject.NULL)
        if (connectedPeer != null) put("connectedPeer", connectedPeer.toJson()) else put("connectedPeer", JSONObject.NULL)
        put("peers", JSONArray().apply { peers.forEach { put(it.toJson()) } })
        put("transfers", JSONArray().apply { transfers.forEach { put(it.toJson()) } })
        if (hotspot != null) put("hotspot", hotspot.toJson()) else put("hotspot", JSONObject.NULL)
        put("permissions", permissions.toJson())
        put("pendingShareCount", pendingShareCount)
    }
}
