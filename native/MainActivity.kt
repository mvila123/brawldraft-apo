package com.tuempresa.brawldraft_ai

import android.app.Activity
import android.content.Intent
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import io.flutter.embedding.android.FlutterActivity
import io.flutter.embedding.engine.FlutterEngine
import io.flutter.plugin.common.MethodChannel

class MainActivity : FlutterActivity() {
    private var pending: MethodChannel.Result? = null
    private var cfg = "{}"

    override fun configureFlutterEngine(e: FlutterEngine) {
        super.configureFlutterEngine(e)
        MethodChannel(e.dartExecutor.binaryMessenger, "bd/native").setMethodCallHandler { call, res ->
            when (call.method) {
                "hasOverlay" -> res.success(Settings.canDrawOverlays(this))
                "askOverlay" -> {
                    startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")))
                    res.success(true)
                }
                "start" -> {
                    cfg = call.argument<String>("cfg") ?: "{}"
                    pending = res
                    val m = getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
                    startActivityForResult(m.createScreenCaptureIntent(), 77)
                }
                "stop" -> { stopService(Intent(this, OverlayService::class.java)); res.success(true) }
                else -> res.notImplemented()
            }
        }
    }

    @Suppress("DEPRECATION")
    override fun onActivityResult(rc: Int, code: Int, data: Intent?) {
        super.onActivityResult(rc, code, data)
        if (rc == 77) {
            if (code == Activity.RESULT_OK && data != null) {
                val i = Intent(this, OverlayService::class.java)
                    .putExtra("code", code).putExtra("data", data).putExtra("cfg", cfg)
                if (Build.VERSION.SDK_INT >= 26) startForegroundService(i) else startService(i)
                pending?.success(true)
            } else pending?.success(false)
            pending = null
        }
    }
}
