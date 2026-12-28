package com.rimaturus.screenshare

/**
 * Decide se ingrandire: il telefono in orizzontale è più largo della TV (19,5:9 contro 16:9), quindi un video
 * 16:9 a schermo intero ha due bande nere ai lati. Se la parte che verrebbe tagliata è nera, si può tagliare.
 */
class AutoFill {
    private var streak = 0
    var fill = false
        private set

    /** [rgba]: miniatura [cols]x[rows] dello schermo; [srcAspect] e [dstAspect]: larghezza/altezza. */
    fun update(rgba: ByteArray, cols: Int, rows: Int, srcAspect: Float, dstAspect: Float): Boolean {
        val strip = ((1 - dstAspect / srcAspect) / 2 * cols).toInt()
        if (strip < 1) {
            streak = 0
            fill = false
            return false
        }
        var sidesBlack = true
        var centerLit = false
        for (y in 0 until rows) for (x in 0 until cols) {
            val i = (y * cols + x) * 4
            val level = maxOf(rgba[i].toInt() and 255, rgba[i + 1].toInt() and 255, rgba[i + 2].toInt() and 255)
            if (x < strip || x >= cols - strip) { if (level > 16) sidesBlack = false } else if (level > 48) centerLit = true
        }
        if (sidesBlack && !centerLit) return fill // scena tutta nera: non dice niente
        streak = if (sidesBlack == fill) 0 else streak + 1
        if (streak >= (if (fill) 2 else 3)) {
            fill = sidesBlack
            streak = 0
        }
        return fill
    }
}
