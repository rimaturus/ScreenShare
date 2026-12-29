package com.rimaturus.screenshare

/** PCM stereo a 16 bit da 48 kHz (Android) a 44,1 kHz (AirPlay), con interpolazione cubica. */
class Resampler {
    private val left = FloatArray(4)
    private val right = FloatArray(4)
    private var position = 0.0 // tra i campioni 1 e 2

    fun process(pcm: ByteArray, size: Int): ByteArray {
        val out = ByteArray((size / 4 * 44_100L / 48_000 + 2).toInt() * 4)
        var o = 0
        for (i in 0 until size / 4) {
            for (channel in arrayOf(left, right)) for (k in 0..2) channel[k] = channel[k + 1]
            left[3] = sample(pcm, i * 4)
            right[3] = sample(pcm, i * 4 + 2)
            while (position < 1) {
                put(out, o, cubic(left, position.toFloat()))
                put(out, o + 2, cubic(right, position.toFloat()))
                o += 4
                position += 48_000.0 / 44_100
            }
            position -= 1
        }
        return out.copyOf(o)
    }

    private fun sample(b: ByteArray, i: Int) = ((b[i].toInt() and 255) or (b[i + 1].toInt() shl 8)).toFloat()

    private fun put(b: ByteArray, i: Int, value: Float) {
        val v = value.toInt().coerceIn(-32768, 32767)
        b[i] = v.toByte()
        b[i + 1] = (v shr 8).toByte()
    }

    private fun cubic(p: FloatArray, t: Float): Float {
        val a = -.5f * p[0] + 1.5f * p[1] - 1.5f * p[2] + .5f * p[3]
        val b = p[0] - 2.5f * p[1] + 2 * p[2] - .5f * p[3]
        val c = -.5f * p[0] + .5f * p[2]
        return ((a * t + b) * t + c) * t + p[1]
    }
}
