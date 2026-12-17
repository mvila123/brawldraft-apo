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

class OverlayService : Service() {
    companion object {
        @Volatile var payload: String = "{}"
        const val MAX_SHOTS = 25
        const val INTERVAL = 800L
        const val PURPLE = 0xFF7E57C2.toInt()
        const val RED = 0xFFE53935.toInt()
        const val GOLD = 0xFFF5C542.toInt()
    }

    private lateinit var wm: WindowManager
    private val h = Handler(Looper.getMainLooper())
    private val ocr = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
    private var proj: MediaProjection? = null
    private var reader: ImageReader? = null
    private var vd: VirtualDisplay? = null
    private var btn: TextView? = null
    private var card: LinearLayout? = null
    private var cardTitle: TextView? = null
    private var cardSub: TextView? = null
    private var sw = 0
    private var sh = 0
    private var scanning = false
    private var busy = false
    private var shots = 0
    private var lastKey = ""

    private var pool = setOf<String>()
    private var trophies = mapOf<String, Int>()
    private var voice = false
    private val modeWr = HashMap<String, Map<String, Double>>()
    private val mapWr = HashMap<String, Pair<String, Map<String, Double>>>()
    private val syn = HashMap<String, Map<String, Double>>()
    private val cnt = HashMap<String, Map<String, Double>>()
    private val display = HashMap<String, String>()
    private var allNames = listOf<String>()
    private var tts: TextToSpeech? = null
    private var ttsReady = false
    private var myName = ""

    // Quita tildes, pasa a mayúsculas y limpia espacios
    private fun norm(s: String) = Normalizer.normalize(s, Normalizer.Form.NFD)
        .replace(Regex("\\p{M}"), "").uppercase().trim()

    override fun onBind(i: Intent?): IBinder? = null

