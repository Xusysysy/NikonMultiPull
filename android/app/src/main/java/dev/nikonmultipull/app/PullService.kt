package dev.nikonmultipull.app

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
import androidx.core.content.ContextCompat
import dev.nikonmultipull.transfer.CameraCoordinator
import dev.nikonmultipull.transfer.CameraRuntimeState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch

/**
 * 前台服务：保活 CameraCoordinator 的 Actor，并显示通知「在线相机数 / 正在下载数」。
 * Android 14+ 使用 dataSync 类型（Manifest 中已声明 FOREGROUND_SERVICE_DATA_SYNC 与 POST_NOTIFICATIONS）。
 */
class PullService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val notifier by lazy { NotificationManagerCompat(this) }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        createChannel()
        val app = application as NmpApp
        // 立即进入前台，避免 startForeground 超时
        startForegroundCompat(buildNotification(0, 0))
        scope.launch {
            app.coordinator.statuses.collectLatest { map ->
                val online = map.values.count { it.state == CameraRuntimeState.ONLINE || it.state == CameraRuntimeState.DOWNLOADING }
                val downloading = map.values.count { it.state == CameraRuntimeState.DOWNLOADING }
                runCatching { notifier.notify(NOTIFICATION_ID, buildNotification(online, downloading)) }
            }
        }
        scope.launch {
            // 服务启动时确保已配对相机恢复（应用重启场景）
            app.coordinator.restore(app.profileStore.all())
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int = START_STICKY

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    private fun startForegroundCompat(notification: Notification) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun createChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val ch = NotificationChannel(CHANNEL_ID, "多相机自动拉取", NotificationManager.IMPORTANCE_LOW)
            ch.description = "显示在线相机数与正在下载数"
            (getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager).createNotificationChannel(ch)
        }
    }

    private fun buildNotification(online: Int, downloading: Int): Notification {
        val intent = Intent(this, MainActivity::class.java)
        val pi = PendingIntent.getActivity(this, 0, intent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_notify_sync)
            .setContentTitle("NikonMultiPull 运行中")
            .setContentText("在线相机 $online 台 · 正在下载 $downloading 个")
            .setOngoing(true)
            .setContentIntent(pi)
            .build()
    }

    companion object {
        const val CHANNEL_ID = "nmp_pull"
        const val NOTIFICATION_ID = 1001
        fun start(context: Context) {
            ContextCompat.startForegroundService(context, Intent(context, PullService::class.java))
        }
        fun stop(context: Context) {
            context.stopService(Intent(context, PullService::class.java))
        }
    }
}

/** 简化 NotificationManagerCompat（避免额外依赖）：直接使用 NotificationManager */
private class NotificationManagerCompat(private val context: Context) {
    private val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
    fun notify(id: Int, n: Notification) { nm.notify(id, n) }
}
