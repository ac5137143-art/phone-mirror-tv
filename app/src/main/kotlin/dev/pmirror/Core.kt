package dev.pmirror

import android.media.MediaCodec
import android.media.MediaFormat
import android.os.Build
import android.os.Process
import android.view.Surface
import java.io.InputStream
import java.io.OutputStream
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Нативное ядро (Rust): adb-клиент, push сервера, forward, запуск scrcpy-server. */
class Core {
    companion object {
        const val SERVER_VERSION = "5.1"
        const val PORT = 27183

        const val KEYCODE_HOME = 3
        const val KEYCODE_BACK = 4

        @JvmStatic
        private external fun startNative(
            jar: ByteArray, port: Int, scid: Int, maxSize: Int, maxFps: Int, bitRate: Int
        ): IntArray?

        @JvmStatic private external fun lastErrorNative(): String

        init {
            System.loadLibrary("pmirror_core")
        }

        fun start(jar: ByteArray, scid: Int, maxSize: Int, maxFps: Int, bitRate: Int): IntArray =
            startNative(jar, PORT, scid, maxSize, maxFps, bitRate)
                ?: error("adb: " + lastErrorNative())
    }
}

/**
 * Приведение adb-сервера в рабочее состояние.
 *
 * Грабля: после переподключения USB-кабеля или разветвителя adb-сервер на
 * этой приставке не подхватывает новое устройство сам (нет hotplug-резолвера),
 * хотя порт 5037 жив. Поэтому при «сервер жив, а устройств нет» его надо
 * передёрнуть: kill-server + start-server от root.
 */
object Adb {
    private const val TERMUX_ADB = "/data/data/com.termux/files/usr/bin/adb"

    fun ping(): Boolean = try {
        Socket("127.0.0.1", 5037).use { true }
    } catch (t: Throwable) {
        false
    }

    private fun runAdb(args: String, bin: String): String = try {
        val p = ProcessBuilder(
            "su", "0", "sh", "-c",
            "env TMPDIR=/data/local/tmp HOME=/data/local/tmp $bin $args"
        ).redirectErrorStream(true).start()
        val out = p.inputStream.bufferedReader().readText()
        p.waitFor()
        out
    } catch (t: Throwable) {
        ""
    }

    private fun classify(devicesOut: String): String = when {
        devicesOut.contains("\tdevice") -> "ok"
        devicesOut.contains("\tunauthorized") -> "unauthorized"
        devicesOut.contains("\toffline") -> "offline"
        else -> "none"
    }

    /** @return человекочитаемый статус; после вызова телефон, если он есть, виден adb. */
    fun ensureServer(): String {
        val firstTry = runAdb("devices", TERMUX_ADB)
        val state = classify(firstTry)
        if (ping() && state == "ok") return "adb видит телефон"
        if (ping() && state == "unauthorized") return "телефон не разрешил отладку (нажми «Разрешить»)"

        // порт живой, но устройство не видно → передёргиваем сервер
        if (ping()) {
            runAdb("kill-server", TERMUX_ADB)
            Thread.sleep(700)
        }
        for (bin in listOf(TERMUX_ADB, "adb")) {
            runAdb("start-server", bin)
            val out = runAdb("devices", bin)
            when (classify(out)) {
                "ok" -> return "adb перезапущен, телефон виден"
                "unauthorized" -> return "телефон не разрешил отладку (нажми «Разрешить»)"
                "offline" -> return "телефон в состоянии offline — передёрни кабель"
                else -> {
                    // ничего не нашли — пробуем следующий бинарник
                }
            }
        }
        return if (ping()) "adb жив, но телефона не видит" else "adb не поднялся"
    }

    fun runSu(cmd: String): String = try {
        val p = ProcessBuilder("su", "0", "sh", "-c", cmd).redirectErrorStream(true).start()
        val out = p.inputStream.bufferedReader().readText().trim()
        p.waitFor()
        out.ifEmpty { "ok" }
    } catch (t: Throwable) {
        "ошибка su: $t"
    }
}

/** Control-сообщения scrcpy — все многобайтные поля BIG-ENDIAN. */
class ControlWriter(private val out: OutputStream) {
    private val buf = ByteBuffer.allocate(64).order(ByteOrder.BIG_ENDIAN)

    private fun flush() {
        out.write(buf.array(), 0, buf.position())
        out.flush()
    }

    @Synchronized
    fun touch(
        action: Int, pointerId: Long, x: Int, y: Int, w: Int, h: Int,
        pressure: Int, actionButton: Int, buttons: Int
    ) {
        buf.clear()
        buf.put(2)
        buf.put(action.toByte())
        buf.putLong(pointerId)
        buf.putInt(x)
        buf.putInt(y)
        buf.putShort(w.toShort())
        buf.putShort(h.toShort())
        buf.putShort(pressure.toShort())
        buf.putInt(actionButton)
        buf.putInt(buttons)
        flush()
    }

    @Synchronized
    fun key(action: Int, keycode: Int, repeat: Int, metaState: Int) {
        buf.clear()
        buf.put(0)
        buf.put(action.toByte())
        buf.putInt(keycode)
        buf.putInt(repeat)
        buf.putInt(metaState)
        flush()
    }

    @Synchronized
    fun tapKey(keycode: Int) {
        key(0, keycode, 0, 0)
        key(1, keycode, 0, 0)
    }

    /** TEXT понимает только ASCII (Virtual.kcm телефона). */
    @Synchronized
    fun text(text: String) {
        val bytes = text.toByteArray(Charsets.UTF_8)
        val b = ByteBuffer.allocate(5 + bytes.size).order(ByteOrder.BIG_ENDIAN)
        b.put(1)
        b.putInt(bytes.size)
        b.put(bytes)
        out.write(b.array())
        out.flush()
    }

