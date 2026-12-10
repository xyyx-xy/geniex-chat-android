package com.geniex.demo

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder

/** Foreground service that keeps the OpenAI-compatible API alive in background. */
class ApiService : Service() {

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        try {
            val notification = buildNotification()
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(2, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
            } else {
                startForeground(2, notification)
            }
        } catch (e: Exception) {
            // Never let the foreground notification kill the process at launch.
            stopSelf()
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val port = intent?.getIntExtra("port", 18080) ?: 18080
        Thread {
            runCatching {
                ApiServer.start(this, port) { ok, msg ->
                    android.os.Handler(mainLooper).post {
                        android.widget.Toast.makeText(
                            this,
                            if (ok) "API 已启动：http://127.0.0.1:$port/v1" else "API 启动失败：$msg",
                            android.widget.Toast.LENGTH_LONG,
                        ).show()
                    }
                }
            }
        }.start()
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        ApiServer.stop()
        super.onDestroy()
    }

    private fun buildNotification(): Notification {
        val manager = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        val channelId = "geniex_api"
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            manager.createNotificationChannel(
                NotificationChannel(channelId, "API 服务", NotificationManager.IMPORTANCE_LOW),
            )
        }
        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, channelId)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
        }
        return builder
            .setContentTitle("GenieX API 服务运行中")
            .setContentText("OpenAI 兼容接口：http://127.0.0.1:${ApiServer.port}/v1")
            .setSmallIcon(android.R.drawable.stat_sys_upload)
            .setOngoing(true)
            .build()
    }
}
