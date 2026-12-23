package com.androidclaw.execution.overlay

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import com.androidclaw.execution.R
import com.androidclaw.execution.api.TaskControl

/** 常驻通知：显示执行进度并提供急停；执行期间持有屏幕唤醒锁，避免操作其他 App 时息屏。 */
class ExecutionForegroundService : Service() {

    private var wakeLock: PowerManager.WakeLock? = null

    override fun onCreate() {
        super.onCreate()
        createChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> {
                acquireWakeLock()
                startForeground(NOTIFICATION_ID, buildNotification("准备执行", 0))
            }
            ACTION_UPDATE -> {
                val step = intent.getIntExtra(EXTRA_STEP, 0)
                val message = intent.getStringExtra(EXTRA_MESSAGE) ?: "正在执行"
                acquireWakeLock()
                notify(message, step)
            }
            ACTION_STOP -> {
                controlProvider?.invoke()?.cancel()
                releaseWakeLock()
                stopSelf()
            }
            else -> {
                releaseWakeLock()
                stopSelf()
            }
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        releaseWakeLock()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun acquireWakeLock() {
        if (wakeLock?.isHeld == true) return
        val power = getSystemService(PowerManager::class.java) ?: return
        runCatching {
            @Suppress("DEPRECATION")
            val lock = power.newWakeLock(
                PowerManager.SCREEN_BRIGHT_WAKE_LOCK or PowerManager.ON_AFTER_RELEASE,
                "androidclaw:execution",
            )
            lock.setReferenceCounted(false)
            lock.acquire()
            wakeLock = lock
        }
    }

    private fun releaseWakeLock() {
        val lock = wakeLock ?: return
        wakeLock = null
        runCatching { if (lock.isHeld) lock.release() }
    }

    private fun createChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val manager = getSystemService(NotificationManager::class.java) ?: return
        if (manager.getNotificationChannel(CHANNEL_ID) != null) return
        val channel = NotificationChannel(
            CHANNEL_ID,
            getString(R.string.execution_notification_channel),
            NotificationManager.IMPORTANCE_LOW,
        )
        manager.createNotificationChannel(channel)
    }

    private fun notify(message: String, step: Int) {
        val manager = getSystemService(NotificationManager::class.java) ?: return
        manager.notify(NOTIFICATION_ID, buildNotification(message, step))
    }

    private fun buildNotification(message: String, step: Int): Notification {
        val content = if (step > 0) "第 $step 步 · $message" else message
        return Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_menu_manage)
            .setContentTitle(getString(R.string.execution_notification_title))
            .setContentText(content)
            .setOngoing(true)
            .setContentIntent(PendingIntent.getService(
                this, 0,
                Intent(this, ExecutionForegroundService::class.java).setAction(ACTION_STOP),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            ))
            .addAction(
                android.R.drawable.ic_menu_manage,
                "停止",
                PendingIntent.getService(
                    this, 1,
                    Intent(this, ExecutionForegroundService::class.java).setAction(ACTION_STOP),
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
                ),
            )
            .build()
    }

    companion object {
        private const val CHANNEL_ID = "androidclaw.execution"
        private const val NOTIFICATION_ID = 20261222

        const val ACTION_START = "com.androidclaw.execution.START"
        const val ACTION_UPDATE = "com.androidclaw.execution.UPDATE"
        const val ACTION_STOP = "com.androidclaw.execution.STOP"
        const val EXTRA_STEP = "step"
        const val EXTRA_MESSAGE = "message"

        /** 由 AppContainer 注入，避免 Service 直接依赖构造参数。 */
        @Volatile
        var controlProvider: (() -> TaskControl)? = null

        fun start(context: Context) {
            context.startForegroundService(Intent(context, ExecutionForegroundService::class.java).setAction(ACTION_START))
        }

        fun update(context: Context, message: String, step: Int) {
            val intent = Intent(context, ExecutionForegroundService::class.java)
                .setAction(ACTION_UPDATE)
                .putExtra(EXTRA_MESSAGE, message)
                .putExtra(EXTRA_STEP, step)
            context.startService(intent)
        }

        fun stop(context: Context) {
            context.startService(Intent(context, ExecutionForegroundService::class.java).setAction(ACTION_STOP))
        }
    }
}
