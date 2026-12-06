package com.carmirror.phone

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.util.DisplayMetrics
import android.util.Log
import android.view.Display
import android.view.Surface
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.net.ServerSocket
import java.net.Socket

/**
 * تلتقط الشاشة، تضغطها فيديو H.264، وتبثها لشاشة السيارة عبر الشبكة.
 * تستقبل لمسات السيارة وتمررها إلى TouchService.
 */
class MirrorService : Service() {

    private var projection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var encoder: MediaCodec? = null
    private var inputSurface: Surface? = null

    private lateinit var thread: HandlerThread
    private lateinit var handler: Handler   // كل عمليات الترميز والإرسال تتم هنا بالتسلسل

    private var server: ServerSocket? = null
    private var client: Socket? = null
    private var out: DataOutputStream? = null

    private var csd: ByteArray? = null
    private var width = 0
    private var height = 0
    private var contentW = 0   // حجم التطبيق الملتقط (عند اختيار تطبيق واحد)
    private var contentH = 0

    private val displayListener = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(id: Int) {}
        override fun onDisplayRemoved(id: Int) {}
        override fun onDisplayChanged(id: Int) {
            if (id == Display.DEFAULT_DISPLAY) handler.post { restartIfSizeChanged() }
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (running || intent == null) return START_NOT_STICKY
        startForeground(1, buildNotification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)

        val code = intent.getIntExtra(EXTRA_CODE, 0)
        @Suppress("DEPRECATION")
        val data: Intent = intent.getParcelableExtra(EXTRA_DATA) ?: run { stopSelf(); return START_NOT_STICKY }

        thread = HandlerThread("mirror").apply { start() }
        handler = Handler(thread.looper)

        val mpm = getSystemService(MediaProjectionManager::class.java)
        projection = mpm.getMediaProjection(code, data).apply {
            registerCallback(object : MediaProjection.Callback() {
                override fun onStop() { stopSelf() }
                override fun onCapturedContentResize(w: Int, h: Int) {
                    handler.post { contentW = w; contentH = h; restartIfSizeChanged() }
                }
            }, handler)
        }
        running = true
        getSystemService(DisplayManager::class.java).registerDisplayListener(displayListener, handler)
        handler.post { startEncoder() }
        Thread(::serverLoop, "mirror-server").start()
        return START_NOT_STICKY
    }

    // ---------------- الترميز ----------------

    private fun targetSize(): Pair<Int, Int> {
        var w: Int
        var h: Int
        if (contentW > 0 && contentH > 0) {
            w = contentW; h = contentH
        } else {
            val m = DisplayMetrics()
            @Suppress("DEPRECATION")
            getSystemService(DisplayManager::class.java).getDisplay(Display.DEFAULT_DISPLAY).getRealMetrics(m)
            w = m.widthPixels; h = m.heightPixels
        }
        val scale = minOf(1f, Protocol.MAX_SIDE.toFloat() / maxOf(w, h))
        w = ((w * scale).toInt() / 16) * 16
        h = ((h * scale).toInt() / 16) * 16
        return w to h
    }

    private fun restartIfSizeChanged() {
        if (!running) return
        val (w, h) = targetSize()
        if (w != width || h != height) startEncoder()
    }

