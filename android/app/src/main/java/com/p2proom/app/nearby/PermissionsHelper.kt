package com.p2proom.app.nearby

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.location.LocationManager
import android.os.Build
import androidx.core.content.ContextCompat
import com.p2proom.app.model.NearbyPermissionsState

object PermissionsHelper {

    fun requiredNearbyPermissions(): List<String> {
        val list = mutableListOf<String>()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            list.add(Manifest.permission.NEARBY_WIFI_DEVICES)
            list.add(Manifest.permission.POST_NOTIFICATIONS)
        } else {
            list.add(Manifest.permission.ACCESS_FINE_LOCATION)
        }
        if (Build.VERSION.SDK_INT <= Build.VERSION_CODES.P) {
            list.add(Manifest.permission.WRITE_EXTERNAL_STORAGE)
        }
        return list
    }

    fun getPermissionsState(context: Context): NearbyPermissionsState {
        val required = requiredNearbyPermissions()
        val missing = required.filter { perm ->
            ContextCompat.checkSelfPermission(context, perm) != PackageManager.PERMISSION_GRANTED
        }
        // Only Wi-Fi Direct / notification critical permissions block scanning
        val blockingMissing = missing.filter { it != Manifest.permission.POST_NOTIFICATIONS }
        val needsLocationToggle = if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
            !isLocationEnabled(context)
        } else {
            false
        }
        return NearbyPermissionsState(
            granted = blockingMissing.isEmpty(),
            missing = missing,
            needsLocationToggle = needsLocationToggle,
            androidSdk = Build.VERSION.SDK_INT,
        )
    }

    fun isLocationEnabled(context: Context): Boolean {
        val lm = context.getSystemService(Context.LOCATION_SERVICE) as? LocationManager ?: return true
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            lm.isLocationEnabled
        } else {
            @Suppress("DEPRECATION")
            lm.isProviderEnabled(LocationManager.GPS_PROVIDER) ||
                lm.isProviderEnabled(LocationManager.NETWORK_PROVIDER)
        }
    }
}
