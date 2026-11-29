package com.xjay512.zettashare.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.xjay512.zettashare.MainActivity
import com.xjay512.zettashare.R
import com.xjay512.zettashare.platform.PermissionHelper
import com.xjay512.zettashare.transfer.SessionUiState
import com.xjay512.zettashare.transfer.ZettaShareAppContainer
import com.xjay512.zettashare.ui.formatBytes
import dev.offlineshare.protocol.TransferDirection
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * ConnectedDevice foreground service active solely during an active transfer.
 * Keeps Wi-Fi/CPU transfer alive across backgrounding and exposes a single-tap Cancel action.
 */
class TransferForegroundService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var collectJob: Job? = null
    private var lastNotifyMs = 0L

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        ensureNotificationChannel()
        val controller = ZettaShareAppContainer.getController(applicationContext)

        when (intent?.action) {
            ACTION_CANCEL -> {
                controller.cancelActiveSession()
                stopSelfCleanly()
                return START_NOT_STICKY
            }
            ACTION_STOP -> {
                stopSelfCleanly()
                return START_NOT_STICKY
            }
            else -> {
                promoteForeground(buildInitialNotification())
                observeControllerState()
                return START_NOT_STICKY
            }
        }
    }

    private fun observeControllerState() {
        if (collectJob?.isActive == true) return
        val controller = ZettaShareAppContainer.getController(applicationContext)
        collectJob = scope.launch {
            controller.sessionState.collect { state ->
                when (state) {
                    is SessionUiState.Transferring -> {
                        val now = System.currentTimeMillis()
                        if (now - lastNotifyMs >= NOTIFY_THROTTLE_MS) {
                            lastNotifyMs = now
                            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
                            nm.notify(ONGOING_NOTIFICATION_ID, buildProgressNotification(state))
                        }
                    }
                    is SessionUiState.Completed -> {
                        postCompletionNotificationIfAllowed(state)
                        stopSelfCleanly()
                    }
                    is SessionUiState.Failed, SessionUiState.Idle -> {
                        stopSelfCleanly()
                    }
                    else -> Unit
                }
            }
        }
    }

    private fun promoteForeground(notification: Notification) {
        val fgType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
        } else {
            0
        }
        ServiceCompat.startForeground(this, ONGOING_NOTIFICATION_ID, notification, fgType)
    }

    private fun stopSelfCleanly() {
        collectJob?.cancel()
        collectJob = null
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        super.onDestroy()
        scope.cancel()
    }

    private fun ensureNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            val ongoing = NotificationChannel(
                CHANNEL_ID,
                getString(R.string.notification_channel_name),
                NotificationManager.IMPORTANCE_LOW,
            ).apply {
                setShowBadge(false)
                setSound(null, null)
                enableVibration(false)
            }
            nm.createNotificationChannel(ongoing)
        }
    }

    private fun buildInitialNotification(): Notification =
        baseOngoingBuilder()
            .setContentTitle(getString(R.string.app_name))
            .setContentText(getString(R.string.notification_transfer_active))
            .setProgress(100, 0, true)
            .build()

    private fun buildProgressNotification(state: SessionUiState.Transferring): Notification {
        val p = state.progress
        val pct = if (p.totalBytes > 0) {
            ((p.totalBytesTransferred * 100L) / p.totalBytes).toInt().coerceIn(0, 100)
        } else {
            100
        }
        val titlePrefix = if (p.direction == TransferDirection.SENDING) {
            getString(R.string.action_send)
        } else {
            getString(R.string.action_receive)
        }
        val title = "$titlePrefix • ${p.currentFileIndex}/${p.totalFiles} • ${state.transportLabel}"
        val text = "${p.currentFileName} (${formatBytes(p.bytesPerSecond)}/s)"
        return baseOngoingBuilder()
            .setContentTitle(title)
            .setContentText(text)
            .setProgress(100, pct, false)
            .build()
    }

    private fun baseOngoingBuilder(): NotificationCompat.Builder {
        val openAppIntent = Intent(this, MainActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        }
        val openPending = PendingIntent.getActivity(
            this,
            10,
            openAppIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val cancelIntent = Intent(this, TransferForegroundService::class.java).apply {
            action = ACTION_CANCEL
        }
        val cancelPending = PendingIntent.getService(
            this,
            11,
            cancelIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_upload)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setContentIntent(openPending)
            .addAction(0, getString(R.string.action_cancel), cancelPending)
    }

    private fun postCompletionNotificationIfAllowed(state: SessionUiState.Completed) {
        if (!PermissionHelper.hasNotificationPermission(this)) return
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val openAppIntent = Intent(this, MainActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        }
        val openPending = PendingIntent.getActivity(
            this,
            12,
            openAppIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val dirLabel = if (state.direction == TransferDirection.SENDING) {
            getString(R.string.action_send)
        } else {
            getString(R.string.action_receive)
        }
        val n = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_download_done)
            .setContentTitle("$dirLabel — ${state.result.filesTransferred} files")
            .setContentText("${formatBytes(state.result.totalBytes)} • ${state.transportLabel}")
            .setAutoCancel(true)
            .setContentIntent(openPending)
            .build()
        nm.notify(COMPLETED_NOTIFICATION_ID, n)
    }

    companion object {
        private const val CHANNEL_ID = "zetta_share_transfers"
        private const val ONGOING_NOTIFICATION_ID = 4101
        private const val COMPLETED_NOTIFICATION_ID = 4102
        private const val NOTIFY_THROTTLE_MS = 500L

        const val ACTION_START = "com.xjay512.zettashare.action.START_TRANSFER_FG"
        const val ACTION_CANCEL = "com.xjay512.zettashare.action.CANCEL_TRANSFER"
        const val ACTION_STOP = "com.xjay512.zettashare.action.STOP_TRANSFER_FG"

        fun start(context: Context) {
            val intent = Intent(context, TransferForegroundService::class.java).apply {
                action = ACTION_START
            }
            runCatching { ContextCompat.startForegroundService(context, intent) }
        }

        fun stop(context: Context) {
            val intent = Intent(context, TransferForegroundService::class.java).apply {
                action = ACTION_STOP
            }
            runCatching { context.startService(intent) }
        }
    }
}
