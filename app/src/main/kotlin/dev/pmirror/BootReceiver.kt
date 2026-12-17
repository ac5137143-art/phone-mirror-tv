package dev.pmirror

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build

/** Автозапуск зеркала после включения приставки. */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val prefs = context.getSharedPreferences(MirrorService.PREFS, Context.MODE_PRIVATE)
        if (!prefs.getBoolean(MirrorService.K_AUTOSTART, true)) return
        val service = Intent(context, MirrorService::class.java)
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(service)
            } else {
                context.startService(service)
            }
        } catch (t: Throwable) {
            // фон запустить не всегда разрешают — тогда поднимет Termux-скрипт
        }
    }
}
