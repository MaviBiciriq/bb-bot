package com.blockblast.bot

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.drawable.Icon
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.view.WindowManager

class BotService : Service() {
    private var proj: MediaProjection? = null
    private var cap: Capture? = null
    private var th: Thread? = null
    @Volatile private var alive = false
    private var lastNotify = 0L

    override fun onBind(intent: Intent?): IBinder? = null

    private fun notif(text: String): Notification {
        val stop = PendingIntent.getService(
            this, 0, Intent(this, BotService::class.java).setAction("STOP"), PendingIntent.FLAG_IMMUTABLE
        )
        return Notification.Builder(this, "bot")
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setContentTitle("Block Bot")
            .setContentText(text)
            .setOngoing(true)
            .addAction(
                Notification.Action.Builder(
                    Icon.createWithResource(this, android.R.drawable.ic_delete), "Durdur", stop
                ).build()
            )
            .build()
    }

    private fun setStatus(t: String) {
        State.text = t
        val n = System.currentTimeMillis()
        if (n - lastNotify > 1000) {
            lastNotify = n
            getSystemService(NotificationManager::class.java).notify(1, notif(t))
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == "STOP") {
            stopSelf()
            return START_NOT_STICKY
        }
        if (alive || intent == null) return START_NOT_STICKY

        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel("bot", "Block Bot", NotificationManager.IMPORTANCE_LOW))
        startForeground(1, notif("Başlıyor…"), ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)

        val code = intent.getIntExtra("code", 0)
        @Suppress("DEPRECATION")
        val data = intent.getParcelableExtra<Intent>("data")
        if (data == null) {
            stopSelf()
            return START_NOT_STICKY
        }
        val mpm = getSystemService(MediaProjectionManager::class.java)
        val p = mpm.getMediaProjection(code, data)
        proj = p
        p.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() { stopSelf() }
        }, Handler(Looper.getMainLooper()))

        val b = getSystemService(WindowManager::class.java).maximumWindowMetrics.bounds
        val c = Capture(p, b.width(), b.height(), resources.displayMetrics.densityDpi)
        cap = c

        val bot = Bot(c, getSharedPreferences("bot", MODE_PRIVATE)) { setStatus(it) }
        alive = true
        th = Thread { bot.loop { alive } }.also { it.start() }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        alive = false
        th?.interrupt()
        cap?.release()
        try { proj?.stop() } catch (_: Exception) {}
        State.text = "Durdu"
        super.onDestroy()
    }
}
