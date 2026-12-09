package com.tuempresa.brawldraft_ai

import android.app.*
import android.content.*
import android.content.pm.ServiceInfo
import android.graphics.*
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.*
import android.speech.tts.TextToSpeech
import android.view.*
import android.widget.TextView
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import org.json.JSONObject
import java.util.*

class OverlayService : Service() {
    private lateinit var wm: WindowManager
    private var btn: TextView? = null
    private var panel: TextView? = null
    private var panelOn = false
    private var proj: MediaProjection? = null
    private var reader: ImageReader? = null
    private var vd: VirtualDisplay? = null
    private var tts: TextToSpeech? = null
    private var cfg = JSONObject()
    private var w = 0
    private var h = 0
    private val ui = Handler(Looper.getMainLooper())
    private val hide = Runnable { hidePanel() }

    private val modes = mapOf(
        "Gem Grab" to listOf("GEM GRAB", "ATRAPAGEMAS"),
        "Brawl Ball" to listOf("BRAWL BALL", "BALON BRAWL", "BALÓN BRAWL"),
        "Heist" to listOf("HEIST", "ATRACO"),
        "Bounty" to listOf("BOUNTY", "CAZA ESTELAR"),
        "Hot Zone" to listOf("HOT ZONE", "ZONA ESTRAT"),
        "Knockout" to listOf("KNOCKOUT", "NOQUEO")
    )

    override fun onBind(i: Intent?): IBinder? = null

    @Suppress("DEPRECATION")
    override fun onStartCommand(i: Intent?, f: Int, id: Int): Int {
        if (i == null) { stopSelf(); return START_NOT_STICKY }
        startFg()
        wm = getSystemService(WINDOW_SERVICE) as WindowManager
        cfg = JSONObject(i.getStringExtra("cfg") ?: "{}")
        val data = i.getParcelableExtra<Intent>("data")
        if (data == null) { stopSelf(); return START_NOT_STICKY }
        val mpm = getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        proj = mpm.getMediaProjection(i.getIntExtra("code", 0), data)
        proj?.registerCallback(object : MediaProjection.Callback() { override fun onStop() { stopSelf() } }, ui)
        setupCapture()
        addButton()
        tts = TextToSpeech(this) { if (it == TextToSpeech.SUCCESS) tts?.language = Locale("es", "AR") }
        return START_NOT_STICKY
    }

