package dev.pmirror

import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView

class MainActivity : Activity() {

    private lateinit var status: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 48, 48, 48)
        }
        status = TextView(this).apply {
            textSize = 15f
            text = "1) телефон по USB + «Отладка по USB»\n2) «Показать окно»"
        }
        root.addView(status)
        root.addView(button("Показать окно") { show() })
        root.addView(button("Выдать «поверх других» через root") {
            Thread {
                val out = Adb.runSu("appops set $packageName SYSTEM_ALERT_WINDOW allow")
                ui { status.text = "appops: $out" }
            }.start()
        })
        root.addView(button("Поднять adb-сервер (root)") {
            Thread {
                val message = Adb.ensureServer()
                ui { status.text = message }
            }.start()
        })
        root.addView(button("Остановить окно") {
            startService(Intent(this, MirrorService::class.java).setAction(MirrorService.ACTION_STOP))
        })
        setContentView(root)
    }

    private fun button(label: String, action: () -> Unit): Button =
        Button(this).apply {
            text = label
            setOnClickListener { action() }
        }

    private fun ui(block: () -> Unit) = runOnUiThread(block)

    private fun show() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && !Settings.canDrawOverlays(this)) {
            status.text = "Выдаю разрешение поверх других через root…"
            Thread {
                Adb.runSu("appops set $packageName SYSTEM_ALERT_WINDOW allow")
                val allowed = Build.VERSION.SDK_INT < Build.VERSION_CODES.M || Settings.canDrawOverlays(this)
                ui {
                    if (allowed) {
                        startMirror()
                    } else {
                        status.text = "Разрешение не выдалось — включи вручную"
                        try {
                            startActivity(
                                Intent(
                                    Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                                    Uri.parse("package:$packageName")
                                )
                            )
                        } catch (t: Throwable) {
                            status.text = "на этой прошивке нет такой настройки"
                        }
                    }
                }
            }.start()
        } else {
            startMirror()
        }
    }

    private fun startMirror() {
        val intent = Intent(this, MirrorService::class.java)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) startForegroundService(intent) else startService(intent)
        status.text = "окно запущено"
    }
}
