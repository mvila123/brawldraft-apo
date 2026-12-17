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
        const val MAX_SHOTS = 40
        const val INTERVAL = 700L
        const val PURPLE = 0xFF7E57C2.toInt()
        const val RED = 0xFFE53935.toInt()
        const val GOLD = 0xFFF5C542.toInt()
        const val MIN_POWER = 9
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

    private val ownedAll = HashSet<String>()
    private val eligiblePool = HashSet<String>()
    private val display = HashMap<String, String>()
    private val globalWr = HashMap<String, Double>()
    private val modeWr = HashMap<String, Map<String, Double>>()
    private val mapWr = HashMap<String, Pair<String, Map<String, Double>>>()
    private val mapMode = HashMap<String, String>()
    private val syn = HashMap<String, Map<String, Double>>()
    private val cnt = HashMap<String, Map<String, Double>>()
    private val roles = HashMap<String, String>()
    private val trophies = HashMap<String, Int>()
    private var allKeys = listOf<String>()

    private var voice = false
    private var myName = ""
    private var tts: TextToSpeech? = null
    private var ttsReady = false

    private fun normKey(s: String): String {
        val noAcc = Normalizer.normalize(s, Normalizer.Form.NFD).replace(Regex("\\p{M}"), "")
        return noAcc.uppercase().replace(Regex("[^A-Z0-9]+"), "_").trim('_')
    }

    private fun normText(s: String): String =
        Normalizer.normalize(s, Normalizer.Form.NFD).replace(Regex("\\p{M}"), "").uppercase().trim()

    override fun onBind(i: Intent?): IBinder? = null

    override fun onStartCommand(i: Intent?, f: Int, id: Int): Int {
        if (i == null || i.action == "STOP") { stopSelf(); return START_NOT_STICKY }

        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel("bd", "BrawlDraft", NotificationManager.IMPORTANCE_LOW)
        )
        startForeground(
            1,
            Notification.Builder(this, "bd")
                .setContentTitle("BrawlDraft AI")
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

        myName = normText(p.optString("name"))
        voice = p.optBoolean("voice")

        // Pool: SOLO brawlers que la app obtuvo de tu cuenta
        val poolArr = p.optJSONArray("pool")
        if (poolArr != null) {
            for (i in 0 until poolArr.length()) {
                val item = poolArr.opt(i)
                if (item is JSONObject) {
                    val n = normKey(item.optString("n"))
                    if (n.isNotEmpty()) {
                        ownedAll.add(n)
                        val power = item.optInt("p", 11)
                        if (power >= MIN_POWER) eligiblePool.add(n)
                        trophies[n] = item.optInt("t", 0)
                        display[n] = item.optString("n")
                    }
                } else if (item is String) {
                    val n = normKey(item)
                    if (n.isNotEmpty()) {
                        ownedAll.add(n)
                        eligiblePool.add(n)
                        display[n] = item
                    }
                }
            }
        }

        p.optJSONObject("trophies")?.let { o ->
            for (k in o.keys()) trophies[normKey(k)] = o.optInt(k, 0)
        }

        // Cargar mapas->modo ANTES de brawlers
        meta.optJSONObject("maps")?.let { ms ->
            for (mk in ms.keys()) {
                val o = ms.getJSONObject(mk)
                mapMode[normText(mk)] = normText(o.optString("mode"))
            }
        }

        // Formato nuevo: brawlers.{wr_global, wr_modes, wr_maps}
        val bm = meta.optJSONObject("brawlers")
        if (bm != null) {
            for (bk in bm.keys()) {
                val k = normKey(bk)
                if (display[k] == null) display[k] = bk
                val o = bm.optJSONObject(bk) ?: continue
                globalWr[k] = o.optDouble("wr_global", 50.0)

                o.optJSONObject("wr_modes")?.let { mm ->
                    for (mk in mm.keys()) {
                        val modeKey = normText(mk)
                        val cur = modeWr[modeKey]?.toMutableMap() ?: HashMap()
                        cur[k] = mm.optDouble(mk, 50.0)
                        modeWr[modeKey] = cur
                    }
                }

                o.optJSONObject("wr_maps")?.let { mp ->
                    for (mk in mp.keys()) {
                        val mapKey = normText(mk)
                        val mode = mapMode[mapKey] ?: ""
                        val cur = mapWr[mapKey]?.second?.toMutableMap() ?: HashMap()
                        cur[k] = mp.optDouble(mk, 50.0)
                        mapWr[mapKey] = mode to cur
                    }
                }
            }
        } else {
            // Compatibilidad formato viejo (sin promediar entre modos)
            val reserved = setOf("MAPAS", "ROLES", "SYNERGIES", "COUNTERS")
            for (k in meta.keys()) {
                val nk = normText(k)
                if (nk in reserved || nk.startsWith("_")) continue
                val o = meta.optJSONObject(k) ?: continue
                val map = HashMap<String, Double>()
                for (b in o.keys()) {
                    val bk = normKey(b)
                    if (display[bk] == null) display[bk] = b
                    val wr = o.getJSONObject(b).optDouble("wr_global", 50.0)
                    map[bk] = wr
                    val prev = globalWr[bk]
                    globalWr[bk] = if (prev == null) wr else (prev + wr) / 2.0
                }
                modeWr[nk] = map
            }
        }

        meta.optJSONObject("roles")?.let { r ->
            for (k in r.keys()) roles[normKey(k)] = r.optString(k)
        }

        fun nested(key: String, into: HashMap<String, Map<String, Double>>) =
            meta.optJSONObject(key)?.let { o ->
                for (a in o.keys()) {
                    val x = o.getJSONObject(a)
                    val inner = HashMap<String, Double>()
                    for (b in x.keys()) inner[normKey(b)] = x.optDouble(b, 0.0)
                    into[normKey(a)] = inner
                }
            }

        nested("synergies", syn)
        nested("counters", cnt)

        allKeys = display.keys.toList().ifEmpty { ownedAll.toList() }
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
            setOnClickListener { if (scanning) stopScan("Escáner detenido") else startScan() }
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
        hideCardNow()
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

    private val hideRunnable = Runnable { hideCardNow() }

    private val tick = object : Runnable {
        override fun run() {
            if (!scanning) return
            if (shots >= MAX_SHOTS) {
                stopScan("Escáner en pausa (40 capturas). Tocá BD para reanudar")
                return
            }
            if (!busy) grab()
            h.postDelayed(this, INTERVAL)
        }
    }

    private fun grab() {
        if (busy) return
        busy = true

        // Ocultar overlay para que el OCR no se lea a sí mismo
        val btnWas = btn?.visibility
        val cardWas = card?.visibility
        btn?.visibility = android.view.View.INVISIBLE
        card?.visibility = android.view.View.INVISIBLE

        h.postDelayed({
            var img: android.media.Image? = null
            try {
                img = reader?.acquireLatestImage()
                if (img == null) {
                    busy = false
                    restoreOverlay(btnWas, cardWas)
                    return@postDelayed
                }
                val bmp: Bitmap
                try {
                    val p = img.planes[0]
                    val full = Bitmap.createBitmap(p.rowStride / p.pixelStride, img.height, Bitmap.Config.ARGB_8888)
                    full.copyPixelsFromBuffer(p.buffer)
                    bmp = if (full.width != sw)
                        Bitmap.createBitmap(full, 0, 0, sw, img.height).also { full.recycle() }
                    else full
                } catch (e: Exception) {
                    debug("error captura: ${e.message}")
                    busy = false
                    restoreOverlay(btnWas, cardWas)
                    return@postDelayed
                } finally {
                    img?.close()
                }

                shots++
                ocr.process(InputImage.fromBitmap(bmp, 0))
                    .addOnSuccessListener { analyze(it) }
                    .addOnFailureListener { debug("OCR falló: ${it.message}") }
                    .addOnCompleteListener {
                        busy = false
                        bmp.recycle()
                        restoreOverlay(btnWas, cardWas)
                    }
            } catch (e: Exception) {
                busy = false
                restoreOverlay(btnWas, cardWas)
            }
        }, 80)
    }

    private fun restoreOverlay(btnWas: Int?, cardWas: Int?) {
        btn?.visibility = btnWas ?: android.view.View.VISIBLE
        card?.visibility = cardWas ?: android.view.View.VISIBLE
    }

    private fun wrStrict(key: String, mapKey: String?, mode: String?): Double {
        if (mapKey != null) mapWr[mapKey]?.second?.get(key)?.let { return it }
        if (mode != null) modeWr[mode]?.get(key)?.let { return it }
        globalWr[key]?.let { return it }
        return 50.0
    }

    private fun wrSource(key: String, mapKey: String?, mode: String?): String {
        if (mapKey != null && mapWr[mapKey]?.second?.containsKey(key) == true) return "mapa"
        if (mode != null && modeWr[mode]?.containsKey(key) == true) return "modo"
        if (globalWr.containsKey(key)) return "global"
        return "neutral"
    }

    private fun detectMode(up: String): String? {
        val aliases = mapOf(
            "GEM GRAB" to listOf("GEM GRAB", "ATRAPAGEMAS", "GEMAS"),
            "BRAWL BALL" to listOf("BRAWL BALL", "BALON BRAWL", "BALON"),
            "HEIST" to listOf("HEIST", "ATRACO"),
            "BOUNTY" to listOf("BOUNTY", "CAZA ESTELAR", "CAZARRECOMPENSAS"),
            "HOT ZONE" to listOf("HOT ZONE", "ZONA RESTRINGIDA", "ZONA ESTRATEGICA"),
            "KNOCKOUT" to listOf("KNOCKOUT", "NOQUEO")
        )
        for ((canonical, words) in aliases) {
            if (words.any { up.contains(it) }) {
                return modeWr.keys.firstOrNull { it == canonical || it.contains(canonical) } ?: canonical
            }
        }
        return modeWr.keys.firstOrNull { up.contains(it) }
    }

    private fun roleNeed(key: String, allies: Set<String>): Double {
        if (allies.isEmpty()) return 0.5
        val myRole = roles[key] ?: return 0.5
        val allyRoles = allies.mapNotNull { roles[it] }
        return if (myRole !in allyRoles) 1.0 else 0.35
    }

    private fun pickScore(
        key: String,
        mapKey: String?,
        mode: String?,
        allies: Set<String>,
        enemies: Set<String>
    ): Double {
        val wr = wrStrict(key, mapKey, mode)
        val wrNorm = ((wr - 45.0) / 20.0).coerceIn(0.0, 1.5)
        val sy = if (allies.isEmpty()) 0.5 else allies.map { a ->
            syn[key]?.get(a) ?: syn[a]?.get(key) ?: 0.5
        }.average()
        val co = if (enemies.isEmpty()) 0.5 else enemies.map { e ->
            cnt[key]?.get(e) ?: 0.5
        }.average()
        val rn = roleNeed(key, allies)
        val tr = (minOf(trophies[key] ?: 0, 1000) / 1000.0)
        return 0.34 * wrNorm + 0.20 * sy + 0.18 * co + 0.18 * rn + 0.10 * tr
    }

    private fun analyze(t: Text) {
        val raw = t.textBlocks.flatMap { it.lines }.joinToString(" ") { it.text }
        val up = normText(raw)

        val isBan = up.contains("BLOQUEAR") || up.contains("BANEAR") || up.contains("TO BAN")
        val isPick = up.contains("TE TOCA ELEGIR") || up.contains("ELEGIR") ||
                up.contains("YOUR TURN") || up.contains("PICK A")
        val turnHeader = up.contains("TURNO DE") || up.contains("TE TOCA")

        val mode = detectMode(up)
        val mapKey = mapWr.keys.firstOrNull { up.contains(it) }

        val inDraft = isBan || isPick || turnHeader ||
                up.contains("PRESELECCIONAR") || up.contains("BLOQUEADO") ||
                mode != null || mapKey != null

        val loading = up.contains("CARGANDO") || up.contains("LOADING") ||
                up.contains("PREPARATE") || up.contains("GET READY")

        if (!inDraft && loading) {
            stopScan("Partida en curso: escáner en pausa")
            return
        }

        // Turno de otro
        val turnRegex = Regex("TURNO DE (.+?) DE (BLOQUEAR|ELEGIR|BAN|PICK)")
        val tm = turnRegex.find(up)
        val turnName = tm?.groupValues?.get(1)?.trim()

        if (turnName != null && myName.isNotEmpty()) {
            val isAction = turnName.contains("BLOQUEAR") || turnName.contains("ELEGIR")
            if (!isAction && turnName != myName && !turnName.contains(myName)) {
                showCard("⏳ Turno de ${turnName.lowercase()}", "Esperando tu turno")
                return
            }
        }

        if (!inDraft && up.length < 15) {
            debug(raw)
            return
        }

        val allies = emptySet<String>()
        val enemies = emptySet<String>()
        val taken = emptySet<String>()

        val ctx = buildString {
            if (mapKey != null) append("Mapa ${display[mapKey] ?: mapKey}")
            if (mode != null) {
                if (isNotEmpty()) append(" • ")
                append("Modo $mode")
            }
            if (isEmpty()) append("Draft")
        }

        if (isBan) {
            val candidates = allKeys.filter { it !in taken }
            if (candidates.isEmpty()) { debug("Sin candidatos a ban"); return }

            val myBestPick = eligiblePool.filter { it !in taken }
                .maxByOrNull { pickScore(it, mapKey, mode, allies, enemies) }

            val bestBan = candidates
                .filter { it != myBestPick }
                .maxByOrNull { n ->
                    val wr = wrStrict(n, mapKey, mode)
                    val wrN = ((wr - 45.0) / 20.0).coerceIn(0.0, 1.5)
                    val countersMyBest = if (myBestPick != null) (cnt[n]?.get(myBestPick) ?: 0.0) else 0.0
                    wrN + 0.30 * countersMyBest
                } ?: return

            val wr = wrStrict(bestBan, mapKey, mode)
            val src = wrSource(bestBan, mapKey, mode)
            val extra = buildString {
                if (myBestPick != null && (cnt[bestBan]?.get(myBestPick) ?: 0.0) > 0.6)
                    append(" • Counter a ${display[myBestPick] ?: myBestPick}")
            }
            val title = "🚫 BANEA: ${display[bestBan] ?: bestBan}"
            val sub = "WR $src ${"%.1f".format(wr)}% • $ctx$extra"

            val key = title + "|" + ctx
            if (key == lastKey) return
            lastKey = key
            showCard(title, sub)
            speak(title)
        } else if (isPick) {
            val candidates = eligiblePool.filter { it !in taken }
            if (candidates.isEmpty()) {
                showCard("⚠ Sin brawlers disponibles", "Revisá tu perfil (power >= $MIN_POWER)")
                return
            }

            val best = candidates.maxByOrNull { pickScore(it, mapKey, mode, allies, enemies) } ?: return
            val wr = wrStrict(best, mapKey, mode)
            val src = wrSource(best, mapKey, mode)

            val why = mutableListOf<String>()
            why.add("WR $src ${"%.1f".format(wr)}%")
            allies.firstOrNull { (syn[best]?.get(it) ?: syn[it]?.get(best) ?: 0.0) > 0.6 }
                ?.let { why.add("sinergia con ${display[it] ?: it}") }
            enemies.firstOrNull { (cnt[best]?.get(it) ?: 0.0) > 0.6 }
                ?.let { why.add("counter a ${display[it] ?: it}") }
            if (allies.isEmpty() && enemies.isEmpty()) why.add("sin visión de picks")

            val title = "✅ ELIGE: ${display[best] ?: best}"
            val sub = (why + ctx).joinToString(" • ")

            val key = title + "|" + ctx
            if (key == lastKey) return
            lastKey = key
            showCard(title, sub)
            speak(title)
        } else {
            showCard("⏳ Detectando fase…", ctx)
        }
    }

    private fun speak(title: String) {
        if (!voice || !ttsReady) return
        val text = title.replace(Regex("[^\\p{L}\\p{N}: ]"), "")
            .replace("BANEA", "Banea a")
            .replace("ELIGE", "Pica a")
        tts?.speak(text, TextToSpeech.QUEUE_FLUSH, null, "bd")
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

    private fun hideCardNow() {
        val c = card ?: return
        card = null
        c.animate().translationY(-500f).setDuration(200)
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