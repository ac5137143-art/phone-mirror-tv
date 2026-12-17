package dev.pmirror

import android.media.MediaCodec
import android.media.MediaFormat
import android.os.Build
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

        @JvmStatic
        private external fun startNative(
            jar: ByteArray, port: Int, scid: Int, maxSize: Int, maxFps: Int, bitRate: Int
        ): IntArray?

        @JvmStatic private external fun lastErrorNative(): String

        init {
            System.loadLibrary("pmirror_core")
        }

        /** @return intArrayOf(videoFd, controlFd) */
        fun start(jar: ByteArray, scid: Int, maxSize: Int, maxFps: Int, bitRate: Int): IntArray =
            startNative(jar, PORT, scid, maxSize, maxFps, bitRate)
                ?: error("adb: " + lastErrorNative())
    }
}

/** Подъём adb-сервера от root и мелкие shell-нужности. */
object Adb {
    private const val TERMUX_ADB = "/data/data/com.termux/files/usr/bin/adb"

    fun ping(): Boolean = try {
        Socket("127.0.0.1", 5037).use { true }
    } catch (t: Throwable) {
        false
    }

    /**
     * Обычный uid не имеет доступа к /dev/bus/usb, поэтому adb-сервер обязан быть
     * root'овым. TMPDIR обязателен: без него adb падает на /tmp/adb.0.log.
     */
    fun ensureServer(): String {
        if (ping()) return "adb уже слушает 5037"
        for (bin in listOf(TERMUX_ADB, "adb")) {
            try {
                ProcessBuilder(
                    "su", "0", "sh", "-c",
                    "env TMPDIR=/data/local/tmp HOME=/data/local/tmp $bin start-server"
                ).start().waitFor()
            } catch (t: Throwable) {
                // пробуем следующий вариант
            }
            if (ping()) return "adb поднят от root ($bin)"
        }
        return "adb не поднялся"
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

/** Control-сообщения протокола scrcpy (сервер 5.x). */
class ControlWriter(private val out: OutputStream) {
    private val buf = ByteBuffer.allocate(64).order(ByteOrder.LITTLE_ENDIAN)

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
    fun text(text: String) {
        val bytes = text.toByteArray(Charsets.UTF_8)
        val b = ByteBuffer.allocate(5 + bytes.size).order(ByteOrder.LITTLE_ENDIAN)
        b.put(1)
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

/**
 * Приём видеопотока и подача его в аппаратный H.264 декодер.
 * Rust уже съел 1 байт, 64 байта имени и "h264"; здесь — только пакеты.
 */
class Player(private val input: InputStream, private val surface: Surface) {

    @Volatile private var running = true
    private var codec: MediaCodec? = null
    private var thread: Thread? = null
    private val info = MediaCodec.BufferInfo()
    private var frames = 0
    private var windowStart = 0L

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
        try {
            c.stop()
        } catch (t: Throwable) {
            // ignore
        }
        try {
            c.release()
        } catch (t: Throwable) {
            // ignore
        }
    }

    private fun readFully(b: ByteArray) {
        var off = 0
        while (off < b.size) {
            val n = input.read(b, off, b.size - off)
            if (n < 0) throw java.io.EOFException("видеопоток закрыт")
            off += n
        }
    }

    private fun loop() {
        try {
            val hdr = ByteArray(12)
            while (running) {
                readFully(hdr)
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
                val config = (ptsFlags and (1L shl 62)) != 0L
                val key = (ptsFlags and (1L shl 61)) != 0L
                val pts = ptsFlags and 0x1FFFFFFFFFFFFFFFL
                val payload = ByteArray(size)
                readFully(payload)
                feed(payload, pts, config, key)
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
            // realtime-приоритет и частота — снижают задержку на слабых SoC
            try {
                format.setInteger(MediaFormat.KEY_PRIORITY, 0)
            } catch (t: Throwable) {
                // необязательный ключ
            }
            try {
                format.setInteger(MediaFormat.KEY_OPERATING_RATE, 60)
            } catch (t: Throwable) {
                // необязательный ключ
            }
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

    private fun feed(data: ByteArray, pts: Long, config: Boolean, key: Boolean) {
        val c = codec ?: return
        var index = -1
        var tries = 0
        while (index < 0 && tries < 400) {
            index = c.dequeueInputBuffer(2000)
            tries++
        }
        if (index >= 0) {
            val ib = c.getInputBuffer(index) ?: return
            ib.clear()
            ib.put(data) // payload уже содержит Annex-B start code
            val flags = when {
                config -> MediaCodec.BUFFER_FLAG_CODEC_CONFIG
                key -> MediaCodec.BUFFER_FLAG_KEY_FRAME
                else -> 0
            }
            c.queueInputBuffer(index, 0, ib.position(), if (config) 0L else pts, flags)
        }
        drain()
    }

    private fun drain() {
        val c = codec ?: return
        while (true) {
            val index = c.dequeueOutputBuffer(info, 0)
            if (index >= 0) {
                // рендерим сразу, без задержки на буферизацию
                c.releaseOutputBuffer(index, true)
                frames++
                if (frames % 120 == 0) {
                    val ms = System.currentTimeMillis() - windowStart
                    val fps = if (ms > 0) frames * 1000L / ms else 0L
                    onInfo?.invoke(
                        "поток идёт: " + fps + " fps, " + width + "x" + height
                    )
                }
            } else {
                break
            }
        }
    }
}
