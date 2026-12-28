package com.rimaturus.screenshare

import android.media.MediaCodec
import android.media.MediaCodecInfo.CodecCapabilities
import android.media.MediaFormat
import android.os.Bundle
import android.view.Surface
import kotlin.concurrent.thread

const val TV_WIDTH = 1920
const val TV_HEIGHT = 1080
const val TV_FPS = 60

/** Encoder H.264 hardware: si disegna su [surface], ogni immagine codificata va alla TV. */
class VideoEncoder(private val send: (frame: ByteArray, keyframe: Boolean, ageUs: Long) -> Unit) {
    private val codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
    val surface: Surface
    @Volatile private var running = true
    private val worker: Thread

    init {
        codec.configure(
            MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, TV_WIDTH, TV_HEIGHT).apply {
                setInteger(MediaFormat.KEY_COLOR_FORMAT, CodecCapabilities.COLOR_FormatSurface)
                setInteger(MediaFormat.KEY_BIT_RATE, 16_000_000)
                setInteger(MediaFormat.KEY_FRAME_RATE, TV_FPS)
                setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 3)
                setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0)
                setInteger(MediaFormat.KEY_LATENCY, 1)
                setInteger(MediaFormat.KEY_PRIORITY, 0)
                setInteger(MediaFormat.KEY_PREPEND_HEADER_TO_SYNC_FRAMES, 1)
                // a schermo fermo ripete l'ultima immagine: la TV resta collegata e a fuoco
                setLong(MediaFormat.KEY_REPEAT_PREVIOUS_FRAME_AFTER, 200_000)
            },
            null, null, MediaCodec.CONFIGURE_FLAG_ENCODE,
        )
        surface = codec.createInputSurface()
        codec.start()
        worker = thread(name = "VideoEncoder") { drain() }
    }

    private fun drain() {
        val info = MediaCodec.BufferInfo()
        var headers = ByteArray(0)
        try {
            while (running) {
                val index = codec.dequeueOutputBuffer(info, 100_000)
                if (index < 0) continue
                var data = ByteArray(info.size)
                codec.getOutputBuffer(index)!!.apply { position(info.offset) }.get(data)
                codec.releaseOutputBuffer(index, false)
                if (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0) {
                    headers = data
                    continue
                }
                val key = info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME != 0
                // non tutti gli encoder rispettano PREPEND_HEADER (0x67/0x27 = SPS)
                if (key && data.size > 4 && !startsWithSps(data)) data = headers + data
                val age = System.nanoTime() / 1000 - info.presentationTimeUs
                send(data, key, age.coerceIn(0, 500_000))
            }
        } catch (e: IllegalStateException) {
            if (running) Cast.log("encoder fermo: $e")
        }
    }

    private fun startsWithSps(d: ByteArray): Boolean {
        val i = if (d[2].toInt() == 1) 3 else 4
        return d[i].toInt() and 0x1f == 7
    }

    fun requestKeyFrame() = set(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0)
    fun setBitrate(kbps: Int) = set(MediaCodec.PARAMETER_KEY_VIDEO_BITRATE, kbps * 1000)

    private fun set(key: String, value: Int) {
        if (running) runCatching { codec.setParameters(Bundle().apply { putInt(key, value) }) }
    }

    fun stop() {
        running = false
        worker.join(1000)
        runCatching { codec.stop() }
        codec.release()
        surface.release()
    }
}