    private fun startEncoder() {
        if (!running) return
        val (w, h) = targetSize()
        width = w; height = h

        virtualDisplay?.surface = null
        encoder?.let { runCatching { it.stop() }; runCatching { it.release() } }
        inputSurface?.release()
        csd = null

        val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, w, h).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
            setInteger(MediaFormat.KEY_BIT_RATE, Protocol.BITRATE)
            setInteger(MediaFormat.KEY_FRAME_RATE, Protocol.FPS)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 2)
            // يعيد إرسال آخر إطار إذا كانت الشاشة ثابتة حتى لا تتجمد الصورة في السيارة
            setLong(MediaFormat.KEY_REPEAT_PREVIOUS_FRAME_AFTER, 100_000)
        }
        val codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
        codec.setCallback(object : MediaCodec.Callback() {
            override fun onInputBufferAvailable(c: MediaCodec, index: Int) {}
            override fun onOutputFormatChanged(c: MediaCodec, f: MediaFormat) {}
            override fun onError(c: MediaCodec, e: MediaCodec.CodecException) {
                Log.e(TAG, "encoder error", e)
            }
            override fun onOutputBufferAvailable(c: MediaCodec, index: Int, info: MediaCodec.BufferInfo) {
                if (c !== encoder) return
                val buf = c.getOutputBuffer(index)
                if (buf != null && info.size > 0) {
                    val bytes = ByteArray(info.size)
                    buf.position(info.offset); buf.get(bytes)
                    if (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0) {
                        csd = bytes
                        send(Protocol.TYPE_CSD, bytes)
                    } else {
                        val key = info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME != 0
                        send(Protocol.TYPE_FRAME, bytes, if (key) 1 else 0)
                    }
                }
                runCatching { c.releaseOutputBuffer(index, false) }
            }
        }, handler)
        codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        val surface = codec.createInputSurface()
        codec.start()
        encoder = codec
        inputSurface = surface

        val dpi = resources.displayMetrics.densityDpi
        val vd = virtualDisplay
        if (vd == null) {
            virtualDisplay = projection?.createVirtualDisplay(
                "CarMirror", w, h, dpi,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, surface, null, handler
            )
        } else {
            vd.resize(w, h, dpi)
            vd.surface = surface
        }
        sendConfig()
    }

    private fun requestKeyFrame() {
        runCatching {
            encoder?.setParameters(Bundle().apply { putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0) })
        }
    }

    // ---------------- الشبكة ----------------

    private fun sendConfig() {
        val b = java.nio.ByteBuffer.allocate(8).putInt(width).putInt(height).array()
        send(Protocol.TYPE_CONFIG, b)
    }

    /** يُستدعى فقط من خيط handler. */
    private fun send(type: Int, payload: ByteArray, flag: Int = -1) {
        val o = out ?: return
        try {
            o.writeByte(type)
            o.writeInt(payload.size + if (flag >= 0) 1 else 0)
            if (flag >= 0) o.writeByte(flag)
            o.write(payload)
            o.flush()
        } catch (e: Exception) {
            Log.w(TAG, "client lost: ${e.message}")
            closeClient()
        }
    }

    private fun closeClient() {
        out = null
        runCatching { client?.close() }
        client = null
    }

    private fun serverLoop() {
        try {
            val ss = ServerSocket(Protocol.PORT).apply { reuseAddress = true }
            server = ss
            while (running) {
                val s = ss.accept().apply { tcpNoDelay = true }
                val o = DataOutputStream(BufferedOutputStream(s.getOutputStream(), 1 shl 16))
                handler.post {
                    closeClient()
                    client = s
                    out = o
                    sendConfig()
                    csd?.let { send(Protocol.TYPE_CSD, it) }
                    requestKeyFrame()
                }
                Thread({ readLoop(s) }, "mirror-input").start()
            }
        } catch (e: Exception) {
            if (running) Log.e(TAG, "server error", e)
        }
    }

    /** يقرأ أحداث اللمس والأزرار القادمة من السيارة. */
    private fun readLoop(s: Socket) {
        try {
            val input = DataInputStream(BufferedInputStream(s.getInputStream()))
            while (running && !s.isClosed) {
                when (input.readUnsignedByte()) {
                    Protocol.MSG_TOUCH -> {
                        val action = input.readUnsignedByte()
                        val x = input.readFloat()
                        val y = input.readFloat()
                        TouchService.instance?.onTouch(action, x, y)
                    }
                    Protocol.MSG_KEY -> TouchService.instance?.onKey(input.readUnsignedByte())
                    else -> return
                }
            }
        } catch (_: Exception) {
        }
    }

    // ---------------- الإنهاء ----------------

    override fun onDestroy() {
        running = false
        runCatching { server?.close() }
        if (::handler.isInitialized) {
            getSystemService(DisplayManager::class.java).unregisterDisplayListener(displayListener)
            handler.post {
                closeClient()
                virtualDisplay?.release()
                encoder?.let { runCatching { it.stop() }; runCatching { it.release() } }
                inputSurface?.release()
                projection?.stop()
                thread.quitSafely()
            }
        }
        super.onDestroy()
    }

    private fun buildNotification(): Notification {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel("mirror", "بث الشاشة", NotificationManager.IMPORTANCE_LOW)
        )
        return Notification.Builder(this, "mirror")
            .setContentTitle("يتم بث الشاشة إلى السيارة")
            .setSmallIcon(android.R.drawable.ic_menu_share)
            .setOngoing(true)
            .build()
    }

    companion object {
        private const val TAG = "CarMirror"
        const val EXTRA_CODE = "code"
        const val EXTRA_DATA = "data"
        @Volatile
        var running = false
    }
}
