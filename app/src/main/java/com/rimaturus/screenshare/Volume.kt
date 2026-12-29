package com.rimaturus.screenshare

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioManager
import androidx.core.content.edit
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.net.URI
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

/** Durante la trasmissione i tasti volume del telefono comandano la TV; il telefono resta al minimo e poi torna com'era. */
class VolumeKeys(private val context: Context, private val onStep: (Int) -> Unit) {
    private val manager = context.getSystemService(AudioManager::class.java)

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context, i: Intent) {
            val now = manager.getStreamVolume(AudioManager.STREAM_MUSIC)
            if (now == QUIET) return
            onStep(if (now > QUIET) 1 else -1)
            manager.setStreamVolume(AudioManager.STREAM_MUSIC, QUIET, 0)
        }
    }

    init {
        restore(context)
        context.getSharedPreferences("audio", Context.MODE_PRIVATE)
            .edit(commit = true) { putInt("volume", manager.getStreamVolume(AudioManager.STREAM_MUSIC)) }
        manager.setStreamVolume(AudioManager.STREAM_MUSIC, QUIET, 0) // la cattura avviene prima del volume
        context.registerReceiver(receiver, IntentFilter("android.media.VOLUME_CHANGED_ACTION"), Context.RECEIVER_EXPORTED)
    }

    fun close() {
        context.unregisterReceiver(receiver)
        restore(context)
    }

    companion object {
        /** Non zero: da zero il tasto "giù" non produrrebbe nessun evento. */
        private const val QUIET = 1

        fun restore(context: Context) {
            val prefs = context.getSharedPreferences("audio", Context.MODE_PRIVATE)
            val volume = prefs.getInt("volume", -1)
            if (volume < 0) return
            context.getSystemService(AudioManager::class.java).setStreamVolume(AudioManager.STREAM_MUSIC, volume, 0)
            prefs.edit { remove("volume") }
        }
    }
}

/** Volume della TV: quello vero via UPnP se la TV lo offre, altrimenti quello di AirPlay. Mai cambiato se non con i tasti. */
class TvVolume(private val ip: String) {
    private val worker = Executors.newSingleThreadExecutor()
    private val pending = AtomicInteger()
    private var upnp: Upnp? = null
    private var original: Int? = null

    init {
        run {
            upnp = Upnp.find(ip)
            original = upnp?.volume()
            Cast.log("volume TV: ${original ?: "non disponibile via UPnP"}")
        }
    }

    /** Alcune TV cambiano volume da sole all'avvio di AirPlay: si rimette quello di prima. */
    fun keepOriginal() = run {
        Thread.sleep(1500)
        val before = original ?: return@run
        if (pending.get() == 0 && upnp?.volume() != before) upnp?.setVolume(before)
    }

    fun step(direction: Int) {
        pending.addAndGet(direction)
        run {
            val steps = pending.getAndSet(0)
            if (steps == 0) return@run
            val tv = upnp
            if (tv != null) {
                val now = tv.volume()
                tv.setVolume((now + steps).coerceIn(0, 100))
                Cast.log("volume TV: $now -> ${now + steps}")
            } else Cast.session?.let { it.setVolume(it.volume() + steps * AIRPLAY_STEP_DB) }
        }
    }

    fun close() = worker.shutdown()

    private fun run(block: () -> Unit) {
        if (!worker.isShutdown) worker.execute {
            try { block() } catch (e: Exception) { Cast.log("volume TV: $e") }
        }
    }

    private companion object { const val AIRPLAY_STEP_DB = 0.6 } // 2 punti su 100
}

/** Il poco di UPnP che serve: trovare il servizio RenderingControl della TV e leggerne o cambiarne il volume. */
class Upnp private constructor(private val control: URI) {
    fun volume(): Int = Regex("<CurrentVolume>(\\d+)<").find(call("GetVolume", ""))!!.groupValues[1].toInt()

    fun setVolume(value: Int) { call("SetVolume", "<DesiredVolume>$value</DesiredVolume>") }

    private fun call(action: String, argument: String): String {
        val body = """<?xml version="1.0" encoding="utf-8"?><s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/" s:encodingStyle="http://schemas.xmlsoap.org/soap/encoding/"><s:Body><u:$action xmlns:u="$SERVICE"><InstanceID>0</InstanceID><Channel>Master</Channel>$argument</u:$action></s:Body></s:Envelope>"""
        return http(control, "POST", "Content-Type: text/xml; charset=\"utf-8\"\r\nSOAPAction: \"$SERVICE#$action\"\r\n", body)
    }

    companion object {
        private const val SERVICE = "urn:schemas-upnp-org:service:RenderingControl:1"

        fun find(ip: String): Upnp? = DatagramSocket().use { socket ->
            socket.soTimeout = 1500
            val query = "M-SEARCH * HTTP/1.1\r\nHOST: 239.255.255.250:1900\r\nMAN: \"ssdp:discover\"\r\nMX: 1\r\nST: $SERVICE\r\n\r\n".toByteArray()
            repeat(2) { for (to in listOf("239.255.255.250", ip)) socket.send(DatagramPacket(query, query.size, InetAddress.getByName(to), 1900)) }
            val end = System.nanoTime() + 3_000_000_000
            val packet = DatagramPacket(ByteArray(2048), 2048)
            try {
                while (System.nanoTime() < end) {
                    socket.receive(packet)
                    if (packet.address.hostAddress != ip) continue
                    val location = location(String(packet.data, 0, packet.length)) ?: continue
                    if (location.host != ip) continue
                    return controlUrl(location, http(location, "GET", "", ""))?.let(::Upnp)
                }
            } catch (_: SocketTimeoutException) {}
            null
        }

        fun location(answer: String): URI? =
            Regex("(?im)^location:\\s*(http://\\S+)").find(answer)?.let { URI(it.groupValues[1]) }

        fun controlUrl(location: URI, description: String): URI? =
            Regex("<service>.*?</service>", RegexOption.DOT_MATCHES_ALL).findAll(description).map { it.value }
                .firstOrNull { SERVICE in it }
                ?.let { Regex("<controlURL>\\s*(.*?)\\s*</controlURL>").find(it) }
                ?.let { location.resolve(it.groupValues[1]) }

        // a mano perché Android blocca HTTP in chiaro, e queste TV parlano solo quello
        private fun http(url: URI, method: String, headers: String, body: String): String =
            Socket().use { s ->
                s.connect(java.net.InetSocketAddress(url.host, url.port.takeIf { it > 0 } ?: 80), 2000)
                s.soTimeout = 3000
                val bytes = body.toByteArray()
                val path = (url.rawPath.ifEmpty { "/" }) + (url.rawQuery?.let { "?$it" } ?: "")
                s.getOutputStream().write(
                    ("$method $path HTTP/1.0\r\nHost: ${url.host}:${url.port}\r\n${headers}Content-Length: ${bytes.size}\r\nConnection: close\r\n\r\n").toByteArray() + bytes,
                )
                val answer = s.getInputStream().readBytes().decodeToString()
                check(Regex("^HTTP/1.\\d 200").containsMatchIn(answer)) { answer.lineSequence().first() }
                answer.substringAfter("\r\n\r\n")
            }
    }
}
