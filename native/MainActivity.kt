package com.tuempresa.brawldraft_ai

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.content.ContextCompat
import io.flutter.embedding.android.FlutterActivity
import io.flutter.embedding.engine.FlutterEngine
import io.flutter.plugin.common.MethodChannel

/** Puente Flutter <-> servicio nativo. Canal "bd/native". */
class MainActivity : FlutterActivity() {
    private var pending: MethodChannel.Result? = null

    override fun configureFlutterEngine(engine: FlutterEngine) {
        super.configureFlutterEngine(engine)
        MethodChannel(engine.dartExecutor.binaryMessenger, "bd/native").setMethodCallHandler { call, res ->
            when (call.method) {
                "startOverlay" -> {
                    // 1) permiso "mostrar sobre otras apps"
                    if (!Settings.canDrawOverlays(this)) {
                        startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")))
                        res.error("NEED_OVERLAY", "Permití 'Mostrar sobre otras apps' y volvé a tocar el botón", null)
                        return@setMethodCallHandler
                    }
                    // 2) el JSON {pool, meta, trophies, voice, name} se guarda en memoria (mismo proceso)
                    OverlayService.payload = call.arguments as? String ?: "{}"
                    if (Build.VERSION.SDK_INT >= 33) requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 7)
                    // 3) permiso de captura de pantalla (MediaProjection)
                    pending = res
                    startActivityForResult(getSystemService(MediaProjectionManager::class.java).createScreenCaptureIntent(), 42)
                }
                "stopOverlay" -> { startService(Intent(this, OverlayService::class.java).setAction("STOP")); res.success(true) }
                else -> res.notImplemented()
            }
        }
    }

    @Deprecated("Flutter usa la API clásica")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != 42) return
        if (resultCode == Activity.RESULT_OK && data != null) {
            ContextCompat.startForegroundService(this, Intent(this, OverlayService::class.java).putExtra("code", resultCode).putExtra("data", data))
            pending?.success(true)
        } else pending?.error("DENIED", "Permiso de captura denegado", null)
        pending = null
    }
}
