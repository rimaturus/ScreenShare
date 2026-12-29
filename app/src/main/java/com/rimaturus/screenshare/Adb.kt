package com.rimaturus.screenshare

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.RemoteInput
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.provider.Settings
import androidx.core.content.edit
import io.github.muntashirakon.adb.AbsAdbConnectionManager
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.bouncycastle.asn1.x500.X500Name
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder
import java.io.File
import java.io.IOException
import java.math.BigInteger
import java.net.NetworkInterface
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.PrivateKey
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.security.spec.PKCS8EncodedKeySpec
import java.util.Date

/**
 * Controllo completo del telefono, come fa Shizuku: l'app si collega al debug wireless del telefono stesso.
 * Si abbina una volta sola; poi accende il debug wireless quando serve e lo rispegne alla fine.
 */
object Adb {
    private lateinit var context: Context
    private val prefs by lazy { context.getSharedPreferences("adb", Context.MODE_PRIVATE) }
    private var switchedOn = false
    @Volatile private var link: AdbLink? = null

    val paired = MutableStateFlow(false)

    /** Porta di adbd senza TLS, solo per i test sull'emulatore. */
    var testPort = 0

    fun init(context: Context) {
        this.context = context
        paired.value = prefs.getBoolean("paired", false)
    }

    private fun setPaired(on: Boolean) {
        prefs.edit { putBoolean("paired", on) }
        paired.value = on
    }

    /** [code]: le 6 cifre mostrate da Android in "Associa dispositivo con codice", con la finestra ancora aperta. */
    suspend fun pairWith(code: String) = withContext(Dispatchers.IO) {
        val port = localPort("_adb-tls-pairing._tcp", 6)
            ?: throw IOException("Tieni aperta la finestra con il codice e riprova.")
        try {
            if (!pairer.pair("127.0.0.1", port, code)) throw IOException("Codice non accettato.")
        } catch (e: IOException) {
            throw e
        } catch (e: Exception) {
            throw IOException("Codice non accettato (${e.message}).")
        }
        setPaired(true)
        open()
    }

    /** Si collega, accendendo il debug wireless se è spento. */
    suspend fun open() = withContext(Dispatchers.IO) {
        if (link?.isOpen == true) return@withContext
        if (testPort > 0) { link = AdbLink(testPort, identity.first, identity.second); return@withContext }
        val resolver = context.contentResolver
        val canSwitch = context.checkSelfPermission(Manifest.permission.WRITE_SECURE_SETTINGS) == PackageManager.PERMISSION_GRANTED
        if (canSwitch && Settings.Global.getInt(resolver, "adb_wifi_enabled", 0) == 0) {
            Settings.Global.putInt(resolver, Settings.Global.DEVELOPMENT_SETTINGS_ENABLED, 1)
            Settings.Global.putInt(resolver, "adb_wifi_enabled", 1)
            switchedOn = true
        }
        connectLocally()
        // da qui in poi l'app può accendere da sola il debug wireless, anche dopo un riavvio
        if (!canSwitch) Cast.log("adb: " + shell("pm grant ${context.packageName} ${Manifest.permission.WRITE_SECURE_SETTINGS} && echo ok"))
    }

    /** Insiste per 30 secondi: Android può chiedere conferma per la rete Wi-Fi, e annunciare ancora una porta vecchia. */
    private suspend fun connectLocally() {
        val end = System.nanoTime() + 30_000_000_000
        val stale = mutableSetOf<Int>()
        while (System.nanoTime() < end) {
            val port = localPort("_adb-tls-connect._tcp", 5, stale)
            if (port == null) { stale.clear(); continue }
            try {
                link = AdbLink(port, identity.first, identity.second)
                return
            } catch (e: NotPairedException) {
                Cast.log("adb: ${e.cause}")
                setPaired(false)
                throw IOException("Il telefono ha dimenticato l'abbinamento: ripeti l'attivazione.")
            } catch (e: IOException) {
                Cast.log("adb: porta $port non risponde ($e)")
                stale += port
            }
        }
        throw IOException("Il debug wireless non risponde. Se Android chiede di consentirlo su questa rete, scegli «Consenti sempre».")
    }

    fun stream(service: String): AdbLink.Stream = (link ?: throw IOException("adb non collegato")).open(service)

    fun shell(command: String): String = stream("shell:$command").use { it.input.readBytes().decodeToString().trim() }

    fun shutDown() {
        link?.close()
        link = null
        if (!switchedOn) return
        switchedOn = false
        runCatching { Settings.Global.putInt(context.contentResolver, "adb_wifi_enabled", 0) }
    }

