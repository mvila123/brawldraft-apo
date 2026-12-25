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
import android.util.DisplayMetrics
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.view.WindowManager.LayoutParams as LP
import android.view.animation.TranslateAnimation
import android.widget.LinearLayout
import android.widget.TextView
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.Text
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import org.json.JSONArray
import org.json.JSONObject
import java.text.Normalizer
import java.util.Locale
import kotlin.math.sqrt

private class Kit(
    val gadgets: List<Pair<String, Set<String>>>, val stars: List<Pair<String, Set<String>>>,
    val hyper: Pair<String, Set<String>>?, val closedGadget: String?, val closedStar: String?,
    val openGadget: String?, val openStar: String?)
private class B(val key: String, val name: String, val wrGlobal: Double?, val wrModes: Map<String, Double>, val wrMaps: Map<String, Double>, val kit: Kit)
private class MapInfo(val name: String, val mode: String, val walls: String, val bushes: String, val openness: String, val objective: String)
private class Icon(val bmp: Bitmap, val edge: FloatArray)

private fun mapTypeOf(m: MapInfo?): String = when {
    m == null -> "mixed"
    m.openness == "high" -> "open"
    m.walls == "high" || m.bushes == "high" -> "closed"
    else -> "mixed"
}

class OverlayService : Service() {
    companion object {
        @Volatile var payload: String = "{}"
        const val MIN_POWER = 11
        const val MAX_SHOTS = 40
        const val INTERVAL = 700L
        const val BUSY_TIMEOUT = 3000L
        const val HIDE_DELAY = 150L
        const val SIM_MIN = 0.75f
        const val PICK_SIM_MIN = 0.70f
        const val CARD_TTL = 6000L
        private val ALLY_ROIS = listOf(intArrayOf(90, 130, 190), intArrayOf(90, 335, 190), intArrayOf(90, 540, 190))
        private val ENEMY_ROIS = listOf(intArrayOf(160, 815, 165), intArrayOf(362, 815, 165), intArrayOf(565, 815, 165))
        const val ICON = 48
        const val ROWS = 31
        const val PURPLE = 0xFF7E57C2.toInt(); const val RED = 0xFFE53935.toInt(); const val GOLD = 0xFFF5C542.toInt()

        fun key(s: String): String = Normalizer.normalize(s, Normalizer.Form.NFD).replace(Regex("\\p{M}"), "")
            .uppercase(Locale.ROOT).replace("&", "_AND_").replace(Regex("[^A-Z0-9]+"), "_").trim('_')
        fun plain(s: String): String = Normalizer.normalize(s, Normalizer.Form.NFD).replace(Regex("\\p{M}"), "")
            .uppercase(Locale.ROOT).replace(Regex("[^A-Z0-9]+"), " ").trim()

        private val DRAFT_SIGNS = listOf("TURNO DE", "BLOQUEAR", "ELEGIR", "PRESELECCIONAR", "BLOQUEADO", "BANNED", "SIGUIENTE")
        private val LOADING_SIGNS = listOf("CARGANDO", "LOADING", "PREPARATE", "GET READY")
        private val MODES = mapOf(
            "GEM_GRAB" to listOf("GEM GRAB", "ATRAPAGEMAS"), "BRAWL_BALL" to listOf("BRAWL BALL", "BALON BRAWL"),
            "HEIST" to listOf("HEIST", "ATRACO"), "BOUNTY" to listOf("BOUNTY", "CAZA ESTELAR"),
            "HOT_ZONE" to listOf("HOT ZONE", "ZONA RESTRINGIDA"), "KNOCKOUT" to listOf("KNOCKOUT", "NOQUEO"))
        private val FALLBACK = mapOf(
            "BRAWL_BALL" to MapInfo("", "BRAWL_BALL", "mid", "mid", "mid", "ball"),
            "HEIST" to MapInfo("", "HEIST", "mid", "mid", "mid", "safe"),
            "HOT_ZONE" to MapInfo("", "HOT_ZONE", "mid", "mid", "mid", "zone"),
            "GEM_GRAB" to MapInfo("", "GEM_GRAB", "mid", "mid", "mid", "gems"),
            "BOUNTY" to MapInfo("", "BOUNTY", "mid", "mid", "mid", "stars"),
            "KNOCKOUT" to MapInfo("", "KNOCKOUT", "mid", "mid", "mid", "none"))
    }

