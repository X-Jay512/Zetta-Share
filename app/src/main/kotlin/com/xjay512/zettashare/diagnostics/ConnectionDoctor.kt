package com.xjay512.zettashare.diagnostics

import android.content.Context
import android.os.Build
import com.xjay512.zettashare.BuildConfig
import com.xjay512.zettashare.data.HistoryDatabase
import com.xjay512.zettashare.nfc.NfcReaderHelper
import com.xjay512.zettashare.platform.PermissionHelper
import dev.offlineshare.protocol.DiagnosticScrubber
import dev.offlineshare.transport.CandidateFailureLog
import dev.offlineshare.transport.ConnectionManager
import dev.offlineshare.transport.NearbyRadarManager
import dev.offlineshare.transport.NetworkRequirements
import dev.offlineshare.transport.TransportPreference
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * Exports a strictly scrubbed, zero-PII diagnostic snapshot for troubleshooting transfers.
 * Redacts filenames, full paths, SSIDs, passphrases, tokens, peer names, and raw host IPs.
 */
object ConnectionDoctor {
    fun buildScrubbedReport(
        context: Context,
        connectionManager: ConnectionManager,
        radarManager: NearbyRadarManager,
        historyDb: HistoryDatabase,
        recentFailureLogs: List<CandidateFailureLog>,
        transportPreference: TransportPreference,
    ): String {
        val sb = StringBuilder(1024)
        val utcFmt = SimpleDateFormat("yyyy-MM-dd HH:mm:ss 'UTC'", Locale.US).apply {
            timeZone = TimeZone.getTimeZone("UTC")
        }

        sb.appendLine("=== Zetta Share Connection Doctor ===")
        sb.appendLine("Timestamp: ${utcFmt.format(Date())}")
        sb.appendLine("App: ${BuildConfig.VERSION_NAME} (debug=${BuildConfig.DEBUG})")
        sb.appendLine("Android: SDK=${Build.VERSION.SDK_INT} (release=${Build.VERSION.RELEASE}), ABI=${Build.SUPPORTED_ABIS.firstOrNull() ?: "unknown"}")
        sb.appendLine("Transport Preference: $transportPreference")
        sb.appendLine()

        sb.appendLine("-- Radio & Permission State --")
        sb.appendLine("Wi-Fi Enabled: ${NetworkRequirements.isWifiEnabled(context)}")
        sb.appendLine("Location Toggle: ${NetworkRequirements.isLocationEnabled(context)}")
        sb.appendLine("Active VPN: ${NetworkRequirements.hasActiveVpn(context)}")
        sb.appendLine("Local Network Permission: ${PermissionHelper.hasLocalNetworkPermission(context)}")
        sb.appendLine("Nearby Wi-Fi Permission: ${PermissionHelper.hasNearbyWifiPermission(context)}")
        sb.appendLine("NFC: supported=${NfcReaderHelper.isHardwareSupported(context)}, enabled=${NfcReaderHelper.isNfcEnabled(context)}")
        sb.appendLine(
            "BLE Radar: supported=${radarManager.isBleSupported()}, enabled=${radarManager.isBluetoothEnabled()}, " +
                "scanPerm=${PermissionHelper.hasBleScanPermission(context)}, advPerm=${PermissionHelper.hasBleAdvertisePermission(context)}",
        )
        sb.appendLine("Notifications Permission: ${PermissionHelper.hasNotificationPermission(context)}")

        val blockers = connectionManager.collectMissingRequirements(transportPreference)
        sb.appendLine("Active Blockers: ${if (blockers.isEmpty()) "none" else blockers.joinToString()}")
        sb.appendLine()

        sb.appendLine("-- Last Candidate Attempt Logs (Scrubbed) --")
        if (recentFailureLogs.isEmpty()) {
            sb.appendLine("none")
        } else {
            for (log in recentFailureLogs) {
                sb.appendLine("${log.transportType} | ${log.stage} | ${DiagnosticScrubber.scrubLine(log.reasonCode)} | ${log.elapsedMs}ms")
            }
        }
        sb.appendLine()

        sb.appendLine("-- Recent Transfer Summary (No Filenames / No Peer Names) --")
        val recent = runCatching { historyDb.listTransfers(limit = 10) }.getOrDefault(emptyList())
        if (recent.isEmpty()) {
            sb.appendLine("none")
        } else {
            for (rec in recent) {
                val cleanErr = rec.errorMessage?.let(DiagnosticScrubber::scrubLine).orEmpty()
                sb.appendLine(
                    "${utcFmt.format(Date(rec.createdUtcMs))} | ${rec.direction} | ${rec.transportLabel} | " +
                        "files=${rec.totalFiles} | bytes=${rec.totalBytes} | status=${rec.status}" +
                        if (cleanErr.isNotEmpty()) " | err=$cleanErr" else "",
                )
            }
        }
        return sb.toString()
    }
}
