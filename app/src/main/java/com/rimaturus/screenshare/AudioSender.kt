package com.rimaturus.screenshare

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.projection.MediaProjection
import android.os.Process
import androidx.core.content.edit
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.concurrent.thread
import kotlin.math.abs

/** Cattura l'audio riprodotto dal telefono (o solo dalla nostra app) e lo manda alla TV; il telefono resta muto. */
@SuppressLint("MissingPermission") // RECORD_AUDIO è verificato da CastService
class AudioSender(context: Context, projection: MediaProjection, onlyThisApp: Boolean, private val send: (ByteArray) -> Unit) {
    private val manager = context.getSystemService(AudioManager::class.java)
    private val prefs = context.getSharedPreferences("audio", Context.MODE_PRIVATE)
    @Volatile private var running = true

    /** Livello massimo degli ultimi secondi (0-32767), per il registro e i test. */
    @Volatile var peak = 0
        private set

    private val record: AudioRecord = AudioRecord.Builder()
        .setAudioPlaybackCaptureConfig(
            AudioPlaybackCaptureConfiguration.Builder(projection).apply {
                if (onlyThisApp) addMatchingUid(Process.myUid())
                else {
                    addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                    addMatchingUsage(AudioAttributes.USAGE_GAME)
                    addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
                }
            }.build(),
        )
        .setAudioFormat(
            AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_16BIT).setSampleRate(44_100)
                .setChannelMask(AudioFormat.CHANNEL_IN_STEREO).build(),
        )
        .build()

    private val worker: Thread

    init {
        restoreVolume(context) // se l'app era stata chiusa di colpo
        prefs.edit(commit = true) { putInt("volume", manager.getStreamVolume(AudioManager.STREAM_MUSIC)) }
        manager.setStreamVolume(AudioManager.STREAM_MUSIC, 0, 0) // la cattura avviene prima del volume
        record.startRecording()
        worker = thread(name = "AudioSender", priority = Thread.MAX_PRIORITY) { loop() }
    }

    private fun loop() {
        val chunk = ByteArray(352 * 4) // un pacchetto AirPlay
        val samples = ByteBuffer.wrap(chunk).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
        var top = 0
        var count = 0
        while (running) {
            val n = record.read(chunk, 0, chunk.size)
            if (n <= 0) break
            for (i in 0 until n / 2) top = maxOf(top, abs(samples[i].toInt()))
            if (++count % 375 == 0) { // ogni 3 secondi
                if ((peak == 0) != (top == 0)) Cast.log(if (top == 0) "audio: silenzio" else "audio: suono presente")
                peak = top
                top = 0
            }
            send(if (n == chunk.size) chunk else chunk.copyOf(n))
        }
    }

    fun stop(context: Context) {
        running = false
        runCatching { record.stop() }
        worker.join(1000)
        record.release()
        restoreVolume(context)
    }

    companion object {
        fun restoreVolume(context: Context) {
            val prefs = context.getSharedPreferences("audio", Context.MODE_PRIVATE)
            val volume = prefs.getInt("volume", -1)
            if (volume < 0) return
            val manager = context.getSystemService(AudioManager::class.java)
            manager.setStreamVolume(AudioManager.STREAM_MUSIC, volume, 0)
            prefs.edit { remove("volume") }
        }
    }
}
