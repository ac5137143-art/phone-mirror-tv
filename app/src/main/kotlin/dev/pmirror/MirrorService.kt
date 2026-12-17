package dev.pmirror

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.graphics.Color
import android.graphics.PixelFormat
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.util.Log
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.TextView
import java.io.FileInputStream
import java.io.FileOutputStream

class MirrorService : Service() {

    companion object {
        const val ACTION_STOP = "dev.pmirror.action.STOP"
        const val ACTION_RESTART = "dev.pmirror.action.RESTART"
        const val PREFS = "pmirror"
        const val K_MAX_SIZE = "maxSize"
        const val K_MAX_FPS = "maxFps"
        const val K_BITRATE = "bitRate"
        const val K_SCREEN_OFF = "screenOffAtStart"
        const val K_AUTOSTART = "autostart"
        const val K_WIN_X = "winX"
        const val K_WIN_Y = "winY"
        const val K_WIN_W = "winW"
        const val K_WIN_H = "winH"
        const val K_FULLSCREEN = "fullscreen"

        private const val CHANNEL = "pmirror"
        private const val NOTIFICATION_ID = 1
        private const val TAG = "pmirror"
    }

    private val main = Handler(Looper.getMainLooper())
    private lateinit var wm: WindowManager
    private lateinit var prefs: SharedPreferences
    private var overlay: LinearLayout? = null
    private var params: WindowManager.LayoutParams? = null
    private var surfaceView: SurfaceView? = null
    private var status: TextView? = null
    private var kbButton: TextView? = null
    private var control: ControlWriter? = null
    private var player: Player? = null
    private var videoStream: FileInputStream? = null
    private var videoPfd: ParcelFileDescriptor? = null
    private var ctrlPfd: ParcelFileDescriptor? = null
    private var screenOff = false
    private var fullscreen = false
    private var kbToPhone = false
    private var connecting = false
    private var baseX = 0
    private var baseY = 0
    private var touchX = 0f
    private var touchY = 0f

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        prefs = getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        foregroundNotice()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_RESTART -> {
                stopPipeline()
                overlay?.let { runCatching { wm.removeView(it) } }
                overlay = null
                fullscreen = false
                kbToPhone = false
            }
        }
        if (overlay == null) buildOverlay()
        return START_STICKY
    }

    override fun onDestroy() {
        stopPipeline()
        overlay?.let { runCatching { wm.removeView(it) } }
        overlay = null
        super.onDestroy()
    }

    private fun foregroundNotice() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL, "Phone Mirror", NotificationManager.IMPORTANCE_LOW)
            )
        }
        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, CHANNEL)
        } else {
            @Suppress("DEPRECATION") Notification.Builder(this)
        }
        val notification = builder
            .setContentTitle("Phone Mirror")
            .setContentText("зеркало экрана телефона")
            .setSmallIcon(android.R.drawable.ic_menu_view)
            .setOngoing(true)
            .build()
        startForeground(NOTIFICATION_ID, notification)
    }

    private fun glyphButton(glyph: String, action: () -> Unit): TextView =
        TextView(this).apply {
            text = glyph
            textSize = 16f
            setTextColor(Color.WHITE)
            setPadding(20, 6, 20, 6)
            isClickable = true
            setOnClickListener { action() }
        }

    private fun buildOverlay() {
        val dm = resources.displayMetrics
        @Suppress("DEPRECATION")
        val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O)
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        else
            WindowManager.LayoutParams.TYPE_PHONE

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(0xF0121212.toInt())
            setPadding(8, 8, 8, 8)
            isFocusable = true
            isFocusableInTouchMode = true
            setOnKeyListener { _, _, event -> onKey(event) }
        }

        val header = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        status = TextView(this).apply {
            text = "подключаюсь…"
            textSize = 12f
            setTextColor(Color.WHITE)
            setPadding(8, 6, 8, 6)
        }
        header.addView(status, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        kbButton = glyphButton("\u2328") { toggleKeyboard() }
        header.addView(kbButton)
        header.addView(glyphButton("\u26F6") { toggleFullscreen() })
        header.addView(glyphButton("\u23FB") { toggleScreenOff() })
        header.addView(glyphButton("\u2715") { stopSelf() })
        root.addView(
            header,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        )

        val sv = SurfaceView(this)
        surfaceView = sv
        root.addView(sv, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))
        sv.holder.addCallback(object : SurfaceHolder.Callback {
            override fun surfaceCreated(holder: SurfaceHolder) {
                startPipeline()
            }

            override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) = Unit

            override fun surfaceDestroyed(holder: SurfaceHolder) = Unit
        })
        sv.setOnTouchListener { _, event -> onVideoTouch(event) }

        val handle = TextView(this).apply {
            text = "\u25E2"
            textSize = 18f
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
        }
        val handleParams = LinearLayout.LayoutParams(56, 56)
        handleParams.gravity = Gravity.END
        root.addView(handle, handleParams)
        handle.setOnTouchListener { _, event -> onResizeTouch(event) }
        header.setOnTouchListener { _, event -> onDragTouch(event) }

        val savedW = prefs.getInt(K_WIN_W, (dm.widthPixels * 0.35f).toInt())
        val savedH = prefs.getInt(K_WIN_H, (dm.heightPixels * 0.75f).toInt())

        @Suppress("DEPRECATION")
        val p = WindowManager.LayoutParams(
            savedW,
            savedH,
            type,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = prefs.getInt(K_WIN_X, 40)
            y = prefs.getInt(K_WIN_Y, 40)
        }
        params = p
        wm.addView(root, p)
        overlay = root

        if (prefs.getBoolean(K_FULLSCREEN, false)) toggleFullscreen()
    }

    private fun saveGeometry() {
        val p = params ?: return
        prefs.edit()
            .putInt(K_WIN_X, p.x)
            .putInt(K_WIN_Y, p.y)
            .putInt(K_WIN_W, p.width)
            .putInt(K_WIN_H, p.height)
            .putBoolean(K_FULLSCREEN, fullscreen)
            .apply()
    }

    private fun onDragTouch(event: MotionEvent): Boolean {
        val p = params ?: return false
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                baseX = p.x
                baseY = p.y
                touchX = event.rawX
                touchY = event.rawY
            }
            MotionEvent.ACTION_MOVE -> {
                if (!fullscreen) {
                    p.x = baseX + (event.rawX - touchX).toInt()
                    p.y = baseY + (event.rawY - touchY).toInt()
                    updateLayout()
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> saveGeometry()
        }
        return true
    }

    private fun onResizeTouch(event: MotionEvent): Boolean {
        val p = params ?: return false
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                baseX = p.width
                baseY = p.height
                touchX = event.rawX
                touchY = event.rawY
            }
            MotionEvent.ACTION_MOVE -> {
                if (!fullscreen) {
                    p.width = (baseX + (event.rawX - touchX)).toInt().coerceAtLeast(200)
                    p.height = (baseY + (event.rawY - touchY)).toInt().coerceAtLeast(160)
                    updateLayout()
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> saveGeometry()
        }
        return true
    }

    private fun updateLayout() {
        val p = params ?: return
        val view = overlay ?: return
        runCatching { wm.updateViewLayout(view, p) }
    }

    private fun onVideoTouch(event: MotionEvent): Boolean {
        val c = control ?: return true
        val vw = surfaceView?.width ?: return true
        val vh = surfaceView?.height ?: return true
        if (vw <= 0 || vh <= 0) return true
        val tw = player?.width?.takeIf { it > 0 } ?: 720
        val th = player?.height?.takeIf { it > 0 } ?: 1600
        val x = (event.x / vw * tw).toInt().coerceIn(0, tw - 1)
        val y = (event.y / vh * th).toInt().coerceIn(0, th - 1)
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> c.touch(0, 0, x, y, tw, th, 0xFFFF, 1, 1)
            MotionEvent.ACTION_MOVE -> c.touch(2, 0, x, y, tw, th, 0xFFFF, 0, 1)
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> c.touch(1, 0, x, y, tw, th, 0, 0, 0)
        }
        return true
    }

    /** Одна кнопка: клавиатура/мышь уходят в телефон или возвращаются к приставке. */
    private fun toggleKeyboard() {
        val p = params ?: return
        kbToPhone = !kbToPhone
        p.flags = if (kbToPhone)
            p.flags and WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE.inv()
        else
            p.flags or WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
        updateLayout()
        val root = overlay
        if (kbToPhone) root?.requestFocus() else root?.clearFocus()
        kbButton?.text = if (kbToPhone) "\u2328\u2192" else "\u2328"
        log(if (kbToPhone) "клавиатура → телефон (Esc — назад к приставке)" else "клавиатура → приставка")
    }

    private fun onKey(event: KeyEvent): Boolean {
        if (!kbToPhone) return false
        val c = control ?: return false
        if (event.keyCode == KeyEvent.KEYCODE_ESCAPE) {
            if (event.action == KeyEvent.ACTION_UP) toggleKeyboard()
            return true
        }
        c.key(event.action, event.keyCode, event.repeatCount, event.metaState)
        return true
    }

    private fun toggleFullscreen() {
        val p = params ?: return
        if (!fullscreen) {
            p.width = WindowManager.LayoutParams.MATCH_PARENT
            p.height = WindowManager.LayoutParams.MATCH_PARENT
            p.x = 0
            p.y = 0
        } else {
            p.width = prefs.getInt(K_WIN_W, (resources.displayMetrics.widthPixels * 0.35f).toInt())
            p.height = prefs.getInt(K_WIN_H, (resources.displayMetrics.heightPixels * 0.75f).toInt())
            p.x = prefs.getInt(K_WIN_X, 40)
            p.y = prefs.getInt(K_WIN_Y, 40)
        }
        fullscreen = !fullscreen
        updateLayout()
        if (!fullscreen) saveGeometry()
    }

    private fun toggleScreenOff() {
        val c = control ?: return
        screenOff = !screenOff
        c.screenPower(if (screenOff) 0 else 2)
        log(if (screenOff) "экран телефона погашен" else "экран телефона включён")
    }

    private fun log(message: String) {
        Log.i(TAG, message)
        main.post {
            status?.text = message
        }
    }

    private fun startPipeline() {
        if (player != null || connecting) return
        connecting = true
        Thread {
            try {
                log(Adb.ensureServer())
                val jar = assets.open("scrcpy-server.jar").use { it.readBytes() }
                val scid = (System.currentTimeMillis() and 0x7FFFFFFF).toInt()
                val maxSize = prefs.getInt(K_MAX_SIZE, 1600)
                val maxFps = prefs.getInt(K_MAX_FPS, 60)
                val bitRate = prefs.getInt(K_BITRATE, 24000000)
                log("scrcpy-server $maxSize / $maxFps fps / " + (bitRate / 1000000) + " Мбит")
                val fds = Core.start(jar, scid, maxSize, maxFps, bitRate)
                val vp = ParcelFileDescriptor.adoptFd(fds[0])
                val cp = ParcelFileDescriptor.adoptFd(fds[1])
                videoPfd = vp
                ctrlPfd = cp
                val vin = FileInputStream(vp.fileDescriptor)
                videoStream = vin
                control = ControlWriter(FileOutputStream(cp.fileDescriptor))
                val surface = surfaceView?.holder?.surface
                if (surface == null) {
                    log("нет SurfaceView")
                } else {
                    val pl = Player(vin, surface)
                    pl.onInfo = { message -> log(message) }
                    player = pl
                    pl.start()
                    if (prefs.getBoolean(K_SCREEN_OFF, false)) {
                        control?.screenPower(0)
                        screenOff = true
                        log("экран телефона погашен")
                    }
                }
            } catch (t: Throwable) {
                log("ошибка: " + (t.message ?: t.toString()))
            } finally {
                connecting = false
            }
        }.start()
    }

    private fun stopPipeline() {
        player?.stop()
        player = null
        runCatching { videoStream?.close() }
        videoStream = null
        control = null
        runCatching { videoPfd?.close() }
        runCatching { ctrlPfd?.close() }
        videoPfd = null
        ctrlPfd = null
    }
}
