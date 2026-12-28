package com.p2proom.app

import android.content.Intent
import android.net.Uri
import android.provider.Settings
import android.webkit.JavascriptInterface
import com.p2proom.app.nearby.FileStorageHelper
import com.p2proom.app.nearby.NearbyCoordinator

class P2PNativeBridge(
    private val activity: MainActivity,
    private val coordinator: NearbyCoordinator,
) {
    @JavascriptInterface
    fun getState(): String = coordinator.getStateSnapshot().toJson().toString()

    @JavascriptInterface
    fun requestPermissions() {
        activity.runOnUiThread { activity.requestNearbyPermissions() }
    }

    @JavascriptInterface
    fun openAppSettings() {
        activity.runOnUiThread {
            val intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                data = Uri.fromParts("package", activity.packageName, null)
            }
            runCatching { activity.startActivity(intent) }
        }
    }

    @JavascriptInterface
    fun openLocationSettings() {
        activity.runOnUiThread {
            runCatching { activity.startActivity(Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS)) }
        }
    }

    @JavascriptInterface
    fun openWifiSettings() {
        activity.runOnUiThread {
            runCatching { activity.startActivity(Intent(Settings.ACTION_WIFI_SETTINGS)) }
        }
    }

    @JavascriptInterface
    fun setDeviceName(name: String) {
        coordinator.setDeviceName(name)
    }

    @JavascriptInterface
    fun setVisible(visible: Boolean) {
        coordinator.setVisible(visible)
    }

    @JavascriptInterface
    fun startDiscovery() {
        coordinator.startDiscovery()
    }

    @JavascriptInterface
    fun stopDiscovery() {
        coordinator.stopDiscovery()
    }

    @JavascriptInterface
    fun connectPeer(peerId: String) {
        coordinator.connectPeer(peerId)
    }

    @JavascriptInterface
    fun disconnectPeer() {
        coordinator.disconnectPeer()
    }

    @JavascriptInterface
    fun respondPairRequest(requestId: String, accept: Boolean) {
        // Explicit user approval hook for future bidirectional pairing dialogs
        if (!accept) coordinator.disconnectPeer()
    }

    @JavascriptInterface
    fun startHotspot() {
        activity.runOnUiThread { coordinator.startHotspot() }
    }

    @JavascriptInterface
    fun stopHotspot() {
        activity.runOnUiThread { coordinator.stopHotspot() }
    }

    @JavascriptInterface
    fun joinHotspotQr(qrPayload: String) {
        coordinator.joinHotspotQr(qrPayload)
    }

    @JavascriptInterface
    fun pickAndSendFiles() {
        activity.runOnUiThread { activity.launchFilePicker() }
    }

    @JavascriptInterface
    fun pickAndSendMedia() {
        activity.runOnUiThread { activity.launchMediaPicker() }
    }

    @JavascriptInterface
    fun pickAndSendFolder() {
        activity.runOnUiThread { activity.launchFolderPicker() }
    }

    @JavascriptInterface
    fun sendPendingSharedFiles() {
        coordinator.sendPendingSharedFiles()
    }

    @JavascriptInterface
    fun sendText(text: String) {
        coordinator.transferEngine.sendText(text)
    }

    @JavascriptInterface
    fun respondTransfer(transferId: String, accept: Boolean) {
        coordinator.transferEngine.respondIncomingTransfer(transferId, accept)
    }

    @JavascriptInterface
    fun pauseTransfer(transferId: String) {
        coordinator.transferEngine.pauseTransfer(transferId)
    }

    @JavascriptInterface
    fun resumeTransfer(transferId: String) {
        coordinator.transferEngine.resumeTransfer(transferId)
    }

    @JavascriptInterface
    fun cancelTransfer(transferId: String) {
        coordinator.transferEngine.cancelTransfer(transferId)
    }

    @JavascriptInterface
    fun clearCompletedTransfers() {
        coordinator.transferEngine.clearCompleted()
        coordinator.emitState()
    }

    @JavascriptInterface
    fun openReceivedFile(uri: String, mimeType: String) {
        FileStorageHelper.openFileIntent(activity, uri, mimeType)
    }

    @JavascriptInterface
    fun shareReceivedFile(uri: String, mimeType: String) {
        FileStorageHelper.shareFileIntent(activity, uri, mimeType)
    }

    @JavascriptInterface
    fun sendRoomSignal(envelopeJson: String): Boolean {
        return coordinator.transferEngine.sendRoomSignal(envelopeJson)
    }

    @JavascriptInterface
    fun setThemeBars(bgHex: String, isDark: Boolean) {
        activity.runOnUiThread { activity.applySystemBarTheme(bgHex, isDark) }
    }

    @JavascriptInterface
    fun vibrate(kind: String) {
        coordinator.vibrate(kind)
    }
}