    private lateinit var wm: WindowManager
    private val h = Handler(Looper.getMainLooper())
    private val ocr = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
    private var proj: MediaProjection? = null; private var reader: ImageReader? = null; private var vd: VirtualDisplay? = null
    private var btn: TextView? = null; private var card: LinearLayout? = null
    private var cardTitle: TextView? = null; private var cardSub: TextView? = null
    private var sw = 0; private var sh = 0
    private var scanning = false; private var busy = false; private var busySince = 0L
    private var shots = 0; private var lastKey = ""
    private val taken = HashSet<String>(); private var unknownTaken = 0
    private val allyPicks = LinkedHashSet<String>(); private val enemyPicks = LinkedHashSet<String>()
    private var rankName = "DIAMANTE"; private var safe = true

    private var myName = ""
    private val ownedAll = LinkedHashSet<String>(); private val eligible = LinkedHashSet<String>()
    private val trophies = HashMap<String, Int>()
    private val display = HashMap<String, String>()
    private val brawlers = HashMap<String, B>(); private val maps = HashMap<String, MapInfo>(); private val modeDefaults = HashMap<String, MapInfo>()
    private val roles = HashMap<String, String>()
    private val syn = HashMap<String, Map<String, Double>>(); private val cnt = HashMap<String, Map<String, Double>>()
    private val icons = HashMap<String, Icon>()

    override fun onBind(i: Intent?): IBinder? = null

