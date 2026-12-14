package com.tuempresa.brawldraft_ai

import android.app.*
import android.content.Intent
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
import android.util.DisplayMetrics
import android.view.Gravity
import android.view.WindowManager
import android.view.WindowManager.LayoutParams as LP
import android.widget.LinearLayout
import android.widget.TextView
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.Text
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import org.json.JSONObject
import java.text.Normalizer
import java.util.Locale

/**
 * Asistente invisible: botón "BD" (morado = quieto, rojo = escaneando) + tarjeta flotante.
 * Al tocar BD: 1 captura cada 800 ms (máx. 25), OCR en memoria (nada se guarda en disco).
 */
class OverlayService : Service() {
    companion object {
        @Volatile var payload: String = "{}"      // {"pool","meta","trophies","voice","name"} enviado por MainActivity
        const val MAX_SHOTS = 25
        const val INTERVAL = 800L
        const val PURPLE = 0xFF7E57C2.toInt(); const val RED = 0xFFE53935.toInt(); const val GOLD = 0xFFF5C542.toInt()
    }

    private lateinit var wm: WindowManager
    private val h = Handler(Looper.getMainLooper())
    private val ocr = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
    private var proj: MediaProjection? = null; private var reader: ImageReader? = null; private var vd: VirtualDisplay? = null
    private var btn: TextView? = null; private var card: LinearLayout? = null
    private var cardTitle: TextView? = null; private var cardSub: TextView? = null
    private var sw = 0; private var sh = 0
    private var scanning = false; private var busy = false; private var shots = 0; private var lastKey = ""

    // ---- datos del meta (todo en MAYÚSCULAS sin tildes para comparar con el OCR) ----
    private var pool = setOf<String>(); private var trophies = mapOf<String, Int>(); private var voice = false
    private val modeWr = HashMap<String, Map<String, Double>>()                    // modo -> brawler -> wr
    private val mapWr = HashMap<String, Pair<String, Map<String, Double>>>()       // mapa -> (modo, brawler -> wr)
    private val syn = HashMap<String, Map<String, Double>>(); private val cnt = HashMap<String, Map<String, Double>>()
    private val display = HashMap<String, String>()                                // NORM -> nombre bonito
    private var allNames = listOf<String>()
    private var tts: TextToSpeech? = null; private var ttsReady = false
    private var myName = ""                                                    // nombre del jugador (para saber si es MI turno)

    private fun norm(s: String) = Normalizer.normalize(s, Normalizer.Form.NFD).replace(Regex("\\p{M}"), "").uppercase().trim()

    override fun onBind(i: Intent?): IBinder? = null

