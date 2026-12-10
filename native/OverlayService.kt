package com.tuempresa.brawldraft_ai

import android.app.*
import android.content.*
import android.content.pm.ServiceInfo
import android.graphics.*
import android.graphics.drawable.GradientDrawable
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.*
import android.speech.tts.TextToSpeech
import android.view.*
import android.view.animation.TranslateAnimation
import android.widget.LinearLayout
import android.widget.TextView
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import org.json.JSONObject
import java.util.*

class OverlayService : Service() {
    private lateinit var wm: WindowManager
    private var btn: TextView? = null
    private var panel: LinearLayout? = null
    private var tvTitle: TextView? = null
    private var tvAction: TextView? = null
    private var panelOn = false
    
    private var proj: MediaProjection? = null
    private var reader: ImageReader? = null
    private var vd: VirtualDisplay? = null
    private var tts: TextToSpeech? = null
    private var cfg = JSONObject()
    private var w = 0
    private var h = 0
    private val ui = Handler(Looper.getMainLooper())

    // Configuración del escáner
    private var isScanning = false
    private var isProcessing = false
    private var scanCount = 0
    private val maxScans = 25 // Aprox 20 segundos de escaneo (suficiente para un draft)
    private val scanIntervalMs = 800L // 0.8 segundos por foto
    
    private val scanRunnable = object : Runnable {
        override fun run() {
            if (!isScanning) return
            if (!isProcessing) {
                isProcessing = true
                scanCount++
                takeScanPhoto()
            }
            if (scanCount < maxScans && isScanning) {
                ui.postDelayed(this, scanIntervalMs) 
            } else {
                stopScan()
            }
        }
    }

    override fun onBind(i: Intent?): IBinder? = null

    @Suppress("DEPRECATION")
    override fun onStartCommand(i: Intent?, f: Int, id: Int): Int {
        if (i == null) { stopSelf(); return START_NOT_STICKY }
        startFg()
        wm = getSystemService(WINDOW_SERVICE) as WindowManager
        cfg = try { JSONObject(i.getStringExtra("cfg") ?: "{}") } catch(e:Exception) { JSONObject() }
        
        val data = i.getParcelableExtra<Intent>("data") ?: return START_NOT_STICKY
        val mpm = getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        
        try {
            proj = mpm.getMediaProjection(i.getIntExtra("code", 0), data)
            proj?.registerCallback(object : MediaProjection.Callback() { override fun onStop() { stopSelf() } }, ui)
            setupCapture()
            addButton()
            tts = TextToSpeech(this) { if (it == TextToSpeech.SUCCESS) tts?.language = Locale("es", "AR") }
        } catch (e: Exception) { stopSelf() }
        return START_NOT_STICKY
    }