    override fun onStartCommand(i: Intent?, f: Int, id: Int): Int {
        if (i == null || i.action == "STOP") { stopSelf(); return START_NOT_STICKY }
        getSystemService(NotificationManager::class.java).createNotificationChannel(NotificationChannel("bd", "BrawlDraft", NotificationManager.IMPORTANCE_LOW))
        startForeground(1, Notification.Builder(this, "bd").setContentTitle("BrawlDraft AI activo").setContentText("Botón BD flotante")
            .setSmallIcon(android.R.drawable.ic_menu_view).setOngoing(true).build(), ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
        if (btn != null) return START_NOT_STICKY
        wm = getSystemService(WINDOW_SERVICE) as WindowManager
        try { loadPayload(); loadIcons() } catch (e: Exception) { stopSelf(); return START_NOT_STICKY }
        @Suppress("DEPRECATION") val data = i.getParcelableExtra<Intent>("data")
        if (data == null) { stopSelf(); return START_NOT_STICKY }
        proj = getSystemService(MediaProjectionManager::class.java).getMediaProjection(i.getIntExtra("code", 0), data)
        proj!!.registerCallback(object : MediaProjection.Callback() { override fun onStop() { stopSelf() } }, h)
        val dm = DisplayMetrics(); @Suppress("DEPRECATION") wm.defaultDisplay.getRealMetrics(dm)
        sw = dm.widthPixels; sh = dm.heightPixels
        reader = ImageReader.newInstance(sw, sh, PixelFormat.RGBA_8888, 2)
        vd = proj!!.createVirtualDisplay("bd", sw, sh, dm.densityDpi, DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, reader!!.surface, null, h)
        showButton()
        return START_NOT_STICKY
    }

    private fun dmap(o: JSONObject?): Map<String, Double> {
        val r = HashMap<String, Double>(); if (o == null) return r
        for (k in o.keys()) r[key(k)] = o.optDouble(k, 50.0); return r
    }
    private fun tagsOf(o: JSONObject?): Set<String> =
        o?.optJSONArray("tags")?.let { a -> (0 until a.length()).map { a.getString(it) }.toSet() }?.takeIf { it.isNotEmpty() } ?: setOf("utility")
    private fun named(a: JSONArray?): List<Pair<String, Set<String>>> =
        if (a == null) emptyList() else (0 until a.length()).map { val o = a.getJSONObject(it); o.optString("name") to tagsOf(o) }
    private fun mapInfo(name: String, o: JSONObject) = MapInfo(name, o.optString("mode"), o.optString("walls", "mid"),
        o.optString("bushes", "mid"), o.optString("openness", "mid"), o.optString("objective", "none"))
    private fun nested(o: JSONObject?, into: HashMap<String, Map<String, Double>>) {
        if (o == null) return
        for (a in o.keys()) into[key(a)] = dmap(o.optJSONObject(a))
    }

    private fun loadPayload() {
        val p = JSONObject(payload)
        myName = plain(p.optString("name"))
        rankName = p.optString("draft_rank", "DIAMANTE").uppercase(Locale.ROOT); safe = rankName == "DIAMANTE"
        val pa = p.optJSONArray("pool") ?: JSONArray()
        for (i in 0 until pa.length()) {
            val o = pa.getJSONObject(i); val k = key(o.optString("n"))
            ownedAll.add(k); trophies[k] = o.optInt("t", 0)
            if (o.optInt("p", 0) >= MIN_POWER) eligible.add(k)
        }
        val meta = p.optJSONObject("meta") ?: JSONObject()
        val bo = meta.optJSONObject("brawlers")
        if (bo != null) for (n in bo.keys()) {
            val o = bo.getJSONObject(n)
            if (o.has("released") && !o.optBoolean("released", true)) continue
            val k = key(n); display[k] = n
            val g = o.optJSONObject("gears"); val notes = o.optJSONObject("kit_notes")
            val closed = notes?.optJSONObject("closed"); val open = notes?.optJSONObject("open")
            val kit = Kit(named(g?.optJSONArray("gadgets")), named(g?.optJSONArray("star_powers")),
                g?.optJSONObject("hypercharge")?.let { it.optString("name") to tagsOf(it) },
                closed?.optString("gadget")?.takeIf { it.isNotEmpty() }, closed?.optString("star")?.takeIf { it.isNotEmpty() },
                open?.optString("gadget")?.takeIf { it.isNotEmpty() }, open?.optString("star")?.takeIf { it.isNotEmpty() })
            brawlers[k] = B(k, n, if (o.has("wr_global")) o.optDouble("wr_global") else null, dmap(o.optJSONObject("wr_modes")), dmap(o.optJSONObject("wr_maps")), kit)
        }
        meta.optJSONObject("maps")?.let { mo -> for (n in mo.keys()) maps[key(n)] = mapInfo(n, mo.getJSONObject(n)) }
        meta.optJSONObject("mode_defaults")?.let { mo -> for (n in mo.keys()) modeDefaults[key(n)] = mapInfo("", mo.getJSONObject(n).put("mode", n)) }
        meta.optJSONObject("roles")?.let { ro -> for (n in ro.keys()) roles[key(n)] = ro.optString(n) }
        nested(meta.optJSONObject("synergies"), syn); nested(meta.optJSONObject("counters"), cnt)
    }

    private fun loadIcons() {
        val files = assets.list("brawlers") ?: return
        for (f in files) {
            if (!f.endsWith(".png")) continue
            runCatching {
                val raw = assets.open("brawlers/$f").use { BitmapFactory.decodeStream(it) } ?: return@runCatching
                val s = Bitmap.createScaledBitmap(raw, ICON, ICON, true); if (s !== raw) raw.recycle()
                icons[f.removeSuffix(".png")] = Icon(s, edgeVec(s))
            }
        }
    }

    private fun edgeVec(b: Bitmap): FloatArray {
        val n = b.width * b.height; val px = IntArray(n); b.getPixels(px, 0, b.width, 0, 0, b.width, b.height)
        val g = FloatArray(n) { val c = px[it]; 0.299f * ((c shr 16) and 255) + 0.587f * ((c shr 8) and 255) + 0.114f * (c and 255) }
        val w = b.width; val v = FloatArray((ROWS - 1) * (w - 2)); var idx = 0
        for (y in 1 until ROWS) for (x in 1 until w - 1) {
            val gx = (g[(y - 1) * w + x + 1] + 2 * g[y * w + x + 1] + g[(y + 1) * w + x + 1]) - (g[(y - 1) * w + x - 1] + 2 * g[y * w + x - 1] + g[(y + 1) * w + x - 1])
            val gy = (g[(y + 1) * w + x - 1] + 2 * g[(y + 1) * w + x] + g[(y + 1) * w + x + 1]) - (g[(y - 1) * w + x - 1] + 2 * g[(y - 1) * w + x] + g[(y - 1) * w + x + 1])
            v[idx++] = sqrt(gx * gx + gy * gy)
        }
        var mean = 0f; for (a in v) mean += a; mean /= v.size
        var norm = 0f; for (i in v.indices) { v[i] -= mean; norm += v[i] * v[i] }
        norm = sqrt(norm); if (norm > 1e-6f) for (i in v.indices) v[i] /= norm
        return v
    }

    private fun detectTaken(t: Text, bmp: Bitmap) {
        var unknown = 0
        for (blk in t.textBlocks) for (ln in blk.lines) for (el in ln.elements) {
            val w = plain(el.text); if (w != "BLOQUEADO" && w != "BANNED") continue
            val bb = el.boundingBox ?: continue
            val side = (bb.width() * 1.15f).toInt().coerceIn(60, 400)
            if (side > bmp.width || side > bmp.height || icons.isEmpty()) { unknown++; continue }
            val left = (bb.centerX() - side / 2).coerceIn(0, bmp.width - side)
            val top = ((bb.bottom + side * 0.10f).toInt() - side).coerceIn(0, bmp.height - side)
            val crop = Bitmap.createBitmap(bmp, left, top, side, side)
            val small = Bitmap.createScaledBitmap(crop, ICON, ICON, true)
            if (crop !== small) crop.recycle()
            val v = edgeVec(small); small.recycle()
            var bestK: String? = null; var bestS = -1f
            for ((k, ic) in icons) { var s = 0f; for (i in v.indices) s += v[i] * ic.edge[i]; if (s > bestS) { bestS = s; bestK = k } }
            if (bestK != null && bestS > SIM_MIN) taken.add(bestK) else unknown++
        }
        unknownTaken = unknown
    }

    private fun rankLabel() = when (rankName) { "MITICO" -> "Mítico"; "LEGENDARIO" -> "Legendario"; "MAESTRO" -> "Maestro"; else -> "Diamante" }

    private fun matchRoi(bmp: Bitmap, r: IntArray): String? {
        if (icons.isEmpty()) return null
        val sx = bmp.width / 2400f; val sy = bmp.height / 1080f
        val side = minOf((r[2] * sx).toInt(), (r[2] * sy).toInt())
        val x = (r[0] * sx).toInt(); val y = (r[1] * sy).toInt()
        if (side < 40 || x < 0 || y < 0 || x + side > bmp.width || y + side > bmp.height) return null
        val crop = Bitmap.createBitmap(bmp, x, y, side, side)
        val small = Bitmap.createScaledBitmap(crop, ICON, ICON, true)
        if (crop !== small) crop.recycle()
        val v = edgeVec(small); small.recycle()
        var bestK: String? = null; var bestS = -1f
        for ((k, ic) in icons) { var sc = 0f; for (i in v.indices) sc += v[i] * ic.edge[i]; if (sc > bestS) { bestS = sc; bestK = k } }
        return if (bestK != null && bestS > PICK_SIM_MIN) bestK else null
    }

    /** FIX V5.1: saltea ROIs ya detectados → menos CPU cuando ya hay 3 aliados / 3 enemigos. */
    private fun detectRois(bmp: Bitmap) {
        if (allyPicks.size < 3) {
            for (r in ALLY_ROIS) {
                val k = matchRoi(bmp, r) ?: continue
                if (k !in allyPicks) { allyPicks.add(k); taken.add(k) }
            }
        }
        if (enemyPicks.size < 3) {
            for (r in ENEMY_ROIS) {
                val k = matchRoi(bmp, r) ?: continue
                if (k !in enemyPicks) { enemyPicks.add(k); taken.add(k) }
            }
        }
    }

    private fun circle(c: Int) = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(c) }