    override fun onStartCommand(i: Intent?, f: Int, id: Int): Int {
        if (i == null || i.action == "STOP") { stopSelf(); return START_NOT_STICKY }
        getSystemService(NotificationManager::class.java).createNotificationChannel(NotificationChannel("bd", "BrawlDraft", NotificationManager.IMPORTANCE_LOW))
        startForeground(1, Notification.Builder(this, "bd").setContentTitle("BrawlDraft AI activo").setSmallIcon(android.R.drawable.ic_menu_view).build(),
            ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
        loadPayload()
        @Suppress("DEPRECATION") val data = i.getParcelableExtra<Intent>("data")!!
        proj = getSystemService(MediaProjectionManager::class.java).getMediaProjection(i.getIntExtra("code", 0), data)
        proj!!.registerCallback(object : MediaProjection.Callback() { override fun onStop() { stopSelf() } }, h)
        wm = getSystemService(WINDOW_SERVICE) as WindowManager
        val dm = DisplayMetrics(); @Suppress("DEPRECATION") wm.defaultDisplay.getRealMetrics(dm)
        sw = dm.widthPixels; sh = dm.heightPixels
        reader = ImageReader.newInstance(sw, sh, PixelFormat.RGBA_8888, 2)
        vd = proj!!.createVirtualDisplay("bd", sw, sh, dm.densityDpi, DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, reader!!.surface, null, h)
        if (voice) tts = TextToSpeech(this) { s -> ttsReady = s == TextToSpeech.SUCCESS; if (ttsReady) tts?.language = Locale("es", "AR") }
        showButton()
        return START_NOT_STICKY
    }

    /** Convierte el JSON del meta en tablas rápidas en memoria. */
    private fun loadPayload() {
        val p = JSONObject(payload); val meta = p.optJSONObject("meta") ?: JSONObject()
        pool = p.optJSONArray("pool")?.let { a -> (0 until a.length()).map { norm(a.getString(it)) }.toSet() } ?: emptySet()
        trophies = p.optJSONObject("trophies")?.let { o -> o.keys().asSequence().associate { norm(it) to o.getInt(it) } } ?: emptyMap()
        voice = p.optBoolean("voice"); myName = norm(p.optString("name"))
        val reserved = setOf("mapas", "roles", "synergies", "counters")
        for (k in meta.keys()) {                              // claves de modo: "Brawl Ball": {"Spike": {"wr_global": 58.5}}
            if (k in reserved || k.startsWith("_")) continue
            val o = meta.optJSONObject(k) ?: continue
            modeWr[norm(k)] = o.keys().asSequence().associate { b -> display[norm(b)] = b; norm(b) to o.getJSONObject(b).optDouble("wr_global", 50.0) }
        }
        meta.optJSONObject("mapas")?.let { m -> for (mn in m.keys()) { val o = m.getJSONObject(mn); val w = o.optJSONObject("wr") ?: JSONObject()
            mapWr[norm(mn)] = norm(o.optString("modo")) to w.keys().asSequence().associate { b -> norm(b) to w.getDouble(b) } } }
        fun nested(key: String, into: HashMap<String, Map<String, Double>>) = meta.optJSONObject(key)?.let { o ->
            for (a in o.keys()) { val x = o.getJSONObject(a); into[norm(a)] = x.keys().asSequence().associate { b -> norm(b) to x.getDouble(b) } } }
        nested("synergies", syn); nested("counters", cnt)
        allNames = display.keys.toList()
    }

    // ---------------- Botón BD ----------------
    private fun circle(c: Int) = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(c) }

    private fun showButton() {
        btn = TextView(this).apply {
            text = "BD"; gravity = Gravity.CENTER; setTextColor(Color.WHITE); textSize = 16f; setTypeface(null, Typeface.BOLD); background = circle(PURPLE)
            setOnClickListener { if (scanning) stopScan("Escáner detenido") else startScan() }
            setOnLongClickListener { stopSelf(); true }          // mantener apretado = cerrar el asistente
        }
        wm.addView(btn, LP(150, 150, LP.TYPE_APPLICATION_OVERLAY, LP.FLAG_NOT_FOCUSABLE, PixelFormat.TRANSLUCENT).apply { gravity = Gravity.TOP or Gravity.END; x = 16; y = 300 })
    }

    private fun startScan() {
        scanning = true; shots = 0; lastKey = ""; btn?.background = circle(RED)     // ROJO = escaneando
        h.removeCallbacks(hideRunnable); h.removeCallbacks(tick); h.post(tick)
    }

    private fun stopScan(msg: String?) {
        scanning = false; h.removeCallbacks(tick); btn?.background = circle(PURPLE)  // vuelve a MORADO
        if (msg != null) showCard("⏸ $msg", "")
        h.postDelayed(hideRunnable, 6000)
    }
    private val hideRunnable = Runnable { hideCard() }

    // ---------------- Bucle de captura: 800 ms, máx. 25 ----------------
    private val tick = object : Runnable { override fun run() {
        if (!scanning) return
        if (shots >= MAX_SHOTS) { stopScan("Escáner en pausa (25 capturas). Tocá BD para reanudar"); return }
        if (!busy) grab()
        h.postDelayed(this, INTERVAL)
    } }

    private fun grab() {
        val dm = DisplayMetrics(); @Suppress("DEPRECATION") wm.defaultDisplay.getRealMetrics(dm)
        if (dm.widthPixels != sw || dm.heightPixels != sh) {          // el juego va en horizontal: reajustar la captura
            sw = dm.widthPixels; sh = dm.heightPixels; reader?.close()
            reader = ImageReader.newInstance(sw, sh, PixelFormat.RGBA_8888, 2)
            vd?.resize(sw, sh, dm.densityDpi); vd?.surface = reader!!.surface; return
        }
        val img = reader?.acquireLatestImage() ?: return
        val bmp: Bitmap
        try {
            val p = img.planes[0]
            val full = Bitmap.createBitmap(p.rowStride / p.pixelStride, img.height, Bitmap.Config.ARGB_8888)
            full.copyPixelsFromBuffer(p.buffer)
            bmp = if (full.width != sw) Bitmap.createBitmap(full, 0, 0, sw, img.height).also { full.recycle() } else full
        } catch (e: Exception) { debug("error de captura: ${e.message}"); return } finally { img.close() }
        shots++; busy = true
        ocr.process(InputImage.fromBitmap(bmp, 0))
            .addOnSuccessListener { analyze(it) }
            .addOnFailureListener { debug("OCR falló: ${it.message}") }          // ANTI-CRASH
            .addOnCompleteListener { busy = false; bmp.recycle() }               // la foto se destruye, no se guarda
    }

