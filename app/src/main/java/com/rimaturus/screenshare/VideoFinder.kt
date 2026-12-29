package com.rimaturus.screenshare

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Trova un video orizzontale dentro lo schermo verticale guardando solo i pixel: una zona che si muove, larga
 * (quasi) quanto lo schermo, con proporzioni da video e bordi netti sopra e sotto. Una volta trovato resta agganciato
 * (anche in pausa o con i commenti che scorrono) finché la pagina attorno non cambia.
 * I casi difficili sono descritti in VideoFinderTest.
 */
class VideoFinder(private val cols: Int, private val rows: Int, private val srcAspect: Float) {
    /** Righe [top, bottom) e colonne [left, right) della miniatura. */
    data class Region(val top: Int, val bottom: Int, val left: Int, val right: Int)

    private class Candidate(val region: Region, val edge: Float)

    private var luma = IntArray(cols * rows)
    private var previous: IntArray? = null
    private val changedAt = IntArray(cols * rows) { NEVER }
    private val edges = FloatArray(rows + 1) // nettezza media dei bordi orizzontali
    private val edgesNow = FloatArray(rows + 1)
    private var tick = 0
    private var last: Region? = null
    private var stable = 0
    private var lockedEdge = 0f
    private var snapshot = IntArray(0)
    private var misses = 0

    var region: Region? = null
        private set

    /** Da chiamare circa 4 volte al secondo con la miniatura RGBA. */
    fun update(rgba: ByteArray): Region? {
        val current = luma
        for (i in current.indices) {
            val p = i * 4
            current[i] = ((rgba[p].toInt() and 255) * 77 + (rgba[p + 1].toInt() and 255) * 150 + (rgba[p + 2].toInt() and 255) * 29) shr 8
        }
        tick++
        measureEdges(current)
        val before = previous
        if (before != null) for (i in current.indices) if (abs(current[i] - before[i]) > 10) changedAt[i] = tick

        if (region != null) checkStillThere(current) else {
            val found = find(current)
            stable = if (found != null && last?.let { near(it, found.region) } == true) stable + 1 else 0
            last = found?.region
            if (found != null && stable >= 3) {
                region = found.region
                lockedEdge = found.edge
                snapshot = current.copyOf()
                misses = 0
            }
        }
        luma = before ?: IntArray(cols * rows)
        previous = current
        return region
    }

    private fun measureEdges(l: IntArray) {
        val from = cols / 10
        val to = cols - from
        for (y in 1 until rows) {
            var n = 0
            for (x in from until to) if (abs(l[y * cols + x] - l[(y - 1) * cols + x]) > 10) n++
            edgesNow[y] = n / (to - from).toFloat()
            edges[y] = .7f * edges[y] + .3f * edgesNow[y]
        }
    }

    private fun live(i: Int) = tick - changedAt[i] < 16 // si è mosso negli ultimi 4 secondi