    private fun showButton() {
        btn = TextView(this).apply {
            text = "BD"; gravity = Gravity.CENTER; setTextColor(Color.WHITE); textSize = 16f; setTypeface(null, Typeface.BOLD); background = circle(PURPLE)
            setOnClickListener { if (scanning) stopScan("Escáner detenido") else startScan() }
            setOnLongClickListener { stopSelf(); true }
        }
        wm.addView(btn, LP(150, 150, LP.TYPE_APPLICATION_OVERLAY, LP.FLAG_NOT_FOCUSABLE, PixelFormat.TRANSLUCENT).apply { gravity = Gravity.TOP or Gravity.END; x = 16; y = 300 })
    }

    private fun startScan() {
        scanning = true; shots = 0; lastKey = ""; btn?.background = circle(RED)
        h.removeCallbacks(hideRunnable); h.removeCallbacks(tick); h.post(tick)
    }

    private fun stopScan(msg: String?) {
        scanning = false; busy = false; h.removeCallbacks(tick)
        taken.clear(); allyPicks.clear(); enemyPicks.clear(); unknownTaken = 0; lastKey = ""
        setHidden(false); btn?.background = circle(PURPLE)
        if (msg != null) showCard("⏸ $msg", "")
        h.postDelayed(hideRunnable, 6000)
    }
    private val hideRunnable = Runnable { hideCard() }

