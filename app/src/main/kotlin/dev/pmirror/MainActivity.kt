package dev.pmirror

import android.app.Activity
import android.content.Intent
import android.content.SharedPreferences
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.widget.Button
import android.widget.CheckBox
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView

class MainActivity : Activity() {

    private lateinit var status: TextView
    private lateinit var prefs: SharedPreferences

    private data class Preset(val maxSize: Int, val maxFps: Int, val bitRate: Int, val label: String)

    private val presets = listOf(
        Preset(1600, 60, 24_000_000, "Родное 720x1600 · 60 fps · 24 Мбит"),
        Preset(1080, 60, 16_000_000, "1080 · 60 fps · 16 Мбит"),
        Preset(720, 30, 8_000_000, "720 · 30 fps · 8 Мбит (экономия)")
    )

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        prefs = getSharedPreferences(MirrorService.PREFS, MODE_PRIVATE)

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 32, 48, 32)
        }
        status = TextView(this).apply {
            textSize = 15f
            text = "телефон по USB + «Отладка по USB» → «Показать окно»"
        }
        root.addView(status)

        root.addView(button("Показать окно") { startMirror(false) })
        root.addView(button("Перезапустить с новыми настройками") { startMirror(true) })
        root.addView(button("Остановить окно") {
            startService(Intent(this, MirrorService::class.java).setAction(MirrorService.ACTION_STOP))
            status.text = "остановлено"
        })
        root.addView(button("Выдать «поверх других» через root") {
            Thread {
                val out = Adb.runSu("appops set $packageName SYSTEM_ALERT_WINDOW allow")
                ui { status.text = "appops: $out" }
            }.start()
        })

        root.addView(header("Качество"))
        presets.forEach { preset ->
            root.addView(button(preset.label) {
                prefs.edit()
                    .putInt(MirrorService.K_MAX_SIZE, preset.maxSize)
                    .putInt(MirrorService.K_MAX_FPS, preset.maxFps)
                    .putInt(MirrorService.K_BITRATE, preset.bitRate)
                    .apply()
                status.text = "выбрано: " + preset.label
                startMirror(true)
            })
        }

        root.addView(header("Поведение"))
        root.addView(CheckBox(this).apply {
            text = "гасить экран телефона при старте"
            isChecked = prefs.getBoolean(MirrorService.K_SCREEN_OFF, false)
            setOnCheckedChangeListener { _, value ->
                prefs.edit().putBoolean(MirrorService.K_SCREEN_OFF, value).apply()
            }
        })
        root.addView(CheckBox(this).apply {
            text = "автозапуск при включении приставки"
            isChecked = prefs.getBoolean(MirrorService.K_AUTOSTART, true)
            setOnCheckedChangeListener { _, value ->
                prefs.edit().putBoolean(MirrorService.K_AUTOSTART, value).apply()
            }
        })

        setContentView(ScrollView(this).apply { addView(root) })
    }

    private fun header(text: String): TextView = TextView(this).apply {
        this.text = text
        textSize = 13f
        setPadding(0, 24, 0, 4)
    }

    private fun button(label: String, action: () -> Unit): Button =
        Button(this).apply {
            text = label
            setOnClickListener { action() }
        }

    private fun ui(block: () -> Unit) = runOnUiThread(block)

    private fun overlayAllowed(): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.M || Settings.canDrawOverlays(this)

    private fun startMirror(restart: Boolean) {
        if (!overlayAllowed()) {
            status.text = "выдаю разрешение через root…"
            Thread {
                Adb.runSu("appops set $packageName SYSTEM_ALERT_WINDOW allow")
                val ok = overlayAllowed()
                ui {
                    if (ok) {
                        startMirror(restart)
                    } else {
                        status.text = "нужно разрешение «Поверх других приложений»"
                        runCatching {
                            startActivity(
                                Intent(
                                    Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                                    Uri.parse("package:$packageName")
                                )
                            )
                        }
                    }
                }
            }.start()
            return
        }
        val intent = Intent(this, MirrorService::class.java)
        if (restart) intent.action = MirrorService.ACTION_RESTART
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) startForegroundService(intent) else startService(intent)
        status.text = if (restart) "перезапускаю окно" else "окно запущено"
    }
}
