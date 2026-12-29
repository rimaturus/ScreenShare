package com.rimaturus.screenshare

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LogicTest {
    private val phone = 3120f / 1440 // S25 Ultra in orizzontale
    private val tv = 16f / 9

    /** Schermo 64x36: centro e lati (5 colonne per parte) con la luminosità indicata. */
    private fun screen(center: Int, sides: Int) = ByteArray(64 * 36 * 4) { i ->
        val x = i / 4 % 64
        (if (x < 5 || x >= 59) sides else center).toByte()
    }

    private fun AutoFill.feed(times: Int, center: Int, sides: Int, aspect: Float = phone): Boolean {
        repeat(times) { update(screen(center, sides), 64, 36, aspect, tv) }
        return fill
    }

    @Test fun ingrandisceSoloConBandeNereStabili() {
        val a = AutoFill()
        assertFalse(a.feed(2, center = 200, sides = 0))
        assertTrue(a.feed(1, center = 200, sides = 0))
        assertTrue("una scena buia non cambia nulla", a.feed(5, center = 0, sides = 0))
        assertTrue(a.feed(1, center = 200, sides = 200))
        assertFalse("contenuto ai lati: si torna intero", a.feed(1, center = 200, sides = 200))
    }

    @Test fun maiInVerticaleOSuSchermi16su9() {
        assertFalse(AutoFill().feed(10, 200, 0, aspect = 1440f / 3120))
        assertFalse(AutoFill().feed(10, 200, 0, aspect = tv))
    }

    @Test fun riconosceLeTvDagliAltoparlanti() {
        assertTrue(supportsScreen("0x7F8AD0,0x38BCF46"))
        assertTrue(supportsScreen("0x5A7FFFF7,0x1E"))
        assertFalse(supportsScreen("0x4A7FCA00,0x3C356BD0"))
        assertTrue(supportsScreen(null))
    }

    @Test fun indirizziERicerche() {
        assertEquals("https://youtube.com", toUrl(" youtube.com "))
        assertEquals("http://10.0.2.2:8000/", toUrl("http://10.0.2.2:8000/"))
        assertEquals("https://duckduckgo.com/?q=meteo+maranello", toUrl("meteo maranello"))
    }
}

class UpnpTest {
    @Test fun trovaIlServizioDelVolume() {
        val location = Upnp.location("HTTP/1.1 200 OK\r\nCACHE-CONTROL: max-age=1800\r\nLOCATION: http://192.168.1.124:9197/dmr\r\n\r\n")!!
        val description = """<root><serviceList>
            <service><serviceType>urn:schemas-upnp-org:service:AVTransport:1</serviceType><controlURL>/upnp/control/AVTransport1</controlURL></service>
            <service><serviceType>urn:schemas-upnp-org:service:RenderingControl:1</serviceType>
              <controlURL>/upnp/control/RenderingControl1</controlURL></service></serviceList></root>"""
        assertEquals("http://192.168.1.124:9197/upnp/control/RenderingControl1", Upnp.controlUrl(location, description).toString())
    }
}

class ResamplerTest {
    /** Un la a 440 Hz resta un la a 440 Hz, anche spezzato in blocchi. */
    @Test fun daAndroidAdAirPlay() {
        val input = ByteArray(48_000 * 4)
        for (i in 0 until 48_000) for (c in 0..1) {
            val v = (Math.sin(2 * Math.PI * 440 * i / 48_000) * 10_000).toInt()
            input[i * 4 + c * 2] = v.toByte()
            input[i * 4 + c * 2 + 1] = (v shr 8).toByte()
        }
        val resampler = Resampler()
        val out = input.toList().chunked(1024 * 4).flatMap { resampler.process(it.toByteArray(), it.size).toList() }.toByteArray()
        assertEquals(44_100.0, out.size / 4.0, 2.0)
        for (i in 100 until out.size / 4 - 100) {
            val v = (out[i * 4].toInt() and 255) or (out[i * 4 + 1].toInt() shl 8)
            // la finestra di interpolazione ritarda di due campioni in ingresso
            assertEquals(Math.sin(2 * Math.PI * 440 * (i / 44_100.0 - 2 / 48_000.0)) * 10_000, v.toDouble(), 5.0)
        }
    }
}
