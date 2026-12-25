package com.blockblast.bot

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast

class MainActivity : Activity() {
    private lateinit var tv: TextView
    private val h = Handler(Looper.getMainLooper())
    private val tick = object : Runnable {
        override fun run() {
            val acc = if (TapService.instance != null) "AÇIK ✓" else "KAPALI ✗"
            val p = getSharedPreferences("bot", MODE_PRIVATE)
            val bx = p.getFloat("bx", 0f)
            val by = p.getFloat("by", 0f)
            val gx = p.getFloat("gx2", 1.15f)
            val gy = p.getFloat("gy2", 1.35f)
            val lx = p.getFloat("lx2", 0f)
            val ly = p.getFloat("ly2", -1.2f)
            val cal = p.getBoolean("cal2x", false) && p.getBoolean("cal2y", false)
            tv.text = String.format(
                "Block Bot v1.2\nErişilebilirlik: %s\nDurum: %s\nHızlanma (gain): %.2f, %.2f (%s)\nKaldırma (lift): %.2f, %.2f | bx=%.2f by=%.2f",
                acc, State.text, gx, gy, if (cal) "kalibre" else "bekliyor", lx, ly, bx, by
            )
            h.postDelayed(this, 500)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val root = LinearLayout(this)
        root.orientation = LinearLayout.VERTICAL
        root.setPadding(48, 120, 48, 48)

        tv = TextView(this)
        tv.textSize = 17f
        root.addView(tv)

        fun btn(label: String, action: () -> Unit) {
            val b = Button(this)
            b.text = label
            b.setOnClickListener { action() }
            root.addView(b)
        }
        btn("1) Erişilebilirlik ayarlarını aç") {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        }
        btn("2) Başlat (ekran yakalama izni)") { start() }
        btn("Durdur") {
            startService(Intent(this, BotService::class.java).setAction("STOP"))
        }
        btn("Kalibrasyonu sıfırla") {
            getSharedPreferences("bot", MODE_PRIVATE).edit().clear().apply()
            Toast.makeText(this, "Sıfırlandı (botu yeniden başlat)", Toast.LENGTH_SHORT).show()
        }
        setContentView(root)

        if (Build.VERSION.SDK_INT >= 33) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 2)
        }
    }

    private fun start() {
        if (TapService.instance == null) {
            Toast.makeText(this, "Önce erişilebilirliği aç", Toast.LENGTH_LONG).show()
            return
        }
        val mpm = getSystemService(MediaProjectionManager::class.java)
        @Suppress("DEPRECATION")
        startActivityForResult(mpm.createScreenCaptureIntent(), 1)
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == 1 && resultCode == RESULT_OK && data != null) {
            val i = Intent(this, BotService::class.java)
            i.putExtra("code", resultCode)
            i.putExtra("data", data)
            startForegroundService(i)
            moveTaskToBack(true)
        }
    }

    override fun onResume() { super.onResume(); h.post(tick) }
    override fun onPause() { super.onPause(); h.removeCallbacks(tick) }
}