    private val tick = object : Runnable { override fun run() {
        if (!scanning) return
        if (shots >= MAX_SHOTS) { stopScan("Escáner en pausa ($MAX_SHOTS capturas). Tocá BD para reanudar"); return }
        if (busy && SystemClock.uptimeMillis() - busySince > BUSY_TIMEOUT) { busy = false; setHidden(false) }
        if (!busy) beginCapture()
        h.postDelayed(this, INTERVAL)
    } }

    private fun setHidden(hide: Boolean) { val v = if (hide) View.INVISIBLE else View.VISIBLE; btn?.visibility = v; card?.visibility = v }

    private fun beginCapture() {
        busy = true; busySince = SystemClock.uptimeMillis(); setHidden(true)
        h.postDelayed({ if (busy && scanning) grab() }, HIDE_DELAY)
    }

    private fun grab() {
        val dm = DisplayMetrics(); @Suppress("DEPRECATION") wm.defaultDisplay.getRealMetrics(dm)
        if (dm.widthPixels != sw || dm.heightPixels != sh) {
            sw = dm.widthPixels; sh = dm.heightPixels; reader?.close()
            reader = ImageReader.newInstance(sw, sh, PixelFormat.RGBA_8888, 2)
            vd?.resize(sw, sh, dm.densityDpi); vd?.surface = reader!!.surface
            setHidden(false); busy = false; return
        }
        val img = reader?.acquireLatestImage()
        if (img == null) { setHidden(false); busy = false; return }
        var full: Bitmap? = null; var bmp: Bitmap? = null
        try {
            val p = img.planes[0]
            full = Bitmap.createBitmap(p.rowStride / p.pixelStride, img.height, Bitmap.Config.ARGB_8888)
            full.copyPixelsFromBuffer(p.buffer)
            bmp = if (full.width != sw) Bitmap.createBitmap(full, 0, 0, sw, img.height) else full
            if (bmp !== full) { full.recycle(); full = null }
        } catch (e: Exception) {
            bmp?.recycle(); full?.recycle(); setHidden(false); busy = false
            debug("Error de captura: ${e.message}"); return
        } finally { img.close() }
        setHidden(false)
        shots++
        val b = bmp ?: run { busy = false; return }
        ocr.process(InputImage.fromBitmap(b, 0))
            .addOnSuccessListener { t -> try { analyze(t, b) } catch (e: Exception) { debug("Error: ${e.message}") } }
            .addOnFailureListener { debug("OCR falló: ${it.message}") }
            .addOnCompleteListener { busy = false; if (!b.isRecycled) b.recycle() }
    }

