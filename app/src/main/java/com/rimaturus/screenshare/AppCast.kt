package com.rimaturus.screenshare

import android.content.Context
import android.graphics.Point
import android.media.MediaCodec
import android.media.MediaFormat
import android.view.MotionEvent
import io.github.muntashirakon.adb.AdbStream
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.IOException
import java.util.concurrent.Executors
import kotlin.concurrent.thread
import kotlin.math.abs
import kotlin.random.Random

/**
 * Uno schermo vero e proprio per la TV su cui gira qualsiasi app, separato da quello del telefono (che resta libero
 * o bloccato). Il lavoro lo fa scrcpy-server (Apache-2.0), avviato con i permessi di shell da [Adb]; qui se ne
 * decodifica il video verso [renderer], se ne converte l'audio e gli si mandano tocchi e comandi.
 */
class AppCast(private val context: Context, private val renderer: ScreenRenderer, private val onEnd: (String) -> Unit) {
    @Volatile private var running = true
    @Volatile private var size = Point(TV_WIDTH, TV_HEIGHT)
    private val streams = mutableListOf<AdbStream>()
    private val sender = Executors.newSingleThreadExecutor()
    private var control: DataOutputStream? = null

    /** Livello audio recente, per i test. */
    @Volatile var peak = 0
        private set

    /** Da un thread di lavoro, con [Adb] già collegato. */
    fun start() {
        val jar = File(context.getExternalFilesDir(null), "scrcpy-server")
        context.assets.open("scrcpy-server").use { from -> jar.outputStream().use(from::copyTo) }
        val id = "%08x".format(Random.nextInt(1, Int.MAX_VALUE))
        val target = "/data/local/tmp/screenshare-$id.jar"
        val options = listOf(
            "scid=$id", "log_level=info", "tunnel_forward=true", "send_device_meta=false", "clipboard_autosync=false",
            "new_display=${TV_WIDTH}x$TV_HEIGHT/240", "vd_system_decorations=false", "vd_destroy_content=false",
            "keep_active=true", "power_on=false", "display_ime_policy=fallback",
            "video_codec=h264", "video_bit_rate=24000000", "max_fps=60", "video_codec_options=i-frame-interval=2",
            "audio_codec=raw", "audio_source=playback",
        ).joinToString(" ")
        val server = open("shell:cp ${jar.path} $target && CLASSPATH=$target app_process / com.genymobile.scrcpy.Server $VERSION $options 2>&1")
        thread(name = "ScrcpyLog") {
            runCatching { server.openInputStream().bufferedReader().forEachLine { Cast.log("scrcpy: $it") } }
            end("Lo schermo per la TV si è chiuso.")
        }

        val video = connect("localabstract:scrcpy_$id")
        val audio = open("localabstract:scrcpy_$id")
        control = DataOutputStream(open("localabstract:scrcpy_$id").openOutputStream().buffered())
        thread(name = "ScrcpyVideo", priority = Thread.MAX_PRIORITY) { guarded { readVideo(video) } }
        thread(name = "ScrcpyAudio", priority = Thread.MAX_PRIORITY) {
            guarded { readAudio(DataInputStream(BufferedInputStream(audio.openInputStream(), 1 shl 16))) }
        }
    }

    private fun open(service: String): AdbStream = Adb.openStream(service).also { synchronized(streams) { streams += it } }

    /** Il server ci mette qualche istante ad aprire il canale; quando è pronto manda un byte. */
    private fun connect(service: String): DataInputStream {
        for (attempt in 1..100) {
            if (!running) break
            try {
                val input = DataInputStream(BufferedInputStream(open(service).openInputStream(), 1 shl 18))
                input.readFully(ByteArray(1))
                return input
            } catch (e: IOException) {
                Thread.sleep(100)
            }
        }
        throw IOException("lo schermo per la TV non parte")
    }

    private fun readVideo(input: DataInputStream) {
        val codecId = input.readInt()
        if (codecId != H264) throw IOException("video non disponibile ($codecId)")
        var decoder: Decoder? = null
        try {
            while (running) {
                val meta = input.readLong()
                val length = input.readInt()
                if (meta < 0) { // nuova dimensione, per esempio un'app che gira lo schermo in verticale
                    size = Point(meta.toInt(), length)
                    Cast.log("schermo TV: ${size.x}x${size.y}")
                    decoder?.close()
                    renderer.resize(size)
                    decoder = Decoder(size)
                    continue
                }
                val data = ByteArray(length)
                input.readFully(data)
                val config = meta and FLAG_CONFIG != 0L
                (decoder ?: Decoder(size).also { decoder = it }).feed(data, if (config) 0 else meta and PTS_MASK, config)
            }
        } finally {
            decoder?.close()
        }
    }

