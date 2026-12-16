package io.silverwolf.rfreeze

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder

/** 前台服务：常驻通知 + 内嵌 HTTP server 线程 */
class FreezeService : Service() {

    private var serverThread: Thread? = null

    override fun onCreate() {
        super.onCreate()
        startInForeground()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // 幂等：服务已在跑就不重复起线程
        if (serverThread?.isAlive != true) {
            serverThread = Thread { HttpServer(applicationContext).serveForever() }.apply {
                name = "rfreeze-http"
                isDaemon = true
                start()
            }
        }
        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun startInForeground() {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, "rfreeze 运行中", NotificationManager.IMPORTANCE_LOW)
        )
        val notif = Notification.Builder(this, CHANNEL_ID)
            .setContentTitle("rfreeze 运行中")
            .setContentText("本地 127.0.0.1:8790 已监听")
            .setSmallIcon(android.R.drawable.ic_lock_lock)
            .setOngoing(true)
            .build()
        // API 29+ 必须声明前台服务类型；dataSync 与 Manifest 对齐
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            startForeground(NOTIF_ID, notif)
        }
    }

    companion object {
        const val CHANNEL_ID = "rfreeze"
        const val NOTIF_ID = 1
    }
}