    private fun lev(a: String, b: String): Int {
        val d = IntArray(b.length + 1) { it }
        for (i in 1..a.length) { var p = d[0]; d[0] = i
            for (j in 1..b.length) { val t = d[j]; d[j] = minOf(d[j] + 1, d[j - 1] + 1, p + if (a[i - 1] == b[j - 1]) 0 else 1); p = t } }
        return d[b.length]
    }
    private fun bOf(k: String): B = brawlers[k] ?: B(k, k.replace('_', ' ').lowercase().replaceFirstChar { it.uppercase() }, null, emptyMap(), emptyMap(), Kit(emptyList(), emptyList(), null, null, null, null, null))
    private fun nameOf(k: String) = display[k] ?: bOf(k).name
    private fun f1(d: Double) = String.format(Locale.US, "%.1f", d)

    private fun wrFor(b: B, mapKey: String?, modeKey: String?): Pair<Double, String> =
        mapKey?.let { b.wrMaps[it] }?.let { it to "mapa" } ?: modeKey?.let { b.wrModes[it] }?.let { it to "modo" } ?: b.wrGlobal?.let { it to "global" } ?: (50.0 to "global")

    private fun chosenKit(b: B, m: MapInfo?): Pair<String?, String?> {
        val k = b.kit; val open = mapTypeOf(m) == "open"
        val gOrder = if (open) listOf(k.openGadget, k.closedGadget) else listOf(k.closedGadget, k.openGadget)
        val sOrder = if (open) listOf(k.openStar, k.closedStar) else listOf(k.closedStar, k.openStar)
        return gOrder.firstOrNull { n -> n != null && k.gadgets.any { it.first == n } } to
            sOrder.firstOrNull { n -> n != null && k.stars.any { it.first == n } }
    }

    private fun kitTags(b: B, m: MapInfo?): Set<String> {
        val k = b.kit; val (gn, sn) = chosenKit(b, m)
        val g = gn?.let { n -> k.gadgets.filter { it.first == n } }?.takeIf { it.isNotEmpty() } ?: k.gadgets
        val s = sn?.let { n -> k.stars.filter { it.first == n } }?.takeIf { it.isNotEmpty() } ?: k.stars
        return (g.flatMap { it.second } + s.flatMap { it.second } + (k.hyper?.second ?: emptySet())).toSet().ifEmpty { setOf("utility") }
    }

    private fun kitFit(tags: Set<String>, m: MapInfo?, enemyTags: Set<String>): Double {
        val reqs = mutableListOf<Set<String>>()
        if (m != null) {
            if (m.walls == "high") reqs.add(setOf("wall_break"))
            if (m.bushes == "high") reqs.add(setOf("bush_clear", "bush_control", "reveal"))
            if (m.openness == "high") reqs.add(setOf("poke", "range_extend"))
            if (m.objective == "ball" || m.objective == "safe" || m.objective == "zone") reqs.add(setOf("objective_damage", "dash", "speed_boost"))
            if (m.objective == "zone") reqs.add(setOf("heal", "shield", "sustain"))
        }
        if (enemyTags.any { it == "dash" || it == "jump" }) reqs.add(setOf("slow", "knockback", "stun"))
        if (reqs.isEmpty()) return 0.5
        return reqs.count { r -> r.any { it in tags } }.toDouble() / reqs.size
    }

