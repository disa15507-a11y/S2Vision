package com.venice.s2vision

import android.annotation.SuppressLint
import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.ContentValues
import android.content.Intent
import android.content.pm.ServiceInfo
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.Image
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.provider.MediaStore
import android.util.DisplayMetrics
import android.util.Log
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.CompoundButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.Switch
import android.widget.TextView

class OverlayService : Service() {

    companion object {
        const val EXTRA_RESULT_CODE = "rc"
        const val EXTRA_DATA = "data"
        private const val CH = "s2v"
        private const val NID = 0x52
        private const val TAG = "S2V"
        private const val SCALE = 4
    }

    private lateinit var wm: WindowManager
    private lateinit var prefs: android.content.SharedPreferences

    private var logo: LogoView? = null
    private var esp: EspView? = null
    private var menu: View? = null
    private var statusView: TextView? = null
    private var previewView: ImageView? = null

    private var imgW = 1
    private var imgH = 1

    private val main = Handler(Looper.getMainLooper())

    private var projection: MediaProjection? = null
    private var display: VirtualDisplay? = null
    private var reader: ImageReader? = null
    private var imgThread: HandlerThread? = null
    private var frameHandler: Handler? = null

    private var lastFrame = 0L
    private var lastPreview = 0L
    private var frames = 0L
    private var boxes: List<Pair<Vision.Box, Long>> = emptyList()

    @Volatile private var status: String = "start"

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        wm = getSystemService(WINDOW_SERVICE) as WindowManager
        prefs = getSharedPreferences("cfg", MODE_PRIVATE)
        setStatus("onCreate")

        val ok = runCatching { System.loadLibrary("opencv_java4") }.isSuccess ||
            runCatching { org.opencv.android.OpenCVLoader.initDebug() }.getOrDefault(false)
        setStatus("OpenCV=$ok")
        if (!ok) {
            stopSelf()
            return
        }

