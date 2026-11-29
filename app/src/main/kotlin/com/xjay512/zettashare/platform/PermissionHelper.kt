package com.xjay512.zettashare.platform

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.content.ContextCompat
import dev.offlineshare.transport.NetworkRequirements

object PermissionHelper {
    fun hasLocalNetworkPermission(context: Context): Boolean =
        NetworkRequirements.hasLocalNetworkPermission(context)

    fun localNetworkPermissionNameOrNull(): String? =
        if (Build.VERSION.SDK_INT >= 37) Manifest.permission.ACCESS_LOCAL_NETWORK else null

    fun hasNearbyWifiPermission(context: Context): Boolean =
        NetworkRequirements.hasNearbyWifiPermission(context)

    fun nearbyWifiPermissionName(): String =
        NetworkRequirements.nearbyWifiPermissionName()

    fun isWifiEnabled(context: Context): Boolean =
        NetworkRequirements.isWifiEnabled(context)

    fun hasBleScanPermission(context: Context): Boolean =
        NetworkRequirements.hasBleScanPermission(context)

    fun hasBleAdvertisePermission(context: Context): Boolean =
        NetworkRequirements.hasBleAdvertisePermission(context)

    fun requiredBleScanPermissions(): Array<String> =
        NetworkRequirements.requiredBleScanPermissions()

    fun requiredBleHostPermissions(): Array<String> =
        NetworkRequirements.requiredBleHostPermissions()

    fun isLocationEnabled(context: Context): Boolean =
        NetworkRequirements.isLocationEnabled(context)

    fun hasActiveVpn(context: Context): Boolean =
        NetworkRequirements.hasActiveVpn(context)

    fun hasCameraPermission(context: Context): Boolean =
        ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.CAMERA,
        ) == PackageManager.PERMISSION_GRANTED

    fun hasNotificationPermission(context: Context): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return true
        return ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.POST_NOTIFICATIONS,
        ) == PackageManager.PERMISSION_GRANTED
    }

    fun notificationPermissionNameOrNull(): String? =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) Manifest.permission.POST_NOTIFICATIONS else null

    fun hasLegacyStorageWritePermission(context: Context): Boolean {
        if (Build.VERSION.SDK_INT > Build.VERSION_CODES.P) return true
        return ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.WRITE_EXTERNAL_STORAGE,
        ) == PackageManager.PERMISSION_GRANTED
    }

    fun legacyWritePermissionNameOrNull(): String? =
        if (Build.VERSION.SDK_INT <= Build.VERSION_CODES.P) Manifest.permission.WRITE_EXTERNAL_STORAGE else null

    fun hasLegacyStorageReadPermission(context: Context): Boolean {
        if (Build.VERSION.SDK_INT > 32) return false
        return ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.READ_EXTERNAL_STORAGE,
        ) == PackageManager.PERMISSION_GRANTED
    }

    fun legacyReadPermissionNameOrNull(): String? =
        if (Build.VERSION.SDK_INT <= 32) Manifest.permission.READ_EXTERNAL_STORAGE else null

    fun openWifiPanelOrSettings(context: Context) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val panelOk = launchAction(context, Settings.Panel.ACTION_WIFI)
            if (panelOk) return
        }
        if (!launchAction(context, Settings.ACTION_WIFI_SETTINGS)) {
            openAppSettings(context)
        }
    }

    fun openLocationSettings(context: Context) {
        if (!launchAction(context, Settings.ACTION_LOCATION_SOURCE_SETTINGS)) {
            openAppSettings(context)
        }
    }

    fun openVpnSettings(context: Context) {
        if (!launchAction(context, Settings.ACTION_VPN_SETTINGS)) {
            if (!launchAction(context, Settings.ACTION_WIRELESS_SETTINGS)) {
                openAppSettings(context)
            }
        }
    }

    fun openHotspotSettings(context: Context) {
        if (!launchAction(context, Settings.ACTION_WIRELESS_SETTINGS)) {
            openAppSettings(context)
        }
    }

    fun openBluetoothSettings(context: Context) {
        if (!launchAction(context, Settings.ACTION_BLUETOOTH_SETTINGS)) {
            openAppSettings(context)
        }
    }

    private fun launchAction(context: Context, action: String): Boolean {
        return runCatching {
            val intent = Intent(action).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(intent)
        }.isSuccess
    }

    fun openAppSettings(context: Context) {
        val intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
            data = Uri.fromParts("package", context.packageName, null)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        runCatching { context.startActivity(intent) }
    }
}
