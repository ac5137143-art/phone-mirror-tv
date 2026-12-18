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
import android.text.TextUtils
import android.util.Log
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import java.io.FileInputStream
import java.io.FileOutputStream
import kotlin.math.roundToInt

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
        const val K_LAYOUT_RU = "layoutRu"

        private const val CHANNEL = "pmirror"
        private const val NOTIFICATION_ID = 1
        private const val TAG = "pmirror"
        private const val HEADER_TIMEOUT_MS = 6000L
        private const val MENU_SIZE = 44
        private const val RETRY_MS = 4000L
    }

    private val main = Handler(Looper.getMainLooper())
    private lateinit var wm: WindowManager
    private lateinit var prefs: SharedPreferences
    private var overlay: FrameLayout? = null
    private var header: LinearLayout? = null
    private var menuButton: TextView? = null
    private var params: WindowManager.LayoutParams? = null
    private var surfaceView: SurfaceView? = null
    private var status: TextView? = null
    private var kbButton: TextView? = null
    private var layoutButton: TextView? = null
    private var control: ControlWriter? = null
    private var player: Player? = null
    private var videoStream: FileInputStream? = null
    private var videoPfd: ParcelFileDescriptor? = null
    private var ctrlPfd: ParcelFileDescriptor? = null
    private var screenOff = false
    private var fullscreen = false
    private var kbToPhone = false
    private var ruLayout = false
    private var connecting = false
    private var retryScheduled = false
    private var baseX = 0
    private var baseY = 0
    private var touchX = 0f
    private var touchY = 0f

    private val hideHeader = Runnable { setHeaderVisible(false) }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        prefs = getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        // Всегда ENG на старте: в РУС буквы идут вставкой и игры не работают
        ruLayout = false
        prefs.edit().putBoolean(K_LAYOUT_RU, false).apply()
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
        main.removeCallbacks(hideHeader)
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

    private fun chip(text: String, action: () -> Unit): TextView =
        TextView(this).apply {
            this.text = text
            textSize = 13f
            setTextColor(Color.WHITE)
            setPadding(10, 4, 10, 4)
            isClickable = true
            isFocusable = false
            isFocusableInTouchMode = false
            setOnClickListener { action() }
        }

    private fun buildOverlay() {
        val dm = resources.displayMetrics
        @Suppress("DEPRECATION")
        val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O)
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        else
            WindowManager.LayoutParams.TYPE_PHONE

        val root = FrameLayout(this).apply {
            setBackgroundColor(0xF0000000.toInt())
            isFocusable = true
            isFocusableInTouchMode = true
            setOnKeyListener { _, _, event -> onKey(event) }
        }

        val sv = SurfaceView(this)
        surfaceView = sv
        sv.isFocusable = false
        root.addView(sv, FrameLayout.LayoutParams(MATCH, MATCH))
        sv.holder.addCallback(object : SurfaceHolder.Callback {
            override fun surfaceCreated(holder: SurfaceHolder) {
                startPipeline()
            }

            override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) = Unit

            override fun surfaceDestroyed(holder: SurfaceHolder) = Unit
        })
        sv.setOnTouchListener { _, event -> onVideoTouch(event) }
        sv.setOnGenericMotionListener { _, event -> onGenericMotion(event) }

        val handle = TextView(this).apply {
            text = "\u25E2"
            textSize = 16f
            setTextColor(Color.WHITE)
            setBackgroundColor(0x88101010.toInt())
            gravity = Gravity.CENTER
            isFocusable = false
            isFocusableInTouchMode = false
        }
        val handleParams = FrameLayout.LayoutParams(52, 52, Gravity.BOTTOM or Gravity.END)
        handleParams.setMargins(0, 0, 4, 4)
        root.addView(handle, handleParams)
        handle.setOnTouchListener { _, event -> onResizeTouch(event) }

        val menu = TextView(this).apply {
            text = "\u2261"
            textSize = 22f
            setTextColor(Color.WHITE)
            setBackgroundColor(0xCC202020.toInt())
            gravity = Gravity.CENTER
            isClickable = true
            isFocusable = false
            isFocusableInTouchMode = false
            setOnClickListener { setHeaderVisible(header?.visibility != View.VISIBLE) }
        }
        val menuParams = FrameLayout.LayoutParams(MENU_SIZE, MENU_SIZE, Gravity.TOP or Gravity.END)
        menuParams.setMargins(0, 2, 2, 0)
        root.addView(menu, menuParams)
        menuButton = menu

        val hdr = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setBackgroundColor(0xCC101010.toInt())
            setPadding(2, 2, 2, 2)
            isFocusable = false
        }
        status = TextView(this).apply {
            text = "подключаюсь…"
            textSize = 11f
            setTextColor(Color.WHITE)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setPadding(6, 2, 6, 2)
            isFocusable = false
        }
        hdr.addView(status, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        kbButton = chip("\u2328") { toggleKeyboard() }
        hdr.addView(kbButton)
        layoutButton = chip(if (ruLayout) "РУС" else "ENG") { toggleLayout() }
        hdr.addView(layoutButton)
        hdr.addView(chip("\u26F6") { toggleFullscreen() })
        hdr.addView(chip("\u23FB") { toggleScreenOff() })
        hdr.addView(chip("\u2715") { stopSelf() })
        hdr.setOnTouchListener { _, event -> onDragTouch(event) }
        val hdrParams = FrameLayout.LayoutParams(MATCH, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.TOP)
        hdrParams.setMargins(0, 0, MENU_SIZE + 4, 0)
        root.addView(hdr, hdrParams)
        header = hdr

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

        if (prefs.getBoolean(K_FULLSCREEN, false)) toggleFullscreen() else setHeaderVisible(true)
    }

    private fun setHeaderVisible(visible: Boolean) {
        header?.visibility = if (visible) View.VISIBLE else View.GONE
        main.removeCallbacks(hideHeader)
        if (visible) main.postDelayed(hideHeader, HEADER_TIMEOUT_MS)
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
        setHeaderVisible(true)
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
        setHeaderVisible(true)
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                baseX = p.width
                baseY = p.height
                touchX = event.rawX
                touchY = event.rawY
            }
            MotionEvent.ACTION_MOVE -> {
                if (!fullscreen) {
                    p.width = (baseX + (event.rawX - touchX)).toInt().coerceAtLeast(220)
                    p.height = (baseY + (event.rawY - touchY)).toInt().coerceAtLeast(180)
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

    private fun videoSize(): IntArray {
        val tw = player?.width?.takeIf { it > 0 } ?: 720
        val th = player?.height?.takeIf { it > 0 } ?: 1600
        return intArrayOf(tw, th)
    }

    private fun toDevice(event: MotionEvent, tw: Int, th: Int): IntArray {
        val vw = surfaceView?.width ?: 0
        val vh = surfaceView?.height ?: 0
        if (vw <= 0 || vh <= 0) return intArrayOf(0, 0)
        val x = (event.x / vw * tw).toInt().coerceIn(0, tw - 1)
        val y = (event.y / vh * th).toInt().coerceIn(0, th - 1)
        return intArrayOf(x, y)
    }

    private fun onVideoTouch(event: MotionEvent): Boolean {
        val c = control ?: return true
        val size = videoSize()
        val pos = toDevice(event, size[0], size[1])
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                if (event.buttonState and MotionEvent.BUTTON_SECONDARY != 0) {
                    c.tapKey(Core.KEYCODE_BACK)
                    return true
                }
                if (event.buttonState and MotionEvent.BUTTON_TERTIARY != 0) {
                    c.tapKey(Core.KEYCODE_HOME)
                    return true
                }
                if (screenOff) {
                    c.screenPower(2)
                    screenOff = false
                    log("экран телефона включён")
                    return true
                }
                c.touch(0, 0, pos[0], pos[1], size[0], size[1], 0xFFFF, 1, 1)
            }
            MotionEvent.ACTION_MOVE -> c.touch(2, 0, pos[0], pos[1], size[0], size[1], 0xFFFF, 0, 1)
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL ->
                c.touch(1, 0, pos[0], pos[1], size[0], size[1], 0, 0, 0)
        }
        return true
    }

    private fun onGenericMotion(event: MotionEvent): Boolean {
        val c = control ?: return false
        if (event.actionMasked != MotionEvent.ACTION_SCROLL) return false
        val v = event.getAxisValue(MotionEvent.AXIS_VSCROLL)
        val h = event.getAxisValue(MotionEvent.AXIS_HSCROLL)
        if (v == 0f && h == 0f) return false
        val size = videoSize()
        val pos = toDevice(event, size[0], size[1])
        c.scroll(pos[0], pos[1], size[0], size[1], -h.roundToInt(), -v.roundToInt(), 0)
        return true
    }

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
        log(if (kbToPhone) "клавиатура → телефон (F11 меню, Esc назад)" else "клавиатура → приставка")
        setHeaderVisible(true)
    }

    private fun toggleLayout() {
        ruLayout = !ruLayout
        prefs.edit().putBoolean(K_LAYOUT_RU, ruLayout).apply()
        layoutButton?.text = if (ruLayout) "РУС" else "ENG"
        log(
            if (ruLayout) "РУС: буквы вставляются через буфер — для игр верни ENG"
            else "ENG: все клавиши идут кодами (игры работают)"
        )
        setHeaderVisible(true)
    }

    private fun onKey(event: KeyEvent): Boolean {
        if (event.keyCode == KeyEvent.KEYCODE_F11) {
            if (event.action == KeyEvent.ACTION_UP) setHeaderVisible(header?.visibility != View.VISIBLE)
            return true
        }
        if (!kbToPhone) return false
        val c = control ?: return false
        if (event.keyCode == KeyEvent.KEYCODE_ESCAPE) {
            if (event.action == KeyEvent.ACTION_UP) toggleKeyboard()
            return true
        }

        val uni = event.getUnicodeChar(event.metaState)
        val ch: Char? = if (uni >= 32) Typing.translate(uni.toChar(), ruLayout) else null
        val viaClipboard = ch != null && Typing.needsClipboard(ch)

        if (event.action == KeyEvent.ACTION_DOWN) {
            if (viaClipboard) {
                c.clipboard(ch.toString())
            } else {
                c.key(0, event.keyCode, event.repeatCount, event.metaState)
                Log.i(TAG, "key ${event.keyCode} → телефон")
            }
        } else if (!viaClipboard) {
            c.key(1, event.keyCode, event.repeatCount, event.metaState)
        }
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
        setHeaderVisible(true)
    }

    private fun toggleScreenOff() {
        val c = control ?: return
        screenOff = !screenOff
        c.screenPower(if (screenOff) 0 else 2)
        log(if (screenOff) "экран телефона погашен (тап по видео включит)" else "экран телефона включён")
        setHeaderVisible(true)
    }

    private fun log(message: String) {
        Log.i(TAG, message)
        main.post { status?.text = message }
    }

    /** Автопереподключение: телефон выдернули/заблокировали — сами вернёмся, когда он появится. */
    private fun scheduleRetry() {
        if (retryScheduled) return
        retryScheduled = true
        main.postDelayed({
            retryScheduled = false
            if (overlay != null && player == null && !connecting) {
                startPipeline()
            }
        }, RETRY_MS)
    }

    private fun startPipeline() {
        if (player != null || connecting) return
        connecting = true
        Thread {
            try {
                Adb.ensureServer()
                val jar = assets.open("scrcpy-server.jar").use { it.readBytes() }
                val scid = (System.currentTimeMillis() and 0x7FFFFFFF).toInt()
                val maxSize = prefs.getInt(K_MAX_SIZE, 1600)
                val maxFps = prefs.getInt(K_MAX_FPS, 60)
                val bitRate = prefs.getInt(K_BITRATE, 24000000)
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
                    pl.onInfo = { message ->
                        log(message)
                        if (message.startsWith("видео остановилось")) {
                            main.post {
                                stopPipeline()
                                scheduleRetry()
                            }
                        }
                    }
                    player = pl
                    pl.start()
                    log("scrcpy $maxSize · $maxFps fps · " + (bitRate / 1000000) + " Мбит")
                    if (prefs.getBoolean(K_SCREEN_OFF, false)) {
                        control?.screenPower(0)
                        screenOff = true
                        log("экран телефона погашен")
                    }
                }
            } catch (t: Throwable) {
                log(if (player != null) "ошибка: " + t.message else "телефон не подключён — жду")
                scheduleRetry()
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

    private val MATCH = FrameLayout.LayoutParams.MATCH_PARENT
}