        addEsp()
        addLogo()
    }

    private fun setStatus(s: String) {
        status = s
        Log.d(TAG, s)
        main.post { statusView?.text = s }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent == null) {
            setStatus("intent=null")
            stopSelf()
            return START_NOT_STICKY
        }

        val rc = intent.getIntExtra(EXTRA_RESULT_CODE, Activity.RESULT_CANCELED)
        val data = if (Build.VERSION.SDK_INT >= 33) {
            intent.getParcelableExtra(EXTRA_DATA, Intent::class.java)
        } else {
            @Suppress("DEPRECATION") intent.getParcelableExtra(EXTRA_DATA)
        }
        setStatus("rc=$rc data=${data != null}")

        if (rc == Activity.RESULT_OK && data != null) {
            if (projection != null) stopCapture()
            foreground(true)
            startCapture(rc, data)
        } else {
            setStatus("bad extras rc=$rc data=${data != null}")
            stopSelf()
            return START_NOT_STICKY
        }
        return START_STICKY
    }

    private fun startCapture(rc: Int, data: Intent) {
        val mpm = getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        val p = runCatching { mpm.getMediaProjection(rc, data) }
            .onFailure { setStatus("getMP err: ${it.message}") }
            .getOrNull()
        if (p == null) {
            setStatus("projection=null")
            stopSelf()
            return
        }
        projection = p
        p.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() {
                setStatus("projection stopped")
                stopCapture()
            }
        }, main)
        buildDisplay(p)
    }

    @SuppressLint("WrongConstant")
    private fun buildDisplay(p: MediaProjection) {
        val m = DisplayMetrics()
        @Suppress("DEPRECATION")
        wm.defaultDisplay.getRealMetrics(m)
        imgW = (m.widthPixels / SCALE).coerceAtLeast(16)
        imgH = (m.heightPixels / SCALE).coerceAtLeast(16)

        if (imgThread == null) {
            imgThread = HandlerThread("s2v-frames").also { it.start() }
            frameHandler = Handler(imgThread!!.looper)
        }

        val r = ImageReader.newInstance(imgW, imgH, PixelFormat.RGBA_8888, 2)
        reader = r
        r.setOnImageAvailableListener({ onFrame(it) }, frameHandler)

        val vd = runCatching {
            p.createVirtualDisplay(
                "s2v", imgW, imgH, m.densityDpi,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                r.surface, null, frameHandler
            )
        }.onFailure {
            setStatus("vd err: ${it.message}")
        }.getOrNull()

        display = vd
        setStatus("vd=${vd != null} ${imgW}x${imgH} surf=${r.surface.isValid}")

        main.post { esp?.let { it.imgW = imgW; it.imgH = imgH; it.invalidate() } }
    }

    private fun rebuildSurface() {
        val d = display ?: return
        val m = DisplayMetrics()
        @Suppress("DEPRECATION")
        wm.defaultDisplay.getRealMetrics(m)
        val newW = (m.widthPixels / SCALE).coerceAtLeast(16)
        val newH = (m.heightPixels / SCALE).coerceAtLeast(16)

        runCatching {
            reader?.setOnImageAvailableListener(null, null)
            reader?.close()
            val r = ImageReader.newInstance(newW, newH, PixelFormat.RGBA_8888, 2)
            reader = r
            imgW = newW
            imgH = newH
            r.setOnImageAvailableListener({ onFrame(it) }, frameHandler)
            d.resize(newW, newH, m.densityDpi)
            d.surface = r.surface
        }.onFailure {
            setStatus("resize err: ${it.message}")
            return
        }

        setStatus("resize ${newW}x${newH}")
        main.post { esp?.let { it.imgW = imgW; it.imgH = imgH; it.invalidate() } }
    }

    private fun onFrame(r: ImageReader) {
        val img = runCatching { r.acquireLatestImage() }.getOrNull() ?: return
        try {
            val now = SystemClock.elapsedRealtime()
            if (now - lastFrame < prefs.getInt("interval", 33)) return
            lastFrame = now

            val bmp = toBitmap(img)
            frames++

            if (frames == 1L) {
                val copy = bmp.copy(Bitmap.Config.ARGB_8888, false)
                Thread {
                    runCatching { saveFrame(copy) }
                    copy.recycle()
                }.start()
            }

            if (now - lastPreview >= 120L || frames == 1L) {
                lastPreview = now
                val pw = 180
                val ph = (pw * bmp.height / bmp.width).coerceAtLeast(1)
                val preview = Bitmap.createScaledBitmap(bmp, pw, ph, true)
                main.post { previewView?.setImageBitmap(preview) }
            }

            var found: List<Vision.Box> = emptyList()
            try {
                found = Vision.detect(
                    bmp,
                    prefs.getInt("minArea", 20).toDouble(),
                    prefs.getInt("hMin", 0),
                    prefs.getInt("hMax", 180),
                    prefs.getInt("sMin", 120),
                    prefs.getInt("vMin", 90)
                )
            } catch (t: Throwable) {
                setStatus("detect err: ${t.javaClass.simpleName}: ${t.message}")
            } finally {
                bmp.recycle()
            }

            if (frames <= 3L || frames % 30L == 0L) {
                setStatus("f=$frames ${img.width}x${img.height} b=${found.size}")
            }

            boxes = found.map { it to now }
            main.post {
                esp?.boxes = found
                esp?.invalidate()
            }
        } catch (t: Throwable) {
            setStatus("frame err: ${t.javaClass.simpleName}: ${t.message}")
        } finally {
            img.close()
        }
    }

    private fun toBitmap(img: Image): Bitmap {
        val plane = img.planes[0]
        val rowStride = plane.rowStride
        val pixelStride = plane.pixelStride
        val w = img.width
        val h = img.height
        val padded = rowStride / pixelStride
        val buf = plane.buffer
        buf.rewind()
        val raw = Bitmap.createBitmap(padded, h, Bitmap.Config.ARGB_8888)
        raw.copyPixelsFromBuffer(buf)
        if (padded == w) return raw
        val out = Bitmap.createBitmap(raw, 0, 0, w, h)
        raw.recycle()
        return out
    }

    private fun saveFrame(bmp: Bitmap) {
        if (Build.VERSION.SDK_INT < 29) return
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, "frame.png")
            put(MediaStore.MediaColumns.MIME_TYPE, "image/png")
            put(MediaStore.MediaColumns.RELATIVE_PATH, "Download/S2Vision")
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val uri = contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
            ?: return
        contentResolver.openOutputStream(uri)?.use {
            bmp.compress(Bitmap.CompressFormat.PNG, 100, it)
        }
        values.clear()
        values.put(MediaStore.MediaColumns.IS_PENDING, 0)
        contentResolver.update(uri, values, null, null)
    }

    private fun teardownDisplay() {
        runCatching { reader?.setOnImageAvailableListener(null, null) }
        runCatching { reader?.close() }
        reader = null
        runCatching { display?.release() }
        display = null
    }

    private fun stopCapture() {
        teardownDisplay()
        runCatching { projection?.stop() }
        projection = null
        boxes = emptyList()
        main.post {
            esp?.boxes = emptyList()
            esp?.invalidate()
        }
    }

    private fun foreground(mediaProjection: Boolean) {
        if (Build.VERSION.SDK_INT >= 26) {
            val nm = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
            if (nm.getNotificationChannel(CH) == null) {
                nm.createNotificationChannel(
                    NotificationChannel(CH, "S2Vision", NotificationManager.IMPORTANCE_LOW)
                )
            }
        }

        val n = (if (Build.VERSION.SDK_INT >= 26)
            Notification.Builder(this, CH)
        else
            @Suppress("DEPRECATION") Notification.Builder(this))
            .setContentTitle("S2Vision")
            .setContentText("ESP активен")
            .setSmallIcon(android.R.drawable.ic_menu_view)
            .setOngoing(true)
            .build()

        if (Build.VERSION.SDK_INT >= 29 && mediaProjection) {
            runCatching {
                startForeground(NID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
            }.onFailure { setStatus("fg err: ${it.message}") }
        } else {
            startForeground(NID, n)
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun addEsp() {
        if (esp != null) return
        val v = EspView(this)
        v.imgW = imgW
        v.imgH = imgH
        v.thickness = prefs.getInt("thick", 3).toFloat()
        v.lines = prefs.getBoolean("lines", true)
        v.color = prefs.getInt("color", 0xFF38E0A0.toInt())

        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            overlayType(),
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        )
        lp.gravity = Gravity.TOP or Gravity.START
        runCatching { wm.addView(v, lp) }
        esp = v
    }

    private fun addLogo() {
        if (logo != null) return
        val lp = WindowManager.LayoutParams(
            140, 140,
            overlayType(),
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT
        )
        lp.gravity = Gravity.TOP or Gravity.START
        lp.x = prefs.getInt("logoX", 48)
        lp.y = prefs.getInt("logoY", 220)

        val v = LogoView(this, wm, lp) { toggleMenu() }
        runCatching { wm.addView(v, lp) }
        logo = v
    }

    private fun overlayType(): Int =
        if (Build.VERSION.SDK_INT >= 26) WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        else @Suppress("DEPRECATION") WindowManager.LayoutParams.TYPE_PHONE

    private fun toggleMenu() {
        val cur = menu
        if (cur != null) {
            runCatching { wm.removeView(cur) }
            menu = null
            statusView = null
            previewView = null
            return
        }
        val v = buildMenu()
        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            overlayType(),
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT
        )
        lp.gravity = Gravity.CENTER
        runCatching { wm.addView(v, lp) }
        menu = v
    }

    private fun buildMenu(): View {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(32, 24, 32, 24)
            background = GradientDrawable().apply {
                cornerRadius = 28f
                setColor(0xF2101014.toInt())
                setStroke(2, 0xFF38E0A0.toInt())
            }
        }

        box.addView(TextView(this).apply {
            text = "S2VISION"
            setTextColor(0xFF38E0A0.toInt())
            textSize = 16f
            setPadding(0, 0, 0, 14)
        })

        val st = TextView(this).apply {
            text = status
            setTextColor(0xFFBB8C4C.toInt())
            textSize = 11f
            setPadding(0, 0, 0, 10)
            maxLines = 3
        }
        statusView = st
        box.addView(st)

        val pv = ImageView(this).apply {
            layoutParams = LinearLayout.LayoutParams(180, 320)
            scaleType = ImageView.ScaleType.FIT_CENTER
        }
        previewView = pv
        box.addView(pv)

        box.addView(toggle("ESP", "espOn", true) { on ->
            esp?.visibility = if (on) View.VISIBLE else View.GONE
        })
        box.addView(toggle("Линии до центра", "lines", true) { on ->
            esp?.lines = on
            esp?.invalidate()
        })
        box.addView(slider("Толщина", "thick", 1, 10, 3) { v ->
            esp?.thickness = v.toFloat()
            esp?.invalidate()
        })
        box.addView(slider("Мин. площадь", "minArea", 5, 1000, 20) { })
        box.addView(slider("H min", "hMin", 0, 180, 0) { })
        box.addView(slider("H max", "hMax", 0, 180, 180) { })
        box.addView(slider("S min", "sMin", 0, 255, 120) { })
        box.addView(slider("V min", "vMin", 0, 255, 90) { })

        box.addView(TextView(this).apply {
            text = "Скрыть"
            setTextColor(0xFFBB8C4C.toInt())
            textSize = 13f
            setPadding(0, 18, 0, 0)
            setOnClickListener { toggleMenu() }
        })

        return box
    }

    private fun toggle(title: String, key: String, def: Boolean, onChanged: (Boolean) -> Unit): LinearLayout {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 8, 0, 8)
        }
        row.addView(TextView(this).apply {
            text = title
            setTextColor(0xFFFFFFFF.toInt())
            textSize = 13f
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        })
        row.addView(Switch(this).apply {
            isChecked = prefs.getBoolean(key, def)
            setOnCheckedChangeListener { _: CompoundButton, v: Boolean ->
                prefs.edit().putBoolean(key, v).apply()
                onChanged(v)
            }
        })
        return row
    }

    private fun slider(title: String, key: String, min: Int, max: Int, def: Int, onChanged: (Int) -> Unit): LinearLayout {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, 10, 0, 0)
        }
        val label = TextView(this).apply {
            text = "$title: ${prefs.getInt(key, def)}"
            setTextColor(0xFFBB8C4C.toInt())
            textSize = 12f
        }
        row.addView(label)
        row.addView(SeekBar(this).apply {
            this.max = max - min
            progress = (prefs.getInt(key, def) - min).coerceIn(0, this.max)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(s: SeekBar?, v: Int, fromUser: Boolean) {
                    val real = v + min
                    prefs.edit().putInt(key, real).apply()
                    label.text = "$title: $real"
                    onChanged(real)
                }
                override fun onStartTrackingTouch(s: SeekBar?) {}
                override fun onStopTrackingTouch(s: SeekBar?) {}
            })
        })
        return row
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        if (projection != null && display != null) {
            rebuildSurface()
        }
    }

    override fun onDestroy() {
        stopCapture()
        imgThread?.quitSafely()
        imgThread = null
        frameHandler = null
        esp?.let { runCatching { wm.removeView(it) } }
        logo?.let { runCatching { wm.removeView(it) } }
        menu?.let { runCatching { wm.removeView(it) } }
        esp = null
        logo = null
        menu = null
        statusView = null
        previewView = null
        super.onDestroy()
    }
}
