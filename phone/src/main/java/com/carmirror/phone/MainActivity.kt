package com.carmirror.phone

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import java.net.Inet4Address
import java.net.NetworkInterface

class MainActivity : Activity() {

    private lateinit var status: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val pad = (16 * resources.displayMetrics.density).toInt()
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad, pad, pad)
        }
        fun button(label: String, action: () -> Unit) =
            Button(this).apply { text = label; textSize = 18f; setOnClickListener { action() } }

        root.addView(TextView(this).apply { text = "نقل الشاشة إلى السيارة"; textSize = 26f })
        root.addView(TextView(this).apply {
            text = "1) شغّل نقطة الاتصال (Hotspot) في الهاتف ووصّل شاشة السيارة بها.\n" +
                "2) فعّل التحكم باللمس مرة واحدة.\n" +
                "3) اضغط «ابدأ البث» واختر «الشاشة كاملة» أو «تطبيق واحد».\n" +
                "4) افتح تطبيق «شاشة السيارة» على شاشة السيارة."
            textSize = 15f
            setPadding(0, pad, 0, pad)
        })
        root.addView(button("تفعيل التحكم باللمس") {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        })
        root.addView(button("ابدأ البث") { requestCapture() })
        root.addView(button("إيقاف البث") {
            stopService(Intent(this, MirrorService::class.java)); updateStatus()
        })
        status = TextView(this).apply { textSize = 16f; setPadding(0, pad, 0, 0) }
        root.addView(status)

        setContentView(ScrollView(this).apply { fitsSystemWindows = true; addView(root) })

        if (Build.VERSION.SDK_INT >= 33) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 2)
        }
    }

    override fun onResume() {
        super.onResume()
        updateStatus()
    }

    private fun updateStatus() {
        val touch = if (TouchService.instance != null) "مفعّل ✓" else "غير مفعّل ✗"
        val stream = if (MirrorService.running) "يعمل ✓" else "متوقف"
        status.text = "التحكم باللمس: $touch\nالبث: $stream\n" +
            "عنوان الهاتف: ${localIps()}\nالمنفذ: ${Protocol.PORT}"
    }

    private fun requestCapture() {
        val mpm = getSystemService(MediaProjectionManager::class.java)
        @Suppress("DEPRECATION")
        startActivityForResult(mpm.createScreenCaptureIntent(), REQ_CAPTURE)
    }

    @Deprecated("Activity API")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQ_CAPTURE && resultCode == RESULT_OK && data != null) {
            val intent = Intent(this, MirrorService::class.java)
                .putExtra(MirrorService.EXTRA_CODE, resultCode)
                .putExtra(MirrorService.EXTRA_DATA, data)
            startForegroundService(intent)
            status.postDelayed({ updateStatus() }, 800)
        }
    }

    private fun localIps(): String = try {
        NetworkInterface.getNetworkInterfaces().toList()
            .filter { it.isUp && !it.isLoopback }
            .flatMap { it.inetAddresses.toList() }
            .filterIsInstance<Inet4Address>()
            .joinToString("، ") { it.hostAddress ?: "" }
            .ifEmpty { "غير متصل بشبكة" }
    } catch (e: Exception) {
        "؟"
    }

    companion object {
        private const val REQ_CAPTURE = 1
    }
}