    // ---------------- Contexto + COACH ----------------
    private fun lev(a: String, b: String): Int { val d = IntArray(b.length + 1) { it }
        for (i in 1..a.length) { var p = d[0]; d[0] = i
            for (j in 1..b.length) { val t = d[j]; d[j] = minOf(d[j] + 1, d[j - 1] + 1, p + if (a[i - 1] == b[j - 1]) 0 else 1); p = t } }
        return d[b.length] }

    private fun analyze(t: Text) {
        // La esquina superior derecha se ignora: ahí vive la tarjeta del asistente (así no se lee a sí misma).
        val lines = t.textBlocks.flatMap { it.lines }.filter { l -> val bb = l.boundingBox; bb == null || !(bb.centerX() > sw * 0.62 && bb.centerY() < sh * 0.25) }
        val raw = lines.joinToString(" ") { it.text }; val up = norm(raw)
        // Pantalla real del draft: "TURNO DE <nombre> DE ELEGIR" (arriba a la izquierda), modo y mapa en el banner morado.
        val turn = Regex("TURNO DE\\s+(.+?)\\s+DE\\s+([A-Z]+)").find(up)
        val inDraft = turn != null || up.contains("SIGUIENTE") || up.contains("ELEGIR") || up.contains("BANEAR")
        // AUTO-STOP solo FUERA del draft: en el draft también aparece "VS" entre los dos equipos.
        if (!inDraft && (Regex("\\bVS\\b").containsMatchIn(up) || up.contains("CARGANDO") || up.contains("LOADING"))) { stopScan("Partida en curso: escáner en pausa"); return }
        val turnName = turn?.groupValues?.get(1)?.trim()
        val ban = turn != null && turn.groupValues[2] != "ELEGIR"      // supuesto: cualquier otro verbo = fase de ban (CONFIRMAR con captura)
        val mapKey = mapWr.keys.firstOrNull { up.contains(it) }
        val mode = mapKey?.let { mapWr[it]!!.first } ?: modeWr.keys.firstOrNull { up.contains(it) }
        val ctx = listOfNotNull(mapKey?.let { "Mapa ${display[it] ?: it}" }, mode?.let { "Modo $it" }).joinToString(" • ")
        // DEBUG: poco texto o ningún indicio de draft => mostrar qué ve la cámara
        if (up.length < 15 || (!inDraft && mapKey == null)) { debug(raw); return }
        // Solo recomendar en MI turno (si conocemos mi nombre; el OCR puede errar unas letras)
        if (turnName != null && myName.isNotEmpty() && turnName != myName && !turnName.contains(myName) && lev(turnName, myName) > 2) {
            showCard("⏳ Turno de ${turnName.lowercase()}", "Esperando tu turno • $ctx"); return }
        // Los picks son retratos (no texto): el OCR no puede leerlos. Sinergia/counters quedan neutros hasta tener reconocimiento de imagen.
        val allies = emptyList<String>(); val enemies = emptyList<String>()
        val taken = (allies + enemies).toSet()
        fun wrOf(n: String): Double? = mapKey?.let { mapWr[it]!!.second[n] } ?: mode?.let { modeWr[it]?.get(n) }
            ?: modeWr.values.mapNotNull { it[n] }.average().takeIf { !it.isNaN() }

        val title: String; var sub = ctx
        if (ban) {
            // BANEAR: el brawler con mayor wr_global que NO está en TU pool (no tiene sentido banear lo que usás) ni ya elegido
            val best = allNames.filter { it !in pool && it !in taken }.mapNotNull { n -> wrOf(n)?.let { n to it } }.maxByOrNull { it.second }
            if (best == null) { debug(raw); return }
            title = "🚫 BANEA: ${display[best.first] ?: best.first}"; sub = "WR ${"%.1f".format(best.second)}% • $ctx"
        } else {
            // ELEGIR: del pool, el de mejor puntaje = sinergia con aliados + winrate + counter a rivales + (poco) trofeos
            fun score(b: String): Double {
                val w = ((wrOf(b) ?: 50.0) - 45) / 20
                val s = if (allies.isEmpty()) .5 else allies.map { a -> syn[b]?.get(a) ?: syn[a]?.get(b) ?: .5 }.average()
                val c = if (enemies.isEmpty()) .5 else enemies.map { e -> cnt[b]?.get(e) ?: .5 }.average()
                return .35 * s + .40 * w + .20 * c + .05 * (minOf(trophies[b] ?: 0, 1000) / 1000.0)
            }
            val best = pool.filter { it !in taken }.maxByOrNull { score(it) }
            if (best == null) { showCard("⚠ Pool vacío", "Abrí la app y cargá tu perfil"); return }
            val why = mutableListOf<String>(); wrOf(best)?.let { why.add("WR ${"%.1f".format(it)}%") }
            allies.firstOrNull { (syn[best]?.get(it) ?: syn[it]?.get(best) ?: 0.0) > .6 }?.let { why.add("sinergia con ${display[it] ?: it}") }
            enemies.firstOrNull { (cnt[best]?.get(it) ?: 0.0) > .6 }?.let { why.add("counter a ${display[it] ?: it}") }
            title = "✅ ELIGE: ${display[best] ?: best.lowercase().replaceFirstChar { it.uppercase() }}"; sub = (why + ctx).filter { it.isNotBlank() }.joinToString(" • ")
        }
        val key = title + (turnName ?: "")
        if (key == lastKey) return                                   // evita parpadeo y voz repetida
        lastKey = key; showCard(title, sub)
        if (voice && ttsReady) tts?.speak(title.replace(Regex("[^\\p{L}\\p{N}: ]"), "").replace("BANEA", "Banea a").replace("ELIGE", "Pica a"), TextToSpeech.QUEUE_FLUSH, null, "bd")
    }

