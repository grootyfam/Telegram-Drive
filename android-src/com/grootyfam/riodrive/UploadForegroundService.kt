package com.grootyfam.riodrive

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

/**
 * Foreground service that keeps transfers alive and shows progress.
 * Rust calls the `@JvmStatic` companion methods via JNI; notification
 * actions report back through [MainActivity.setPendingTransferAction],
 * which Rust polls with getAndClearPendingTransferAction.
 */
class UploadForegroundService : Service() {

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_TRANSFER -> {
                val action = intent.getStringExtra(EXTRA_ACTION).orEmpty()
                if (action.isNotEmpty()) MainActivity.setPendingTransferAction(action)
                return START_STICKY
            }
            ACTION_STOP -> {
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                return START_NOT_STICKY
            }
        }
        ensureChannel(this)
        val notification = buildNotification(
            this,
            active = intent?.getIntExtra(EXTRA_ACTIVE, 0) ?: 0,
            progress = intent?.getIntExtra(EXTRA_PROGRESS, 0) ?: 0,
            speed = intent?.getLongExtra(EXTRA_SPEED, 0L) ?: 0L,
            paused = intent?.getBooleanExtra(EXTRA_PAUSED, false) ?: false,
        )
        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
        return START_STICKY
    }

    companion object {
        private const val CHANNEL_ID = "rio_drive_transfers"
        private const val NOTIFICATION_ID = 1001
        private const val ACTION_TRANSFER = "com.grootyfam.riodrive.TRANSFER_ACTION"
        private const val ACTION_STOP = "com.grootyfam.riodrive.STOP_SERVICE"
        private const val EXTRA_ACTION = "action"
        private const val EXTRA_ACTIVE = "active"
        private const val EXTRA_PROGRESS = "progress"
        private const val EXTRA_SPEED = "speed"
        private const val EXTRA_PAUSED = "paused"

        @JvmStatic
        fun startService(context: Context) {
            val intent = Intent(context, UploadForegroundService::class.java)
            try {
                if (Build.VERSION.SDK_INT >= 26) {
                    context.startForegroundService(intent)
                } else {
                    context.startService(intent)
                }
            } catch (_: Exception) {
                // Rust treats service failures as non-fatal.
            }
        }

        @JvmStatic
        fun stopService(context: Context) {
            try {
                context.stopService(Intent(context, UploadForegroundService::class.java))
            } catch (_: Exception) {
                // Best effort.
            }
        }

        @JvmStatic
        fun updateService(context: Context, active: Int, progress: Int, speed: Long, paused: Boolean) {
            val intent = Intent(context, UploadForegroundService::class.java).apply {
                putExtra(EXTRA_ACTIVE, active)
                putExtra(EXTRA_PROGRESS, progress)
                putExtra(EXTRA_SPEED, speed)
                putExtra(EXTRA_PAUSED, paused)
            }
            try {
                if (Build.VERSION.SDK_INT >= 26) {
                    context.startForegroundService(intent)
                } else {
                    context.startService(intent)
                }
            } catch (_: Exception) {
                // Best effort; the next update retries.
            }
        }

        private fun ensureChannel(context: Context) {
            if (Build.VERSION.SDK_INT < 26) return
            val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
                ?: return
            if (manager.getNotificationChannel(CHANNEL_ID) != null) return
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Transfer Rio Drive",
                NotificationManager.IMPORTANCE_LOW,
            ).apply {
                description = "Kemajuan upload dan download Rio Drive"
                setShowBadge(false)
            }
            manager.createNotificationChannel(channel)
        }

        private fun actionIntent(context: Context, action: String, requestCode: Int): PendingIntent {
            val intent = Intent(context, UploadForegroundService::class.java).apply {
                this.action = ACTION_TRANSFER
                putExtra(EXTRA_ACTION, action)
            }
            return PendingIntent.getService(
                context,
                requestCode,
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
        }

        private fun buildNotification(
            context: Context,
            active: Int,
            progress: Int,
            speed: Long,
            paused: Boolean,
        ): Notification {
            val title = when {
                paused -> "Transfer dijeda"
                active > 0 -> "Mentransfer $active file"
                else -> "Rio Drive siap"
            }
            val speedText = if (speed > 0) " • ${formatSpeed(speed)}" else ""
            val openIntent = PendingIntent.getActivity(
                context,
                0,
                Intent(context, MainActivity::class.java).apply {
                    flags = Intent.FLAG_ACTIVITY_SINGLE_TOP
                },
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            val builder = if (Build.VERSION.SDK_INT >= 26) {
                Notification.Builder(context, CHANNEL_ID)
            } else {
                @Suppress("DEPRECATION")
                Notification.Builder(context)
            }
            builder
                .setContentTitle(title)
                .setContentText("$progress%$speedText")
                .setSmallIcon(android.R.drawable.stat_sys_upload)
                .setContentIntent(openIntent)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setProgress(100, progress.coerceIn(0, 100), false)
            if (paused) {
                builder.addAction(
                    Notification.Action.Builder(
                        android.R.drawable.ic_media_play,
                        "Lanjut",
                        actionIntent(context, "resume", 1),
                    ).build(),
                )
            } else {
                builder.addAction(
                    Notification.Action.Builder(
                        android.R.drawable.ic_media_pause,
                        "Jeda",
                        actionIntent(context, "pause", 2),
                    ).build(),
                )
            }
            builder.addAction(
                Notification.Action.Builder(
                    android.R.drawable.ic_menu_close_clear_cancel,
                    "Batal",
                    actionIntent(context, "cancel", 3),
                ).build(),
            )
            return builder.build()
        }

        private fun formatSpeed(bytesPerSecond: Long): String {
            val kb = bytesPerSecond / 1024.0
            return when {
                kb < 1024 -> "%.0f KB/s".format(kb)
                else -> "%.1f MB/s".format(kb / 1024.0)
            }
        }
    }
}
