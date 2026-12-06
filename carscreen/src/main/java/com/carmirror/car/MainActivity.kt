package com.carmirror.car

import android.annotation.SuppressLint
import android.app.Activity
import android.graphics.Color
import android.media.MediaCodec
import android.media.MediaFormat
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Bundle
import android.view.Gravity
import android.view.MotionEvent
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.ByteBuffer
import java.util.concurrent.Executors

/** تطبيق شاشة السيارة: يستقبل البث من الهاتف، يعرضه، ويعيد اللمسات للهاتف. */
class MainActivity : Activity(), SurfaceHolder.Callback {

    private lateinit var root: FrameLayout
    private lateinit var video: SurfaceView
    private lateinit var panel: LinearLayout
    private lateinit var ipInput: EditText
    private lateinit var status: TextView

    @Volatile private var active = false
    @Volatile private var socket: Socket? = null
    @Volatile private var out: DataOutputStream? = null
    private var worker: Thread? = null
    private val sender = Executors.newSingleThreadExecutor()

    private var decoder: MediaCodec? = null
    private var videoW = 0
    private var videoH = 0
    private var waitingKeyFrame = true

    // ---------------- الواجهة ----------------

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        val dp = resources.displayMetrics.density

        root = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }
        video = SurfaceView(this)
        video.holder.addCallback(this)
        root.addView(video, FrameLayout.LayoutParams(-1, -1, Gravity.CENTER))
        setupTouch()

        // أزرار النظام على الجانب
        val keys = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(0x66000000)
        }
        listOf("◀" to 1, "●" to 2, "▢" to 3).forEach { (label, code) ->
            keys.addView(Button(this).apply {
                text = label; textSize = 22f
                setOnClickListener { sendKey(code) }
            }, LinearLayout.LayoutParams((64 * dp).toInt(), (64 * dp).toInt()))
        }
        root.addView(keys, FrameLayout.LayoutParams(-2, -2, Gravity.END or Gravity.CENTER_VERTICAL))

        // لوحة الاتصال
        panel = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setBackgroundColor(0xCC202020.toInt())
            val p = (12 * dp).toInt(); setPadding(p, p, p, p)
            gravity = Gravity.CENTER_VERTICAL
        }
        ipInput = EditText(this).apply {
            setTextColor(Color.WHITE); textSize = 20f; hint = "عنوان الهاتف"
            setHintTextColor(Color.GRAY); minWidth = (200 * dp).toInt()
        }
        val connect = Button(this).apply {
            text = "اتصال"; textSize = 18f
            setOnClickListener {
                getPreferences(MODE_PRIVATE).edit().putString("ip", ipInput.text.toString().trim()).apply()
                restartConnection()
            }
        }
        status = TextView(this).apply {
            setTextColor(Color.WHITE); textSize = 18f
            setPadding((12 * dp).toInt(), 0, 0, 0)
        }
        panel.addView(ipInput); panel.addView(connect); panel.addView(status)
        root.addView(panel, FrameLayout.LayoutParams(-2, -2, Gravity.TOP or Gravity.CENTER_HORIZONTAL))

        setContentView(root)
        ipInput.setText(getPreferences(MODE_PRIVATE).getString("ip", null) ?: gatewayIp())
        root.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> fitVideo() }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) {
            @Suppress("DEPRECATION")
            window.decorView.systemUiVisibility = (View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                or View.SYSTEM_UI_FLAG_FULLSCREEN or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                or View.SYSTEM_UI_FLAG_LAYOUT_STABLE or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION)
        }
    }

    /** يكبّر الصورة لتملأ الشاشة مع الحفاظ على نسبة الأبعاد. */
    private fun fitVideo() {
        if (videoW == 0 || root.width == 0) return
        val scale = minOf(root.width.toFloat() / videoW, root.height.toFloat() / videoH)
        val w = (videoW * scale).toInt()
        val h = (videoH * scale).toInt()
        val lp = video.layoutParams as FrameLayout.LayoutParams
        if (lp.width != w || lp.height != h) {
            lp.width = w; lp.height = h
            video.layoutParams = lp
        }
    }

    private fun setStatus(text: String, connected: Boolean) = runOnUiThread {
        status.text = text
        panel.visibility = if (connected) View.GONE else View.VISIBLE
    }

    @Suppress("DEPRECATION")
    private fun gatewayIp(): String {
        // عند الاتصال بنقطة اتصال الهاتف، يكون الهاتف هو البوابة (Gateway)
        val wm = applicationContext.getSystemService(WIFI_SERVICE) as WifiManager
        val g = wm.dhcpInfo?.gateway ?: 0
        if (g == 0) return "192.168.43.1"
        return "${g and 0xff}.${g shr 8 and 0xff}.${g shr 16 and 0xff}.${g shr 24 and 0xff}"
    }

    // ---------------- اللمس ----------------

    @SuppressLint("ClickableViewAccessibility")
    private fun setupTouch() {
        var lastMove = 0L
        video.setOnTouchListener { v, e ->
            val action = when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> 0
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> 1
                MotionEvent.ACTION_MOVE -> {
                    if (e.eventTime - lastMove < 16) return@setOnTouchListener true
                    lastMove = e.eventTime; 2
                }
                else -> return@setOnTouchListener true
            }
            val x = e.x / v.width
            val y = e.y / v.height
            sender.execute {
                val o = out ?: return@execute
                try {
                    synchronized(o) {
                        o.writeByte(10); o.writeByte(action); o.writeFloat(x); o.writeFloat(y); o.flush()
                    }
                } catch (_: Exception) {}
            }
            true
        }
    }

    private fun sendKey(code: Int) = sender.execute {
        val o = out ?: return@execute
        try {
            synchronized(o) { o.writeByte(11); o.writeByte(code); o.flush() }
        } catch (_: Exception) {}
    }

    // ---------------- الاتصال وفك الفيديو ----------------

    override fun surfaceCreated(holder: SurfaceHolder) = restartConnection()
    override fun surfaceChanged(holder: SurfaceHolder, f: Int, w: Int, h: Int) {}
    override fun surfaceDestroyed(holder: SurfaceHolder) = stopConnection()

    override fun onDestroy() {
        stopConnection()
        sender.shutdown()
        super.onDestroy()
    }

    private fun restartConnection() {
        stopConnection()
        if (!video.holder.surface.isValid) return
        val ip = ipInput.text.toString().trim()
        active = true
        worker = Thread({ connectionLoop(ip) }, "car-receiver").apply { start() }
    }

    private fun stopConnection() {
        active = false
        runCatching { socket?.close() }
        worker?.join(1500)
        worker = null
    }

    private fun connectionLoop(ip: String) {
        while (active) {
            setStatus("جارٍ الاتصال بـ $ip …", false)
            try {
                val s = Socket().apply { tcpNoDelay = true; connect(InetSocketAddress(ip, 5000), 3000) }
                socket = s
                out = DataOutputStream(BufferedOutputStream(s.getOutputStream()))
                setStatus("متصل", true)
                val input = DataInputStream(BufferedInputStream(s.getInputStream(), 1 shl 16))
                var buf = ByteArray(256 * 1024)
                while (active) {
                    val type = input.readUnsignedByte()
                    val len = input.readInt()
                    if (len < 0 || len > 16 * 1024 * 1024) throw IllegalStateException("bad length")
                    if (len > buf.size) buf = ByteArray(len)
                    input.readFully(buf, 0, len)
                    when (type) {
                        1 -> {
                            val bb = ByteBuffer.wrap(buf, 0, 8)
                            configureDecoder(bb.int, bb.int)
                        }
                        2 -> queue(buf, 0, len, MediaCodec.BUFFER_FLAG_CODEC_CONFIG)
                        3 -> {
                            val key = buf[0].toInt() == 1
                            if (key) waitingKeyFrame = false
                            if (!waitingKeyFrame) {
                                queue(buf, 1, len - 1, if (key) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0)
                            }
                        }
                    }
                }
            } catch (e: Exception) {
                if (active) setStatus("انقطع الاتصال، إعادة المحاولة… (${e.javaClass.simpleName})", false)
            } finally {
                out = null
                runCatching { socket?.close() }
                releaseDecoder()
            }
            if (active) Thread.sleep(2000)
        }
    }

    private fun configureDecoder(w: Int, h: Int) {
        releaseDecoder()
        videoW = w; videoH = h
        runOnUiThread { fitVideo() }
        val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, w, h)
        if (Build.VERSION.SDK_INT >= 30) format.setInteger(MediaFormat.KEY_LOW_LATENCY, 1)
        val codec = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
        codec.configure(format, video.holder.surface, null, 0)
        codec.start()
        decoder = codec
        waitingKeyFrame = true
    }

    private fun queue(data: ByteArray, offset: Int, size: Int, flags: Int) {
        val codec = decoder ?: return
        var index = codec.dequeueInputBuffer(20_000)
        var tries = 0
        while (index < 0 && tries++ < 10) {
            drain(codec)
            index = codec.dequeueInputBuffer(20_000)
        }
        if (index < 0) return
        val input = codec.getInputBuffer(index) ?: return
        input.clear()
        input.put(data, offset, size)
        codec.queueInputBuffer(index, 0, size, System.nanoTime() / 1000, flags)
        drain(codec)
    }

    private val info = MediaCodec.BufferInfo()

    private fun drain(codec: MediaCodec) {
        while (true) {
            val i = codec.dequeueOutputBuffer(info, 0)
            if (i >= 0) codec.releaseOutputBuffer(i, true)
            else if (i == MediaCodec.INFO_TRY_AGAIN_LATER) return
        }
    }

    private fun releaseDecoder() {
        decoder?.let { runCatching { it.stop() }; runCatching { it.release() } }
        decoder = null
    }
}
