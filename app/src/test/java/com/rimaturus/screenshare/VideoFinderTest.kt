package com.rimaturus.screenshare

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.random.Random

/** Schermi simulati di un S25 Ultra in verticale, 4 al secondo. */
class VideoFinderTest {
    private val cols = 180
    private val rows = 780
    private val aspect = 1440f / 3120
    private val height = (aspect / (16f / 9) * rows).roundToInt()
    private val top = 300
    private val finder = VideoFinder(cols, rows, aspect)

    private fun black() = IntArray(cols * rows)

    /** Pagina con righe di testo, scorsa di [scroll] righe. */
    private fun page(seed: Int, scroll: Int = 0): IntArray {
        val random = Random(seed)
        val widths = IntArray(300) { random.nextInt(40, 160) }
        return IntArray(cols * rows) { i ->
            val y = i / cols + scroll
            val x = i % cols
            if (y % 14 < 6 && x in 8 until 8 + widths[y / 14]) 60 else 240
        }
    }

    /** Disegna il fotogramma [time]; con [talk] si muove solo una figura al centro. */
    private fun IntArray.video(time: Int, y0: Int = top, x0: Int = 0, w: Int = cols, h: Int = height, talk: Boolean = false) = apply {
        for (y in 0 until h) for (x in 0 until w) {
            if (y0 + y !in 0 until rows) continue
            val moving = if (talk) 0 else time * 3
            var level = (120 + 45 * sin(y / 20.0 + (x + moving) / 15.0) + 45 * sin((x + moving) / 9.0 - y / 25.0)).toInt()
            if (talk && y in h / 3 + time % 4 until h * 5 / 6 && x in w / 3 + time % 5 until w * 2 / 3) level = 150 + time * 37 % 60
            this[(y0 + y) * cols + x0 + x] = level
        }
    }

    private fun play(range: IntRange, frame: (Int) -> IntArray): VideoFinder.Region? {
        for (t in range) finder.update(frame(t).let { l -> ByteArray(l.size * 4) { l[it / 4].toByte() } })
        return finder.region
    }

    private fun check(expected: VideoFinder.Region, actual: VideoFinder.Region?) {
        assertNotNull("video non trovato", actual)
        val error = listOf(
            expected.top - actual!!.top, expected.bottom - actual.bottom,
            expected.left - actual.left, expected.right - actual.right,
        ).maxOf { abs(it) }
        assertEquals("atteso $expected, trovato $actual", true, error <= 1)
    }

    private val full = VideoFinder.Region(top, top + height, 0, cols)

    @Test fun videoDentroUnaPagina() = check(full, play(0..20) { page(1).video(it) })
    @Test fun pocoMovimento() = check(full, play(0..20) { page(1).video(it, talk = true) })
    /** Le righe di testo attorno non vanno scambiate per i bordi del video. */
    @Test fun moltePagineDiverse() = repeat(25) { n ->
        val y0 = 30 + n * 19
        val finder = VideoFinder(cols, rows, aspect)
        for (t in 0..20) finder.update(page(n).video(t, y0, talk = n % 2 == 0).let { l -> ByteArray(l.size * 4) { l[it / 4].toByte() } })
        check(VideoFinder.Region(y0, y0 + height, 0, cols), finder.region)
    }

    @Test fun suSfondoNero() = check(full, play(0..20) { black().video(it, talk = true) })

    /** Righe verticali ferme e simmetriche nel video (qui a 30 e 150) non sono i margini di un riquadro. */
    @Test fun barreSimmetricheNelVideo() = check(full, play(0..20) { t ->
        page(1).also { p ->
            for (y in 0 until height) for (x in 0 until cols)
                p[(top + y) * cols + x] = if ((x + y + t * 9) % 90 < 6) 20 else intArrayOf(76, 150, 100, 29, 105, 178)[x / 30]
        }
    })

    @Test fun riquadroConMargini() {
        val h = (164f / cols * aspect / (16f / 9) * rows).roundToInt()
        check(VideoFinder.Region(200, 200 + h, 8, 172), play(0..20) { page(5).video(it, 200, 8, 164, h) })
    }

    @Test fun inPausaRestaIngrandito() {
        play(0..15) { page(1).video(it) }
        check(full, play(16..80) { page(1).video(15) })
    }

    @Test fun commentiCheScorronoSotto() {
        play(0..15) { page(1).video(it) }
        check(full, play(16..50) { page(1, scroll = (it - 15) * 9).video(it) })
    }

    @Test fun altraPagina() {
        play(0..15) { page(1).video(it) }
        assertNull(play(16..30) { page(9, scroll = 5) })
    }

    @Test fun videoChiusoSuPaginaUguale() {
        val white = { IntArray(cols * rows) { 250 } }
        play(0..15) { white().video(it) }
        assertNotNull(finder.region)
        assertNull(play(16..35) { white() })
    }

    @Test fun videoScorsoVia() {
        play(0..15) { page(1).video(it) }
        assertNull(play(16..45) { val d = minOf((it - 15) * 30, 600); page(1, d).video(it, top - d) })
    }

    @Test fun videoVerticaleRestaIntero() = assertNull(play(0..20) { black().video(it, 0, h = rows) })
    @Test fun paginaCheScorre() = assertNull(play(0..30) { page(7, it * 9) })

    @Test fun animazioniPiccole() = assertNull(play(0..30) { t ->
        page(1).also { for (y in 700 until 712) for (x in 0 until 20 * (t % 8)) it[y * cols + x] = 200 }
    })
}