    private fun analyze(t: Text, bmp: Bitmap) {
        if (!scanning) return
        val up = plain(t.text)
        val draft = DRAFT_SIGNS.any { up.contains(it) }
        if (!draft) {
            if (LOADING_SIGNS.any { up.contains(it) }) { stopScan("Partida en curso: escáner en pausa"); return }
            if (up.length < 15) debug(t.text)
            return
        }
        val mTurn = Regex("TURNO DE (.+?) DE (BLOQUEAR|ELEGIR|BAN|PICK)").find(up)
        val mine = up.contains("TE TOCA ELEGIR") || up.contains("TE TOCA BLOQUEAR")
        val action: String? = when {
            mTurn != null -> if (mTurn.groupValues[2] == "BLOQUEAR" || mTurn.groupValues[2] == "BAN") "ban" else "pick"
            up.contains("TE TOCA BLOQUEAR") -> "ban"
            up.contains("TE TOCA ELEGIR") -> "pick"
            up.contains("BLOQUEAR") -> "ban"
            up.contains("PRESELECCIONAR") || up.contains("ELEGIR") -> "pick"
            else -> null
        }
        if (mTurn != null && !mine && myName.isNotEmpty()) {
            val n = mTurn.groupValues[1]
            if (n != myName && !n.contains(myName) && lev(n, myName) > 2) { showCard("⏳ Turno de ${n.lowercase()}", "Esperando tu turno"); return }
        }
        if (action == null) return
        val mapEntry = maps.entries.filter { up.contains(plain(it.value.name)) }.maxByOrNull { it.value.name.length }
        val mapKey = mapEntry?.key; val mapInfo = mapEntry?.value
        var modeKey: String? = mapInfo?.mode?.takeIf { it.isNotEmpty() }?.let { key(it) }
        if (modeKey == null) modeKey = MODES.entries.filter { e -> e.value.any { up.contains(it) } }
            .maxByOrNull { e -> e.value.filter { up.contains(it) }.maxOf { it.length } }?.key
        val mapReq = mapInfo ?: modeKey?.let { modeDefaults[it] ?: FALLBACK[it] }
        detectTaken(t, bmp)
        detectRois(bmp)
        val noVision = icons.isEmpty() || unknownTaken > 0
        val ctx = listOfNotNull(modeKey?.let { "Modo ${it.replace('_', ' ')}" }, mapInfo?.name?.let { "Mapa $it" })
        val warn = if (noVision) "⚠ Sin visión de tomados" else null
        val rankLine = (listOf("Rango ${rankLabel()} • Escenario ${if (safe) "safe" else "balanced"}") + listOfNotNull(warn)).joinToString(" • ")
        val allies = allyPicks.toList(); val enemies = enemyPicks.toList()
        val enemyTags = enemies.flatMap { kitTags(bOf(it), mapReq) }.toSet()

        fun score(k: String): Double {
            val b = bOf(k)
            val wr = ((wrFor(b, mapKey, modeKey).first - 45) / 20).coerceIn(0.0, 1.5)
            val s = if (allies.isEmpty()) 0.5 else allies.map { a -> syn[k]?.get(a) ?: syn[a]?.get(k) ?: 0.5 }.average()
            val c = if (enemies.isEmpty()) 0.5 else enemies.map { e -> cnt[k]?.get(e) ?: 0.5 }.average()
            val role = roles[k]
            val allyRoles = allies.mapNotNull { roles[it] }
            val roleNeed = if (allies.isEmpty() || role == null) 0.5 else if (role !in allyRoles) 1.0 else 0.35
            val tr = minOf(trophies[k] ?: 0, 1000) / 1000.0
            val fit = kitFit(kitTags(b, mapReq), mapReq, enemyTags)
            return if (safe) 0.45 * wr + 0.15 * s + 0.05 * c + 0.08 * roleNeed + 0.20 * fit + 0.07 * tr
            else 0.32 * wr + 0.17 * s + 0.18 * c + 0.08 * roleNeed + 0.18 * fit + 0.07 * tr
        }

        val ranked = eligible.filter { it !in taken }.sortedByDescending { score(it) }
        val myBest = ranked.firstOrNull()
        val title: String; val sub: String
        if (action == "pick") {
            if (myBest == null) { showCard("⚠ Sin brawlers disponibles", (ctx + listOfNotNull(warn)).joinToString(" • ")); return }
            val b = bOf(myBest); val (wr, src) = wrFor(b, mapKey, modeKey)
            val parts = mutableListOf("WR $src ${f1(wr)}%")
            val (gn, sn) = chosenKit(b, mapReq)
            (gn ?: b.kit.gadgets.firstOrNull()?.first)?.let { parts.add("Gadget: $it") }
            (sn ?: b.kit.stars.firstOrNull()?.first)?.let { parts.add("Star: $it") }
            if (b.kit.hyper != null) parts.add("Hipercarga: sí")
            val alts = ranked.drop(1).take(3)
            val lines = mutableListOf((parts + ctx).joinToString(" • "))
            if (alts.isNotEmpty()) lines.add("Alternativas: " + alts.joinToString(", ") { nameOf(it) })
            lines.add(rankLine)
            title = "✅ ELIGE: ${nameOf(myBest)}"; sub = lines.joinToString("\n")
        } else {
            val pool = if (brawlers.isNotEmpty()) brawlers.keys.toList() else eligible.toList()
            val bc = pool.filter { it !in taken && it != myBest }
            if (bc.isEmpty()) { showCard("⚠ Sin candidatos a ban", (ctx + listOfNotNull(warn)).joinToString(" • ")); return }
            fun banScore(k: String) = 0.6 * ((wrFor(bOf(k), mapKey, modeKey).first - 45) / 20).coerceIn(0.0, 1.5) + 0.4 * (myBest?.let { cnt[k]?.get(it) } ?: 0.5)
            val pick = bc.maxByOrNull { banScore(it) }!!
            val (wr, src) = wrFor(bOf(pick), mapKey, modeKey)
            val parts = mutableListOf("WR $src ${f1(wr)}%")
            if (myBest != null && (cnt[pick]?.get(myBest) ?: 0.0) > 0.6) parts.add("Counter a tu mejor pick (${nameOf(myBest)})")
            title = "🚫 BANEA: ${nameOf(pick)}"; sub = listOf((parts + ctx).joinToString(" • "), rankLine).joinToString("\n")
        }
        val kk = title + sub
        if (kk == lastKey) return
        lastKey = kk; showCard(title, sub)
    }