    /** Decodifica verso il renderer mantenendo l'istante di cattura, così audio e video restano allineati. */
    private inner class Decoder(size: Point) {
        private val codec = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
        @Volatile private var open = true
        private val drain: Thread

        init {
            val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, size.x, size.y)
            format.setInteger(MediaFormat.KEY_LOW_LATENCY, 1)
            codec.configure(format, renderer.input, null, 0)
            codec.start()
            drain = thread(name = "Decoder") {
                val info = MediaCodec.BufferInfo()
                try {
                    while (open) {
                        val index = codec.dequeueOutputBuffer(info, 50_000)
                        if (index >= 0) codec.releaseOutputBuffer(index, info.size > 0)
                    }
                } catch (e: IllegalStateException) {
                    if (open) end("Decodifica interrotta: $e")
                }
            }
        }

        fun feed(data: ByteArray, ptsUs: Long, config: Boolean) {
            var index = -1
            while (index < 0) {
                if (!running) return
                index = codec.dequeueInputBuffer(50_000)
            }
            codec.getInputBuffer(index)!!.put(data)
            codec.queueInputBuffer(index, 0, data.size, ptsUs, if (config) MediaCodec.BUFFER_FLAG_CODEC_CONFIG else 0)
        }

        fun close() {
            open = false
            drain.join(1000)
            runCatching { codec.stop() }
            codec.release()
        }
    }

    private fun readAudio(input: DataInputStream) {
        val codecId = input.readInt()
        if (codecId != RAW) return Cast.log("audio delle app non disponibile ($codecId)")
        val resampler = Resampler()
        while (running) {
            input.readLong()
            val data = ByteArray(input.readInt())
            input.readFully(data)
            var top = 0
            for (i in 1 until data.size step 32) top = maxOf(top, abs(data[i].toInt()) shl 8)
            peak = maxOf(top, peak * 9 / 10)
            Cast.session?.sendAudio(resampler.process(data, data.size))
        }
    }

    // --- comandi ---

    fun startApp(packageName: String, restart: Boolean = false) = send {
        val name = ((if (restart) "+" else "") + packageName).toByteArray()
        writeByte(16); writeByte(name.size); write(name)
    }

    fun back() = send {
        for (action in 0..1) { writeByte(4); writeByte(action) }
    }

    /** Tocco sull'anteprima larga [width] e alta [height], che mostra lo schermo della TV centrato. */
    fun touch(e: MotionEvent, width: Int, height: Int) {
        val s = size
        val scale = minOf(width / s.x.toFloat(), height / s.y.toFloat())
        val left = (width - s.x * scale) / 2
        val top = (height - s.y * scale) / 2
        val action = when (e.actionMasked) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_POINTER_DOWN -> 0
            MotionEvent.ACTION_UP, MotionEvent.ACTION_POINTER_UP, MotionEvent.ACTION_CANCEL -> 1
            MotionEvent.ACTION_MOVE -> 2
            else -> return
        }
        val pointers = if (action == 2 || e.actionMasked == MotionEvent.ACTION_CANCEL) 0 until e.pointerCount else e.actionIndex..e.actionIndex
        for (p in pointers) {
            val x = ((e.getX(p) - left) / scale).toInt().coerceIn(0, s.x - 1)
            val y = ((e.getY(p) - top) / scale).toInt().coerceIn(0, s.y - 1)
            val pointer = e.getPointerId(p).toLong()
            send {
                writeByte(2); writeByte(action); writeLong(pointer)
                writeInt(x); writeInt(y); writeShort(s.x); writeShort(s.y)
                writeShort(if (action == 1) 0 else 0xffff)
                writeInt(0); writeInt(0)
            }
        }
    }

    private fun send(write: DataOutputStream.() -> Unit) {
        val message = ByteArrayOutputStream().also { DataOutputStream(it).write() }.toByteArray()
        if (running) sender.execute { guarded { control?.run { write(message); flush() } } }
    }

    private fun guarded(block: () -> Unit) = try {
        block()
    } catch (e: Exception) {
        if (running) Cast.log("scrcpy: $e")
        end("Collegamento con lo schermo della TV interrotto.")
    }

    private fun end(reason: String) {
        if (running) { running = false; onEnd(reason) }
    }

    /** Chiudere i canali fa terminare il server, che elimina lo schermo virtuale e riporta l'app sul telefono. */
    fun close() {
        running = false
        sender.shutdown()
        synchronized(streams) { streams.forEach { runCatching { it.close() } } }
        Adb.shutDown()
    }

    private companion object {
        const val VERSION = "5.2"
        const val H264 = 0x68323634
        const val RAW = 0x00726177
        const val FLAG_CONFIG = 1L shl 62
        const val PTS_MASK = (1L shl 61) - 1
    }
}