    private fun startFg() {
        val nm = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= 26) nm.createNotificationChannel(NotificationChannel("bd", "BrawlDraft", NotificationManager.IMPORTANCE_LOW))
        val n = Notification.Builder(this, "bd").setContentTitle("BrawlDraft activo")
            .setContentText("Tocá BD en el draft. Mantené apretado BD para cerrar.")
            .setSmallIcon(android.R.drawable.ic_menu_camera).build()
        if (Build.VERSION.SDK_INT >= 29) startForeground(1, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION) else startForeground(1, n)
    }

    private fun setupCapture() {
        val dm = resources.displayMetrics
        w = (dm.widthPixels * 0.6f).toInt(); h = (dm.heightPixels * 0.6f).toInt()
        reader = ImageReader.newInstance(w, h, PixelFormat.RGBA_8888, 2)
        vd = proj?.createVirtualDisplay("bd", w, h, dm.densityDpi, DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, reader!!.surface, null, null)
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    private fun addButton() {
        btn = TextView(this).apply {
            text = "BD"; setTextColor(Color.WHITE); gravity = Gravity.CENTER; textSize = 14f
            setBackgroundColor(0xCC7B1FA2.toInt())
            setOnClickListener { analyzeScreen() }
            setOnLongClickListener { stopSelf(); true }
        }
        val lp = WindowManager.LayoutParams(dp(48), dp(48), WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE, PixelFormat.TRANSLUCENT).apply { gravity = Gravity.START or Gravity.CENTER_VERTICAL }
        wm.addView(btn, lp)
    }

    private fun show(msg: String) {
        if (panel == null) panel = TextView(this).apply {
            setTextColor(Color.WHITE); textSize = 13f; setPadding(dp(10), dp(6), dp(10), dp(6)); setBackgroundColor(0xDD000000.toInt())
        }
        panel!!.text = msg
        if (!panelOn) {
            val lp = WindowManager.LayoutParams(WindowManager.LayoutParams.WRAP_CONTENT, WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE, PixelFormat.TRANSLUCENT)
                .apply { gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL; y = dp(24) }
            wm.addView(panel, lp); panelOn = true
        }
        ui.removeCallbacks(hide); ui.postDelayed(hide, 10000)
    }

    private fun hidePanel() { if (panelOn) { wm.removeView(panel); panelOn = false } }

    private fun grab(): Bitmap? {
        val img = reader?.acquireLatestImage() ?: return null
        val pl = img.planes[0]
        val pad = pl.rowStride - pl.pixelStride * w
        val full = Bitmap.createBitmap(w + pad / pl.pixelStride, h, Bitmap.Config.ARGB_8888)
        full.copyPixelsFromBuffer(pl.buffer); img.close()
        return Bitmap.createBitmap(full, 0, 0, w, h)
    }

    private fun analyzeScreen() {
        hidePanel(); btn?.visibility = View.INVISIBLE
        ui.postDelayed({
            val bmp = grab()
            btn?.visibility = View.VISIBLE
            if (bmp == null) { show("No pude capturar. Tocá BD de nuevo."); return@postDelayed }
            TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS).process(InputImage.fromBitmap(bmp, 0))
                .addOnSuccessListener { recommend(it.text.uppercase()) }
                .addOnFailureListener { show("No pude leer la pantalla.") }
        }, 300)
    }

    private fun recommend(text: String) {
        val sp = getSharedPreferences("FlutterSharedPreferences", MODE_PRIVATE)
        val legend = sp.getBoolean("flutter.legend", false)
        
        if (!legend) {
            val now = System.currentTimeMillis()
            val lastUsed = sp.getLong("flutter.lastDraftTime", 0L)
            val twelveHoursMs = 12 * 60 * 60 * 1000L
            if (now - lastUsed < twelveHoursMs) {
                show("Draft gratis usado. Esperá 12 horas o hacete LEYENDA para seguir.")
                return
            }
            sp.edit().putLong("flutter.lastDraftTime", now).apply()
        }

        val meta = cfg.getJSONObject("meta")
        var mode = cfg.optString("mode")
        for ((m, al) in modes) if (al.any { text.contains(it) }) mode = m
        val order = meta.getJSONArray(mode).let { a -> List(a.length()) { a.getString(it) } }
        val all = cfg.getJSONArray("all").let { a -> List(a.length()) { a.getString(it) } }
        val taken = all.filter { Regex("(?<![A-Z])" + Regex.escape(it) + "(?![A-Z])").containsMatchIn(text) }
        val pool = cfg.getJSONArray("pool").let { a -> List(a.length()) { a.getString(it) } }.filter { it !in taken }
        val solo = cfg.getJSONArray("solo").let { a -> List(a.length()) { a.getString(it) } }
        val tr = cfg.getJSONObject("trophies")
        
        fun score(n: String): Double {
            val i = order.indexOf(n)
            return (if (i < 0) 0 else 10 - i) + tr.optInt(n, 0) / 100.0 + (if (cfg.optBoolean("week1") && n in solo) 8 else 0) + (if (cfg.optBoolean("violet") && i >= 0) 3 else 0)
        }
        
        val top = pool.sortedByDescending { score(it) }.take(3)
        if (top.isEmpty()) { show("Sin picks disponibles en tu pool."); return }
        val ban = order.firstOrNull { it !in top && it !in taken } ?: order.first()
        show("$mode\nPicá: ${top.joinToString(" · ")}\nBan: $ban" +
            (if (taken.isNotEmpty()) "\nYa pickeados: ${taken.joinToString(", ")}" else "") +
            (if (cfg.optBoolean("debug")) "\n[leído: ${text.replace("\n", " ").take(90)}]" else ""))
        if (legend && cfg.optBoolean("voice")) tts?.speak("Picá ${top[0]}, baneá $ban", TextToSpeech.QUEUE_FLUSH, null, "bd")
    }

    override fun onDestroy() {
        ui.removeCallbacksAndMessages(null)
        if (panelOn) wm.removeView(panel)
        btn?.let { wm.removeView(it) }
        vd?.release(); reader?.close(); proj?.stop(); tts?.shutdown()
        super.onDestroy()
    }
}
