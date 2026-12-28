package com.rimaturus.screenshare

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import androidx.core.content.edit
import kotlinx.coroutines.flow.MutableStateFlow
import org.json.JSONObject
import java.net.Inet4Address

data class Tv(val id: String, val name: String, val ip: String, val port: Int, val online: Boolean = true)

/** TV AirPlay sulla rete (mDNS) più quelle già usate, ricordate con il loro ultimo indirizzo. */
class TvFinder(context: Context) {
    private val nsd = context.getSystemService(NsdManager::class.java)
    private val prefs = context.getSharedPreferences("tv", Context.MODE_PRIVATE)
    private val executor = context.mainExecutor
    private val found = mutableMapOf<String, Tv>()
    private val watchers = mutableMapOf<String, NsdManager.ServiceInfoCallback>()
    private var discovery: NsdManager.DiscoveryListener? = null

    val tvs = MutableStateFlow(saved())

    // tutto sul thread principale
    fun start() {
        if (discovery != null) return
        discovery = object : NsdManager.DiscoveryListener {
            override fun onServiceFound(info: NsdServiceInfo) = executor.execute { watch(info) }
            override fun onServiceLost(info: NsdServiceInfo) = executor.execute { drop(info.serviceName) }
            override fun onStartDiscoveryFailed(type: String, code: Int) = executor.execute {
                discovery = null
                Cast.log("ricerca TV non avviata: errore $code")
            }
            override fun onStopDiscoveryFailed(type: String, code: Int) {}
            override fun onDiscoveryStarted(type: String) {}
            override fun onDiscoveryStopped(type: String) {}
        }.also { nsd.discoverServices("_airplay._tcp", NsdManager.PROTOCOL_DNS_SD, it) }
    }

    fun stop() {
        discovery?.let { runCatching { nsd.stopServiceDiscovery(it) } }
        discovery = null
        watchers.keys.toList().forEach(::drop)
    }

    fun restart() { stop(); start() }

    private fun watch(service: NsdServiceInfo) {
        val key = service.serviceName
        if (discovery == null || key in watchers) return
        val callback = object : NsdManager.ServiceInfoCallback {
            override fun onServiceUpdated(info: NsdServiceInfo) {
                val ip = info.hostAddresses.firstOrNull { it is Inet4Address }?.hostAddress ?: return
                val txt = info.attributes.mapValues { (_, v) -> v?.decodeToString().orEmpty() }
                if (!supportsScreen(txt["features"])) return
                found[key] = Tv(txt["deviceid"] ?: key, key, ip, info.port)
                publish()
            }
            override fun onServiceLost() { found.remove(key); publish() }
            override fun onServiceInfoCallbackRegistrationFailed(code: Int) { watchers.remove(key) }
            override fun onServiceInfoCallbackUnregistered() {}
        }
        watchers[key] = callback
        nsd.registerServiceInfoCallback(service, executor, callback)
    }

    private fun drop(key: String) {
        watchers.remove(key)?.let { runCatching { nsd.unregisterServiceInfoCallback(it) } }
        found.remove(key)
        publish()
    }

    /** Le TV già usate per prime, la più recente in testa. */
    private fun publish() {
        val live = found.values.associateBy { it.id }
        val known = saved().map { live[it.id] ?: it }
        tvs.value = known + (live - known.map { it.id }.toSet()).values.sortedBy { it.name }
    }

    fun current(tv: Tv) = tvs.value.firstOrNull { it.id == tv.id } ?: tv

    fun remember(tv: Tv) {
        val json = JSONObject().put("name", tv.name).put("ip", tv.ip).put("port", tv.port)
            .put("used", System.currentTimeMillis())
        prefs.edit { putString(tv.id, json.toString()) }
        publish()
    }

    fun forget(tv: Tv) {
        prefs.edit { remove(tv.id) }
        publish()
    }

    private fun saved(): List<Tv> = prefs.all
        .map { (id, v) -> id to JSONObject(v as String) }
        .sortedByDescending { it.second.getLong("used") }
        .map { (id, o) -> Tv(id, o.getString("name"), o.getString("ip"), o.getInt("port"), online = false) }
}

/** Il bit 7 di "features" (parola bassa, "0x5A7FFFF7,0x1E") indica che si può trasmettere lo schermo. */
fun supportsScreen(features: String?): Boolean {
    val low = features?.substringBefore(',')?.trim()?.removePrefix("0x")?.toLongOrNull(16) ?: return true
    return low and 0x80 != 0L
}