    private fun debug(raw: String) = showCard("🔍 DEBUG: Leyó", raw.replace('\n', ' ').take(140).ifBlank { "(nada)" })

    private fun showCard(title: String, sub: String) {
        if (card == null) {
            cardTitle = TextView(this).apply { textSize = 22f; setTextColor(GOLD); setTypeface(null, Typeface.BOLD) }
            cardSub = TextView(this).apply { textSize = 13f; setTextColor(0xFFF1E9D6.toInt()) }
            card = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL; setPadding(44, 32, 44, 32)
                background = GradientDrawable().apply { cornerRadius = 48f; setColor(0xF2141109.toInt()); setStroke(5, GOLD) }
                addView(cardTitle); addView(cardSub)
            }
            wm.addView(card, LP((maxOf(sw, sh) * 0.34).toInt(), LP.WRAP_CONTENT, LP.TYPE_APPLICATION_OVERLAY,
                LP.FLAG_NOT_FOCUSABLE or LP.FLAG_NOT_TOUCHABLE or LP.FLAG_LAYOUT_IN_SCREEN, PixelFormat.TRANSLUCENT)
                .apply { gravity = Gravity.TOP or Gravity.END; x = 12; y = 12 })
            card!!.startAnimation(TranslateAnimation(0f, 0f, -500f, 0f).apply { duration = 350 })
        }
        cardTitle?.text = title; cardSub?.text = sub; cardSub?.visibility = if (sub.isBlank()) View.GONE else View.VISIBLE
        h.removeCallbacks(hideRunnable); h.postDelayed(hideRunnable, CARD_TTL)
    }

    private fun hideCard() {
        val c = card ?: return; card = null
        c.startAnimation(TranslateAnimation(0f, 0f, 0f, -500f).apply { duration = 250; fillAfter = true })
        h.postDelayed({ runCatching { wm.removeView(c) } }, 260)
    }

    override fun onDestroy() {
        scanning = false; busy = false; h.removeCallbacksAndMessages(null)
        if (::wm.isInitialized) runCatching { btn?.let { wm.removeView(it) }; card?.let { wm.removeView(it) } }
        btn = null; card = null
        runCatching { vd?.release() }; runCatching { reader?.close() }; runCatching { proj?.stop() }; runCatching { ocr?.close() }
        for (ic in icons.values) if (!ic.bmp.isRecycled) ic.bmp.recycle()
        icons.clear()
        super.onDestroy()
    }
}