    /** Porta del servizio annunciato da questo stesso telefono (altri dispositivi in rete possono avere il debug attivo). */
    private suspend fun localPort(type: String, seconds: Int, except: Set<Int> = emptySet()): Int? {
        val nsd = context.getSystemService(NsdManager::class.java)
        val executor = context.mainExecutor
        val port = CompletableDeferred<Int>()
        val watchers = mutableListOf<NsdManager.ServiceInfoCallback>()
        val listener = object : NsdManager.DiscoveryListener {
            override fun onServiceFound(info: NsdServiceInfo) = executor.execute {
                val watcher = object : NsdManager.ServiceInfoCallback {
                    override fun onServiceUpdated(s: NsdServiceInfo) {
                        val mine = NetworkInterface.getNetworkInterfaces().asSequence().flatMap { it.inetAddresses.asSequence() }
                            .map { it.hostAddress?.substringBefore('%') }.toSet()
                        if (s.hostAddresses.any { it.hostAddress?.substringBefore('%') in mine } && s.port !in except) port.complete(s.port)
                    }
                    override fun onServiceLost() {}
                    override fun onServiceInfoCallbackRegistrationFailed(code: Int) {}
                    override fun onServiceInfoCallbackUnregistered() {}
                }
                watchers += watcher
                nsd.registerServiceInfoCallback(info, executor, watcher)
            }
            override fun onServiceLost(info: NsdServiceInfo) {}
            override fun onStartDiscoveryFailed(t: String, code: Int) { Cast.log("adb: ricerca non avviata ($code)") }
            override fun onStopDiscoveryFailed(t: String, code: Int) {}
            override fun onDiscoveryStarted(t: String) {}
            override fun onDiscoveryStopped(t: String) {}
        }
        nsd.discoverServices(type, NsdManager.PROTOCOL_DNS_SD, listener)
        try {
            return withTimeoutOrNull(seconds * 1000L) { port.await() }
        } finally {
            runCatching { nsd.stopServiceDiscovery(listener) }
            executor.execute { watchers.forEach { runCatching { nsd.unregisterServiceInfoCallback(it) } } }
        }
    }

    // chiave di questa app verso il debug wireless, nell'area privata
    private val identity: Pair<PrivateKey, X509Certificate> by lazy {
        val keyFile = File(context.filesDir, "adb.key")
        val certFile = File(context.filesDir, "adb.crt")
        if (!keyFile.exists() || !certFile.exists()) {
            val pair = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
            val name = X500Name("CN=ScreenShare")
            val holder = JcaX509v3CertificateBuilder(
                name, BigInteger.ONE, Date(0), Date(4_102_444_800_000), name, pair.public,
            ).build(JcaContentSignerBuilder("SHA256withRSA").build(pair.private))
            keyFile.writeBytes(pair.private.encoded)
            certFile.writeBytes(holder.encoded)
        }
        KeyFactory.getInstance("RSA").generatePrivate(PKCS8EncodedKeySpec(keyFile.readBytes())) to
            CertificateFactory.getInstance("X.509").generateCertificate(certFile.inputStream()) as X509Certificate
    }

    /** Solo per lo scambio del codice (SPAKE2); il collegamento vero è [AdbLink]. */
    private val pairer = object : AbsAdbConnectionManager() {
        override fun getPrivateKey() = identity.first
        override fun getCertificate() = identity.second
        override fun getDeviceName() = "ScreenShare"
    }
}

/** Il codice si scrive nella notifica: aprendo l'app, Android chiuderebbe la finestra che lo mostra. */
class PairingReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val code = RemoteInput.getResultsFromIntent(intent)?.getCharSequence(CODE)?.filter(Char::isDigit)?.toString().orEmpty()
        show(context, "Attivazione in corso…", input = false)
        val pending = goAsync()
        MainScope().launch {
            try {
                Adb.pairWith(code)
                show(context, "Controllo completo attivo. Torna in ScreenShare.", input = false)
            } catch (e: Exception) {
                Cast.log("adb: $e")
                if (Adb.paired.value) show(context, "Abbinato, ma non riesco a collegarmi: ${e.message}", input = false)
                else show(context, e.message ?: "Non riuscito, riprova.", input = true)
            } finally {
                pending.finish()
            }
        }
    }

    companion object {
        private const val CODE = "code"
        private const val ID = 2

        fun show(context: Context, text: String = "Quando vedi il codice di 6 cifre, scrivilo qui.", input: Boolean = true) {
            val manager = context.getSystemService(NotificationManager::class.java)
            manager.createNotificationChannel(NotificationChannel("adb", "Attivazione", NotificationManager.IMPORTANCE_HIGH))
            val builder = Notification.Builder(context, "adb").setSmallIcon(R.drawable.ic_cast)
                .setContentTitle("ScreenShare").setContentText(text).setStyle(Notification.BigTextStyle().bigText(text))
            if (input) builder.addAction(
                Notification.Action.Builder(
                    null, "Inserisci codice",
                    PendingIntent.getBroadcast(
                        context, 0, Intent(context, PairingReceiver::class.java),
                        PendingIntent.FLAG_MUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
                    ),
                ).addRemoteInput(RemoteInput.Builder(CODE).setLabel("Codice di 6 cifre").build()).build(),
            )
            manager.notify(ID, builder.build())
        }
    }
}