    override fun onStartCommand(i: Intent?, f: Int, id: Int): Int {
        if (i == null || i.action == "STOP") {
            stopSelf()
            return START_NOT_STICKY
        }

        getSystemService(NotificationManager::class.java)
            .createNotificationChannel(
                NotificationChannel("bd", "BrawlDraft", NotificationManager.IMPORTANCE_LOW)
            )
        startForeground(
            1,
            Notification.Builder(this, "bd")
                .setContentTitle("BrawlDraft AI activo")
                .setSmallIcon(android.R.drawable.ic_menu_view).build(),
            ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
        )

        loadPayload()
        @Suppress("DEPRECATION") val data = i.getParcelableExtra<Intent>("data")!!
        proj = getSystemService(MediaProjectionManager::class.java)
            .getMediaProjection(i.getIntExtra("code", 0), data)
        proj!!.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() { stopSelf() }
        }, h)

        wm = getSystemService(WINDOW_SERVICE) as WindowManager
        val dm = DisplayMetrics()
        @Suppress("DEPRECATION") wm.defaultDisplay.getRealMetrics(dm)
        sw = dm.widthPixels
        sh = dm.heightPixels
        reader = ImageReader.newInstance(sw, sh, PixelFormat.RGBA_8888, 2)
        vd = proj!!.createVirtualDisplay(
            "bd", sw, sh, dm.densityDpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            reader!!.surface, null, h
        )

        if (voice) tts = TextToSpeech(this) { s ->
            ttsReady = s == TextToSpeech.SUCCESS
            if (ttsReady) tts?.language = Locale("es", "AR")
        }

        showButton()
        return START_NOT_STICKY
    }

    private fun loadPayload() {
        val p = JSONObject(payload)
        val meta = p.optJSONObject("meta") ?: JSONObject()

        pool = p.optJSONArray("pool")?.let { a ->
            (0 until a.length()).map { norm(a.getString(it)) }.toSet()
        } ?: emptySet()

        trophies = p.optJSONObject("trophies")?.let { o ->
            o.keys().asSequence().associate { norm(it) to o.getInt(it) }
        } ?: emptyMap()

        voice = p.optBoolean("voice")
        myName = norm(p.optString("name"))

        val reserved = setOf("mapas", "roles", "synergies", "counters")

        for (k in meta.keys()) {
            if (k in reserved || k.startsWith("_")) continue
            val o = meta.optJSONObject(k) ?: continue
            modeWr[norm(k)] = o.keys().asSequence().associate { b ->
                display[norm(b)] = b
                norm(b) to o.getJSONObject(b).optDouble("wr_global", 50.0)
            }
        }

        meta.optJSONObject("mapas")?.let { m ->
            for (mn in m.keys()) {
                val o = m.getJSONObject(mn)
                val w = o.optJSONObject("wr") ?: JSONObject()
                mapWr[norm(mn)] = norm(o.optString("modo")) to w.keys().asSequence()
                    .associate { b -> norm(b) to w.getDouble(b) }
            }
        }

        fun nested(key: String, into: HashMap<String, Map<String, Double>>) =
            meta.optJSONObject(key)?.let { o ->
                for (a in o.keys()) {
                    val x = o.getJSONObject(a)
                    into[norm(a)] = x.keys().asSequence().associate { b ->
                        norm(b) to x.getDouble(b)
                    }
                }
            }

        nested("synergies", syn)
        nested("counters", cnt)
        allNames = display.keys.toList()
    }

    private fun circle(c: Int) = GradientDrawable().apply {
        shape = GradientDrawable.OVAL
        setColor(c)
    }

    private fun showButton() {
        btn = TextView(this).apply {
            text = "BD"
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            textSize = 16f
            setTypeface(null, Typeface.BOLD)
            background = circle(PURPLE)
            setOnClickListener {
                if (scanning) stopScan("Escáner detenido") else startScan()
            }
            setOnLongClickListener { stopSelf(); true }
        }

        wm.addView(btn, LP(
            150, 150,
            LP.TYPE_APPLICATION_OVERLAY,
            LP.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.END
            x = 16
            y = 300
        })
    }

    private fun startScan() {
        scanning = true
        shots = 0
        lastKey = ""
        btn?.background = circle(RED)
        h.removeCallbacks(hideRunnable)
        h.removeCallbacks(tick)
        h.post(tick)
    }

    private fun stopScan(msg: String?) {
        scanning = false
        h.removeCallbacks(tick)
        btn?.background = circle(PURPLE)
        if (msg != null) showCard("⏸ $msg", "")
        h.postDelayed(hideRunnable, 6000)
    }

    private val hideRunnable = Runnable { hideCard() }

    private val tick = object : Runnable {
        override fun run() {
            if (!scanning) return
            if (shots >= MAX_SHOTS) {
                stopScan("Escáner en pausa (25 capturas). Tocá BD para reanudar")
                return
            }
            if (!busy) grab()
            h.postDelayed(this, INTERVAL)
        }
    }

    private fun grab() {
        val dm = DisplayMetrics()
        @Suppress("DEPRECATION") wm.defaultDisplay.getRealMetrics(dm)

        if (dm.widthPixels != sw || dm.heightPixels != sh) {
            sw = dm.widthPixels
            sh = dm.heightPixels
            reader?.close()
            reader = ImageReader.newInstance(sw, sh, PixelFormat.RGBA_8888, 2)
            vd?.resize(sw, sh, dm.densityDpi)
            vd?.surface = reader!!.surface
            return
        }

        val img = reader?.acquireLatestImage() ?: return
        val bmp: Bitmap

        try {
            val p = img.planes[0]
            val full = Bitmap.createBitmap(p.rowStride / p.pixelStride, img.height, Bitmap.Config.ARGB_8888)
            full.copyPixelsFromBuffer(p.buffer)
            bmp = if (full.width != sw)
                Bitmap.createBitmap(full, 0, 0, sw, img.height).also { full.recycle() }
            else full
        } catch (e: Exception) {
            debug("error de captura: ${e.message}")
            return
        } finally {
            img.close()
        }

        shots++
        busy = true
        ocr.process(InputImage.fromBitmap(bmp, 0))
            .addOnSuccessListener { analyze(it) }
            .addOnFailureListener { debug("OCR falló: ${it.message}") }
            .addOnCompleteListener {
                busy = false
                bmp.recycle()
            }
    }

    private fun lev(a: String, b: String): Int {
        val d = IntArray(b.length + 1) { it }
        for (i in 1..a.length) {
            var prev = d[0]
            d[0] = i
            for (j in 1..b.length) {
                val temp = d[j]
                d[j] = minOf(
                    d[j] + 1,
                    d[j - 1] + 1,
                    prev + if (a[i - 1] == b[j - 1]) 0 else 1
                )
                prev = temp
            }
        }
        return d[b.length]
    }

    // Detecta el modo tanto en español como en inglés
    private fun detectMode(up: String): String? {
        val aliases = mapOf(
            "GEM GRAB" to listOf("GEM GRAB", "ATRAPAGEMAS", "GEMAS"),
            "BRAWL BALL" to listOf("BRAWL BALL", "BALON BRAWL", "BALOMPIE", "BALON"),
            "HEIST" to listOf("HEIST", "ATRACO"),
            "BOUNTY" to listOf("BOUNTY", "CAZA ESTELAR", "CAZARRECOMPENSAS"),
            "HOT ZONE" to listOf("HOT ZONE", "ZONA RESTRINGIDA", "ZONA ESTRATEGICA"),
            "KNOCKOUT" to listOf("KNOCKOUT", "NOQUEO")
        )

        for ((canonical, words) in aliases) {
            if (words.any { up.contains(it) }) {
                modeWr.keys.firstOrNull { it == canonical || it.contains(canonical) }?.let { return it }
                return canonical
            }
        }

        return modeWr.keys.firstOrNull { up.contains(it) }
    }

    // Detecta si es fase de ban o pick en ES/EN
    private fun isBanText(up: String): Boolean {
        val words = listOf("BLOQUEAR", "BANEAR", "BAN A", "TO BAN", "BANNING", "BAN ")
        return words.any { up.contains(it) }
    }

    private fun isPickText(up: String): Boolean {
        val words = listOf("ELEGIR", "SELECCIONA", "PRESELECCIONAR", "PICK A", "TO PICK", "SELECT A", "CHOOSE")
        return words.any { up.contains(it) }
    }

    private fun analyze(t: Text) {
        // Ignora la esquina superior derecha donde está nuestra propia tarjeta
        val lines = t.textBlocks.flatMap { it.lines }.filter { l ->
            val bb = l.boundingBox
            bb == null || !(bb.centerX() > sw * 0.62 && bb.centerY() < sh * 0.25)
        }

        val raw = lines.joinToString(" ") { it.text }
        val up = norm(raw)

        val banPhase = isBanText(up)
        val pickPhase = isPickText(up)
        val turnHeader = up.contains("TURNO DE") || up.contains("YOUR TURN") ||
                up.contains("ES TU TURNO") || up.contains("TU TURNO")

        val mode = detectMode(up)
        val mapKey = mapWr.keys.firstOrNull { up.contains(it) }

        // Consideramos que estamos en draft si hay palabras de ban/pick/turno o modo detectado
        val inDraft = banPhase || pickPhase || turnHeader || mode != null

        // Auto-stop SOLO si claramente arrancó la partida/carga y NO estamos en draft
        val loadingWords = up.contains("CARGANDO") || up.contains("LOADING") ||
                up.contains("PREPARATE") || up.contains("GET READY")
        if (!inDraft && loadingWords) {
            stopScan("Partida en curso: escáner en pausa")
            return
        }

        // Si hay "VS" pero no hay ningún indicio de draft ni modo/mapa, probablemente es pantalla de carga
        if (!inDraft && Regex("\\bVS\\b").containsMatchIn(up) && raw.length < 40) {
            stopScan("Partida en curso: escáner en pausa")
            return
        }

        // Intento de detectar nombre en "TURNO DE <NOMBRE> DE ..."
        val turnRegex = Regex("TURNO DE\\s+(.+?)\\s+DE\\s+([A-Z]+)")
        val turnMatch = turnRegex.find(up)
        val turnName = turnMatch?.groupValues?.get(1)?.trim()

        // Si detectamos claramente el turno de otro jugador (no es "BLOQUEAR"/"ELEGIR"), esperamos
        if (turnName != null && myName.isNotEmpty()) {
            val isActionWord = turnName.contains("BLOQUEAR") || turnName.contains("ELEGIR") ||
                    turnName.contains("BAN") || turnName.contains("PICK")
            if (!isActionWord && turnName != myName && !turnName.contains(myName) && lev(turnName, myName) > 2) {
                val ctx = listOfNotNull(
                    mapKey?.let { "Mapa ${display[it] ?: it}" },
                    mode?.let { "Modo $it" }
                ).joinToString(" • ")
                showCard("⏳ Turno de ${turnName.lowercase()}", "Esperando tu turno • $ctx")
                return
            }
        }

        // Si no hay suficiente info y no es draft, mostrar debug
        if (!inDraft && up.length < 15) {
            debug(raw)
            return
        }

        val ban = banPhase || (!pickPhase && turnMatch != null && !turnMatch.groupValues[2].contains("ELEGIR") && !turnMatch.groupValues[2].contains("PICK"))

        val finalMode = mode ?: mapKey?.let { mapWr[it]!!.first } ?: "GEM GRAB"

        val ctx = listOfNotNull(
            mapKey?.let { "Mapa ${display[it] ?: it}" },
            "Modo $finalMode"
        ).joinToString(" • ")

        val allies = emptyList<String>()
        val enemies = emptyList<String>()
        val taken = (allies + enemies).toSet()

        fun wrOf(n: String): Double? {
            return mapKey?.let { mapWr[it]!!.second[n] }
                ?: modeWr[finalMode]?.get(n)
                ?: modeWr.values.mapNotNull { it[n] }.average().takeIf { !it.isNaN() }
        }

        val title: String
        var sub = ctx

        if (ban) {
            // BAN: brawler con mayor WR que NO esté en tu pool
            val best = allNames
                .filter { it !in pool && it !in taken }
                .mapNotNull { n -> wrOf(n)?.let { n to it } }
                .maxByOrNull { it.second }

            if (best == null) {
                debug(raw)
                return
            }

            title = "🚫 BANEA: ${display[best.first] ?: best.first}"
            sub = "WR ${"%.1f".format(best.second)}% • $ctx"
        } else {
            // PICK: mejor brawler de tu pool según sinergia + WR + counters
            fun score(b: String): Double {
                val w = ((wrOf(b) ?: 50.0) - 45) / 20
                val s = if (allies.isEmpty()) .5 else allies.map { a ->
                    syn[b]?.get(a) ?: syn[a]?.get(b) ?: .5
                }.average()
                val c = if (enemies.isEmpty()) .5 else enemies.map { e ->
                    cnt[b]?.get(e) ?: .5
                }.average()
                return .35 * s + .40 * w + .20 * c +
                        .05 * (minOf(trophies[b] ?: 0, 1000) / 1000.0)
            }

            val best = pool.filter { it !in taken }.maxByOrNull { score(it) }
            if (best == null) {
                showCard("⚠ Pool vacío", "Abrí la app y cargá tu perfil")
                return
            }

            val why = mutableListOf<String>()
            wrOf(best)?.let { why.add("WR ${"%.1f".format(it)}%") }
            allies.firstOrNull { (syn[best]?.get(it) ?: syn[it]?.get(best) ?: 0.0) > .6 }
                ?.let { why.add("sinergia con ${display[it] ?: it}") }
            enemies.firstOrNull { (cnt[best]?.get(it) ?: 0.0) > .6 }
                ?.let { why.add("counter a ${display[it] ?: it}") }

            title = "✅ ELIGE: ${display[best] ?: best.lowercase().replaceFirstChar { it.uppercase() }}"
            sub = (why + ctx).filter { it.isNotBlank() }.joinToString(" • ")
        }

        val key = title + "|" + (turnName ?: "") + "|" + finalMode
        if (key == lastKey) return

        lastKey = key
        showCard(title, sub)

        if (voice && ttsReady) {
            tts?.speak(
                title.replace(Regex("[^\\p{L}\\p{N}: ]"), "")
                    .replace("BANEA", "Banea a")
                    .replace("ELIGE", "Pica a"),
                TextToSpeech.QUEUE_FLUSH, null, "bd"
            )
        }
    }

    private fun debug(raw: String) =
        showCard("🔍 DEBUG: Leyó", raw.replace('\n', ' ').take(140).ifBlank { "(nada)" })

    private fun showCard(title: String, sub: String) {
        if (card == null) {
            cardTitle = TextView(this).apply {
                textSize = 22f
                setTextColor(GOLD)
                setTypeface(null, Typeface.BOLD)
            }
            cardSub = TextView(this).apply {
                textSize = 13f
                setTextColor(0xFFF1E9D6.toInt())
            }
            card = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(44, 32, 44, 32)
                background = GradientDrawable().apply {
                    cornerRadius = 48f
                    setColor(0xF2141109.toInt())
                    setStroke(5, GOLD)
                }
                addView(cardTitle)
                addView(cardSub)
            }

            wm.addView(card, LP(
                (maxOf(sw, sh) * 0.34).toInt(),
                LP.WRAP_CONTENT,
                LP.TYPE_APPLICATION_OVERLAY,
                LP.FLAG_NOT_FOCUSABLE or LP.FLAG_NOT_TOUCHABLE or LP.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT
            ).apply {
                gravity = Gravity.TOP or Gravity.END
                x = 12
                y = 12
            })

            card!!.translationY = -500f
            card!!.animate().translationY(0f).setDuration(350).start()
        }

        cardTitle?.text = title
        cardSub?.text = sub
        cardSub?.visibility = if (sub.isBlank()) android.view.View.GONE else android.view.View.VISIBLE
    }

    private fun hideCard() {
        val c = card ?: return
        card = null
        c.animate().translationY(-500f).setDuration(250)
            .withEndAction { runCatching { wm.removeView(c) } }.start()
    }

    override fun onDestroy() {
        h.removeCallbacksAndMessages(null)
        runCatching {
            btn?.let { wm.removeView(it) }
            card?.let { wm.removeView(it) }
        }
        tts?.shutdown()
        vd?.release()
        reader?.close()
        proj?.stop()
        ocr.close()
        super.onDestroy()
    }
}