    private fun startFg() {
        val nm = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= 26) nm.createNotificationChannel(NotificationChannel("bd", "BrawlDraft", NotificationManager.IMPORTANCE_LOW))
        val n = Notification.Builder(this, "bd").setContentTitle("BrawlDraft V2.0").setContentText("Escáner listo.").setSmallIcon(android.R.drawable.ic_menu_camera).build()
        if (Build.VERSION.SDK_INT >= 29) startForeground(1, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION) else startForeground(1, n)
    }

    private fun setupCapture() {
        val dm = resources.displayMetrics
        w = (dm.widthPixels * 0.5f).toInt(); h = (dm.heightPixels * 0.5f).toInt() 
        reader = ImageReader.newInstance(w, h, PixelFormat.RGBA_8888, 2)
        vd = proj?.createVirtualDisplay("bd", w, h, dm.densityDpi, DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, reader!!.surface, null, null)
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    private fun addButton() {
        btn = TextView(this).apply {
            text = "BD"; setTextColor(Color.WHITE); gravity = Gravity.CENTER; textSize = 14f
            setBackgroundColor(0xCC7B1FA2.toInt()) 
            setOnClickListener { toggleScan() }
            setOnLongClickListener { stopSelf(); true }
        }
        val lp = WindowManager.LayoutParams(dp(56), dp(56), WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE, PixelFormat.TRANSLUCENT).apply { gravity = Gravity.START or Gravity.CENTER_VERTICAL }
        try { wm.addView(btn, lp) } catch (e: Exception) {}
    }

    private fun toggleScan() {
        if (isScanning) stopScan() else startScan()
    }

    private fun startScan() {
        isScanning = true
        scanCount = 0
        isProcessing = false
        btn?.text = "🔴"
        btn?.setBackgroundColor(0xCCFF0000.toInt())
        scanRunnable.run()
    }

    private fun stopScan() {
        isScanning = false
        btn?.text = "BD"
        btn?.setBackgroundColor(0xCC7B1FA2.toInt())
        hidePanel()
    }

    private fun takeScanPhoto() {
        ui.postDelayed({
            try {
                val bmp = grab()
                if (bmp == null) { 
                    isProcessing = false; return@postDelayed 
                }
                
                TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS).process(InputImage.fromBitmap(bmp, 0))
                    .addOnSuccessListener { 
                        isProcessing = false
                        processText(it.text.uppercase()) 
                    }
                    .addOnFailureListener { isProcessing = false }
            } catch(e:Exception) { 
                isProcessing = false 
            }
        }, 100) // Pequeña pausa para no saturar el procesador del teléfono
    }

    private fun processText(text: String) {
        // Si detecta que el draft terminó o la partida arrancó, apaga el escáner
        if (text.contains("VS") && text.contains("CARGANDO") || text.contains("PREPARATE") || text.contains("VICTORIA")) {
            stopScan()
            return
        }

        // Detectar equipo y acción
        var teamContext = "DRAFT DETECTADO"
        if (text.contains("AZUL") && (text.contains("BAN") || text.contains("BANEAR"))) teamContext = "AZUL • BANEAR"
        else if (text.contains("ROJO") && (text.contains("BAN") || text.contains("BANEAR"))) teamContext = "ROJO • BANEAR"
        else if (text.contains("AZUL")) teamContext = "AZUL • ELEGIR"
        else if (text.contains("ROJO")) teamContext = "ROJO • ELEGIR"

        // Si no hay información de draft relevante, no hace nada y sigue escaneando
        if (teamContext == "DRAFT DETECTADO" && text.length < 15) return

        try {
            val meta = cfg.optJSONObject("meta") ?: return
            
            // Detección de modo
            var mode = "Brawl Ball"
            val modes = mapOf("Brawl Ball" to listOf("BRAWL BALL", "BALON"), "Gem Grab" to listOf("GEM GRAB", "ATRAPAGEMAS"))
            for ((m, al) in modes) if (al.any { text.contains(it) }) mode = m
            
            // Lógica de selección basada en el JSON
            val orderArr = meta.optJSONObject(mode) ?: meta.optJSONObject("Brawl Ball") ?: return
            val topBrawlers = mutableListOf<String>()
            val keys = orderArr.keys()
            while(keys.hasNext()) {
                val k = keys.next()
                val wr = orderArr.optJSONObject(k)?.optDouble("wr_global", 50.0) ?: 50.0
                if (wr > 52.0) topBrawlers.add(k)
            }
            topBrawlers.sortDescending()
            
            val pool = cfg.optJSONArray("pool")?.let { arr -> List(arr.length()) { arr.getString(it) } } ?: emptyList()
            val bestPick = pool.firstOrNull { it in topBrawlers } ?: pool.firstOrNull() ?: "Spike"
            val bestBan = topBrawlers.firstOrNull { it !in pool } ?: "Frank"

            // Mostrar notificación flotante
            if (teamContext.contains("BANEAR")) {
                show("$teamContext|🚫 BANEA: $bestBan")
            } else {
                show("$teamContext|✅ ELIGE: $bestPick")
            }
        } catch (e: Exception) {}
    }

    private fun show(msg: String) {
        ui.post {
            try {
                if (panel == null) {
                    panel = LinearLayout(this).apply {
                        orientation = LinearLayout.VERTICAL
                        setPadding(dp(20), dp(16), dp(20), dp(16))
                        background = GradientDrawable().apply {
                            setColor(0xF21E1E1E.toInt()); cornerRadius = dp(16).toFloat(); setStroke(dp(2), 0xFFD4AF37.toInt())
                        }
                        elevation = dp(10).toFloat()
                    }
                    tvTitle = TextView(this).apply { setTextColor(0xFFD4AF37.toInt()); textSize = 14f; setTypeface(null, Typeface.BOLD) }
                    tvAction = TextView(this).apply { setTextColor(Color.WHITE); textSize = 20f; setTypeface(null, Typeface.BOLD); setPadding(0, dp(8), 0, 0) }
                    panel!!.addView(tvTitle); panel!!.addView(tvAction)
                }
                
                val parts = msg.split("|")
                if (parts.size == 2) { 
                    if (tvTitle!!.text != parts[0] || tvAction!!.text != parts[1]) {
                        tvTitle!!.text = parts[0]; tvAction!!.text = parts[1] 
                    }
                }

                if (!panelOn) {
                    val lp = WindowManager.LayoutParams(WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.WRAP_CONTENT,
                        WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY, WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE, PixelFormat.TRANSLUCENT)
                        .apply { gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL; y = dp(30); width = resources.displayMetrics.widthPixels - dp(40) }
                    wm.addView(panel, lp); panelOn = true
                    val anim = TranslateAnimation(0f, 0f, -200f, 0f); anim.duration = 300; panel!!.startAnimation(anim)
                }
            } catch(e:Exception) {}
        }
    }

    private fun hidePanel() { 
        ui.post {
            try { 
                if (panelOn) { 
                    val anim = TranslateAnimation(0f, 0f, 0f, -200f); anim.duration = 300; panel!!.startAnimation(anim)
                    ui.postDelayed({ try { wm.removeView(panel) } catch(e:Exception){}; panelOn = false }, 300)
                } 
            } catch(e:Exception){}
        }
    }

    private fun grab(): Bitmap? {
        try {
            val img = reader?.acquireLatestImage() ?: return null
            val pl = img.planes[0]
            val pad = pl.rowStride - pl.pixelStride * w
            val full = Bitmap.createBitmap(w + pad / pl.pixelStride, h, Bitmap.Config.ARGB_8888)
            full.copyPixelsFromBuffer(pl.buffer); img.close()
            return Bitmap.createBitmap(full, 0, 0, w, h)
        } catch(e:Exception) { return null }
    }

    override fun onDestroy() {
        isScanning = false
        ui.removeCallbacksAndMessages(null)
        if (panelOn) try { wm.removeView(panel) } catch(e:Exception){}
        btn?.let { try { wm.removeView(it) } catch(e:Exception){} }
        vd?.release(); reader?.close(); proj?.stop(); tts?.shutdown()
        super.onDestroy()
    }
}