    /** Универсальный путь для кириллицы: кладём в буфер обмена телефона и сразу вставляем. */
    @Synchronized
    fun clipboard(text: String) {
        val bytes = text.toByteArray(Charsets.UTF_8)
        val b = ByteBuffer.allocate(14 + bytes.size).order(ByteOrder.BIG_ENDIAN)
        b.put(9)
        b.putLong(System.currentTimeMillis())
        b.put(1) // paste = true
        b.putInt(bytes.size)
        b.put(bytes)
        out.write(b.array())
        out.flush()
    }

    @Synchronized
    fun scroll(x: Int, y: Int, w: Int, h: Int, hscroll: Int, vscroll: Int, buttons: Int) {
        buf.clear()
        buf.put(3)
        buf.putInt(x)
        buf.putInt(y)
        buf.putShort(w.toShort())
        buf.putShort(h.toShort())
        buf.putShort(hscroll.toShort())
        buf.putShort(vscroll.toShort())
        buf.putInt(buttons)
        flush()
    }

    @Synchronized
    fun screenPower(mode: Int) {
        buf.clear()
        buf.put(10)
        buf.put(mode.toByte())
        flush()
    }
}

/** Приём видеопотока и подача в аппаратный H.264 декодер. */
class Player(private val input: InputStream, private val surface: Surface) {

    @Volatile private var running = true
    private var codec: MediaCodec? = null
    private var thread: Thread? = null
    private val info = MediaCodec.BufferInfo()
    private var frames = 0
    private var windowStart = 0L
    private var payload = ByteArray(0)

    var width = 0
        private set
    var height = 0
        private set
    var onInfo: ((String) -> Unit)? = null

    fun start() {
        windowStart = System.currentTimeMillis()
        thread = Thread({ loop() }, "pmirror-video").also {
            it.isDaemon = true
            it.start()
        }
    }

    fun stop() {
        running = false
        try {
            thread?.join(1500)
        } catch (t: Throwable) {
            // ignore
        }
        releaseCodec()
    }

    private fun releaseCodec() {
        val c = codec ?: return
        codec = null
        runCatching { c.stop() }
        runCatching { c.release() }
    }

    private fun read(buf: ByteArray, len: Int) {
        var off = 0
        while (off < len) {
            val n = input.read(buf, off, len - off)
            if (n < 0) throw java.io.EOFException("видеопоток закрыт")
            off += n
        }
    }

    private fun loop() {
        try {
            runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_DISPLAY) }
            val hdr = ByteArray(12)
            while (running) {
                read(hdr, 12)
                if ((hdr[0].toInt() and 0x80) != 0) {
                    val b = ByteBuffer.wrap(hdr).order(ByteOrder.BIG_ENDIAN)
                    val w = b.getInt(4)
                    val h = b.getInt(8)
                    if (w in 16..8192 && h in 16..8192) recreate(w, h)
                    continue
                }
                val b = ByteBuffer.wrap(hdr).order(ByteOrder.BIG_ENDIAN)
                val ptsFlags = b.getLong(0)
                val size = b.getInt(8)
                if (size <= 0 || size > (8 shl 20)) {
                    throw java.io.IOException("подозрительный размер пакета $size")
                }
                if (payload.size < size) payload = ByteArray(size)
                read(payload, size)
                val config = (ptsFlags and (1L shl 62)) != 0L
                val key = (ptsFlags and (1L shl 61)) != 0L
                feed(payload, size, ptsFlags and 0x1FFFFFFFFFFFFFFFL, config, key)
            }
        } catch (t: Throwable) {
            if (running) onInfo?.invoke("видео остановилось: $t")
        } finally {
            releaseCodec()
        }
    }

    private fun recreate(w: Int, h: Int) {
        releaseCodec()
        val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, w, h)
        format.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 1 shl 20)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            runCatching { format.setInteger(MediaFormat.KEY_PRIORITY, 0) }
            runCatching { format.setInteger(MediaFormat.KEY_OPERATING_RATE, 60) }
        }
        val c = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
        c.configure(format, surface, null, 0)
        c.start()
        codec = c
        width = w
        height = h
        frames = 0
        windowStart = System.currentTimeMillis()
        onInfo?.invoke("кадр " + w + "x" + h)
    }

    /** Пакеты НЕ дропаем: пропуск NAL ломает поток и даёт артефакты. */
    private fun feed(data: ByteArray, size: Int, pts: Long, config: Boolean, key: Boolean) {
        val c = codec ?: return
        var index = -1
        while (index < 0 && running) {
            if (codec !== c) return
            index = c.dequeueInputBuffer(10000)
        }
        if (index < 0) return
        val ib = c.getInputBuffer(index) ?: return
        if (ib.capacity() < size) return
        ib.clear()
        ib.put(data, 0, size)
        val flags = when {
            config -> MediaCodec.BUFFER_FLAG_CODEC_CONFIG
            key -> MediaCodec.BUFFER_FLAG_KEY_FRAME
            else -> 0
        }
        c.queueInputBuffer(index, 0, size, if (config) 0L else pts, flags)
        drain()
    }

    private fun drain() {
        val c = codec ?: return
        while (true) {
            val index = c.dequeueOutputBuffer(info, 0)
            if (index >= 0) {
                c.releaseOutputBuffer(index, true)
                frames++
                if (frames % 240 == 0) {
                    val ms = System.currentTimeMillis() - windowStart
                    val fps = if (ms > 0) frames * 1000L / ms else 0L
                    onInfo?.invoke("поток идёт: " + fps + " fps, " + width + "x" + height)
                }
            } else {
                break
            }
        }
    }
}