    private fun debug(raw: String) = showCard("🔍 DEBUG: Leyó", raw.replace('\n', ' ').take(140).ifBlank { "(nada)" })

    // ---------------- Tarjeta flotante (cae desde arriba, no bloquea toques) ----------------
    private fun showCard(title: String, sub: String) {
        if (card == null) {
            cardTitle = TextView(this).apply { textSize = 22f; setTextColor(GOLD); setTypeface(null, Typeface.BOLD) }
            cardSub = TextView(this).apply { textSize = 13f; setTextColor(0xFFF1E9D6.toInt()) }
            card = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL; setPadding(44, 32, 44, 32)
                background = GradientDrawable().apply { cornerRadius = 48f; setColor(0xF2141109.toInt()); setStroke(5, GOLD) }   // fondo oscuro, borde dorado
                addView(cardTitle); addView(cardSub)
            }
            wm.addView(card, LP((maxOf(sw, sh) * 0.34).toInt(), LP.WRAP_CONTENT, LP.TYPE_APPLICATION_OVERLAY,
                LP.FLAG_NOT_FOCUSABLE or LP.FLAG_NOT_TOUCHABLE or LP.FLAG_LAYOUT_IN_SCREEN, PixelFormat.TRANSLUCENT).apply { gravity = Gravity.TOP or Gravity.END; x = 12; y = 12 })   // arriba a la derecha: no tapa turno ni mapa
            card!!.translationY = -500f; card!!.animate().translationY(0f).setDuration(350).start()   // "cae" desde arriba
        }
        cardTitle?.text = title; cardSub?.text = sub; cardSub?.visibility = if (sub.isBlank()) android.view.View.GONE else android.view.View.VISIBLE
    }

    private fun hideCard() {
        val c = card ?: return; card = null
        c.animate().translationY(-500f).setDuration(250).withEndAction { runCatching { wm.removeView(c) } }.start()
    }

    override fun onDestroy() {
        h.removeCallbacksAndMessages(null)
        runCatching { btn?.let { wm.removeView(it) }; card?.let { wm.removeView(it) } }
        tts?.shutdown(); vd?.release(); reader?.close(); proj?.stop(); ocr.close()
        super.onDestroy()
    }
}