    private fun find(l: IntArray): Candidate? {
        val rowLive = FloatArray(rows) { y -> (0 until cols).count { live(y * cols + it) } / cols.toFloat() }

        // la fascia che si muove di più, ignorando piccole interruzioni
        var top = -1
        var bottom = -1
        var best = 0f
        var start = -1
        var end = -1
        var sum = 0f
        for (y in 0..rows) {
            val moving = y < rows && rowLive[y] > .05f
            if (start >= 0 && (y == rows || moving && y - end > rows * .08f)) {
                if (sum > best) { best = sum; top = start; bottom = end + 1 }
                start = -1
            }
            if (moving) {
                if (start < 0) { start = y; sum = 0f }
                end = y
                sum += rowLive[y]
            }
        }
        val moved = bottom - top
        if (top < 0 || moved < rows * .05f) return null

        // riquadro con margini uguali ai lati, oppure largo quanto lo schermo
        fun sideEdge(x: Int) = (top until bottom).count { abs(l[it * cols + x] - l[it * cols + x - 1]) > 10 } / moved.toFloat()
        val leftEdge = (1..cols / 4).maxBy(::sideEdge)
        val rightEdge = (cols - cols / 4 until cols).reversed().maxBy(::sideEdge)
        fun still(xs: IntRange) = xs.sumOf { x -> (top until bottom).count { live(it * cols + x) } } < .02f * moved * xs.count()
        val boxed = sideEdge(leftEdge) > .6f && sideEdge(rightEdge) > .6f && abs(leftEdge - (cols - rightEdge)) <= 3 &&
            still(0 until leftEdge) && still(rightEdge until cols)
        val left = if (boxed) leftEdge else 0
        val right = if (boxed) rightEdge else cols
        val width = (right - left) / cols.toFloat() * srcAspect

        val slack = rows / 100 + 1
        // un bordo vero attraversa tutto lo schermo; una riga di testo lascia liberi i margini
        fun reachesSides(vararg ys: Int): Boolean {
            val xs = (left until left + 4) + (right - 4 until right)
            return ys.sumOf { y -> xs.count { abs(l[y * cols + it] - l[(y - 1) * cols + it]) > 10 } } >= .7f * ys.size * xs.size
        }
        var found: Candidate? = null
        var bestScore = 0f
        for (ratio in RATIOS) {
            val height = (width / ratio * rows).roundToInt()
            if (moved < height * .3f) continue
            for (t in max(1, bottom - slack - height)..min(rows - height - 1, top + slack)) {
                val a = strongest(edges, t)
                val b = strongest(edges, t + height)
                val edge = min(edges[a], edges[b])
                val score = edge - max(0, height - moved) / height.toFloat() // meglio se aderente al movimento
                if (edge < (if (moved < height / 2) .75f else .55f) || found != null && score <= bestScore) continue
                if (!reachesSides(a, b)) continue
                found = Candidate(Region(a, b, left, right), edge)
                bestScore = score
            }
        }
        // bordi invisibili (video scuro su sfondo nero): basta che il movimento abbia la forma giusta
        if (found == null && (top until bottom).map { rowLive[it] }.average() > .3) for (ratio in RATIOS) {
            val height = (width / ratio * rows).roundToInt()
            val t = (top + bottom - height) / 2
            if (moved < height * .9f || moved > height * 1.06f || t < 0 || t + height > rows) continue
            found = Candidate(Region(t, t + height, left, right), 0f)
            break
        }
        val result = found ?: return null
        val outside = fraction(result.region) { live(it) }
        return result.takeIf { outside < .1f || it.edge >= .75f }
    }

    private fun checkStillThere(l: IntArray) {
        val r = region!!
        val outside = fraction(r) { abs(l[it] - snapshot[it]) > 16 }
        val edge = min(edgesNow[strongest(edgesNow, r.top)], edgesNow[strongest(edgesNow, r.bottom)])
        val gone = if (lockedEdge < .55f) outside > .3f else outside > .1f && edge < .4f
        // video chiuso su una pagina quasi uguale: niente più bordi e niente si muove da 2 secondi
        val vanished = lockedEdge >= .55f && edge < .4f &&
            (r.top until r.bottom).all { y -> (r.left until r.right).all { tick - changedAt[y * cols + it] >= 8 } }
        misses = if (gone || vanished) misses + 1 else 0
        if (misses < 2) return
        region = null
        last = null
        stable = 0
        changedAt.fill(NEVER)
        edges.fill(0f)
    }

    /** Quota di punti fuori da [r] che soddisfano [test]. */
    private inline fun fraction(r: Region, test: (Int) -> Boolean): Float {
        var hits = 0
        for (y in 0 until rows) for (x in 0 until cols) {
            if (y in r.top until r.bottom && x in r.left until r.right) continue
            if (test(y * cols + x)) hits++
        }
        return hits / (cols * rows - (r.bottom - r.top) * (r.right - r.left)).coerceAtLeast(1).toFloat()
    }

    private fun strongest(e: FloatArray, y: Int) = (max(0, y - 1)..min(rows, y + 1)).maxBy { e[it] }

    private fun near(a: Region, b: Region) =
        abs(a.top - b.top) <= 2 && abs(a.bottom - b.bottom) <= 2 && abs(a.left - b.left) <= 2 && abs(a.right - b.right) <= 2

    private companion object {
        const val NEVER = -1000
        val RATIOS = floatArrayOf(16f / 9, 4f / 3, 2.39f, 2f, 1.85f)
    }
}
