package com.rimaturus.screenshare

import airplaylib.Airplaylib
import airplaylib.EventHandler
import airplaylib.Session
import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import androidx.core.content.edit
import kotlinx.coroutines.Job
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import org.json.JSONObject
import java.io.IOException
import java.time.LocalTime
import java.time.temporal.ChronoUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

enum class Mode { DUPLICA, ESTERNO }

enum class Phase { IDLE, CONNECTING, PIN, CONSENT, LIVE, RECONNECTING }

data class CastState(
    val phase: Phase = Phase.IDLE,
    val tv: Tv? = null,
    val mode: Mode = Mode.DUPLICA,
    val message: String? = null,
    val black: Boolean = false,
)

/** Stato e connessione alla TV. Cattura e audio stanno in [CastService]. Solo thread principale. */
@SuppressLint("StaticFieldLeak") // è il contesto dell'applicazione
object Cast {
    private lateinit var context: Context
    lateinit var finder: TvFinder private set
    private val prefs by lazy { context.getSharedPreferences("impostazioni", Context.MODE_PRIVATE) }
    private val scope = MainScope()
    private var job: Job? = null

    val state = MutableStateFlow(CastState())
    val autoFill = MutableStateFlow(true)

    /** Sessione attiva; letta anche dai thread di codifica e audio. */
    @Volatile var session: Session? = null
        private set
    var service: CastService? = null
    var volume: TvVolume? = null
        private set

    /** Copia del video inviato alla TV, solo per i test. */
    @Volatile var frameTap: ((ByteArray) -> Unit)? = null
    var pendingUrl: String? = null

    fun init(context: Context) {
        this.context = context
        finder = TvFinder(context)
        Adb.init(context)
        autoFill.value = prefs.getBoolean("autoFill", true)
        state.update { it.copy(mode = Mode.entries[prefs.getInt("mode", 0)]) }
    }

    fun setAutoFill(on: Boolean) {
        autoFill.value = on
        prefs.edit { putBoolean("autoFill", on) }
    }

    fun setMode(mode: Mode) {
        state.update { it.copy(mode = mode) }
        prefs.edit { putInt("mode", mode.ordinal) }
    }

    fun connect(tv: Tv) {
        if (state.value.phase != Phase.IDLE) return
        state.update { it.copy(phase = Phase.CONNECTING, tv = tv, message = null) }
        volume = TvVolume(finder.current(tv).ip)
        job = scope.launch {
            try {
                open(tv, attempts = 4)
                finder.remember(finder.current(tv))
                if (state.value.mode == Mode.ESTERNO && Adb.paired.value) {
                    try { Adb.open() } catch (e: IOException) { return@launch stop(e.message ?: "Controllo completo non disponibile: $e") }
                    context.startForegroundService(CastService.startApps(context))
                } else state.update { it.copy(phase = Phase.CONSENT) } // la Activity chiede il consenso alla cattura
            } catch (e: IOException) {
                stop(explain(e.message.orEmpty()))
            }
        }
    }

    /** Dimentica la TV e il suo abbinamento: al prossimo collegamento richiederà il PIN. */
    fun forget(tv: Tv) {
        finder.forget(tv)
        val file = context.filesDir.resolve("airplay.json")
        if (!file.exists()) return
        val pairings = JSONObject(file.readText())
        pairings.keys().asSequence().filter { it.equals(tv.id, ignoreCase = true) }.toList().forEach(pairings::remove)
        file.writeText(pairings.toString())
        Airplaylib.setCredentialsPath(file.path)
    }

    fun submitPin(pin: String) {
        state.update { it.copy(phase = Phase.CONNECTING, message = null) }
        connecting?.submitPin(pin)
    }

    fun onConsent(resultCode: Int, data: Intent?) {
        if (state.value.phase != Phase.CONSENT) return
        if (data == null) return stop("Per trasmettere serve il consenso alla cattura dello schermo.")
        context.startForegroundService(CastService.start(context, resultCode, data))
    }

    fun onStarting(service: CastService) { this.service = service }

    fun onLive(service: CastService) {
        this.service = service
        state.update { it.copy(phase = Phase.LIVE) }
        volume?.keepOriginal()
        if (session == null) onLost() // caduta mentre si dava il consenso
    }

    fun stop(message: String? = null) {
        job?.cancel()
        connecting = null
        val old = session
        session = null
        service?.stopSelf()
        service = null
        volume?.close()
        volume = null
        state.update { CastState(mode = it.mode, message = message) }
        old?.let { closeInBackground(it) }
    }

    /** Il saluto alla TV può richiedere secondi: non deve bloccare l'interfaccia. */
    private fun closeInBackground(s: Session) = thread { s.disconnect() }

    private var connecting: Session? = null
    private var lastDrop = 0L

    /** La TV ha chiuso: si riprova da soli, ma non se succede due volte di fila (l'utente è uscito dalla TV). */
    private fun onLost() {
        session = null
        val tv = state.value.tv ?: return
        if (state.value.phase != Phase.LIVE) return
        val now = System.currentTimeMillis()
        if (now - lastDrop < 30_000) return stop("La TV ha chiuso il collegamento.")
        lastDrop = now
        state.update { it.copy(phase = Phase.RECONNECTING) }
        job = scope.launch {
            try {
                open(tv, attempts = 6)
                state.update { it.copy(phase = Phase.LIVE) }
                service?.requestKeyFrame()
            } catch (e: IOException) {
                stop(explain(e.message.orEmpty()))
            }
        }
    }

    /** Prova l'ultimo indirizzo noto; a ogni tentativo usa quello aggiornato dalla ricerca in rete. */
    private suspend fun open(tv: Tv, attempts: Int) {
        for (attempt in 1..attempts) {
            val target = finder.current(tv)
            log("tentativo $attempt: ${target.name} ${target.ip}:${target.port}")
            try {
                session = openOnce(target)
                return
            } catch (e: IOException) {
                log("non riuscito: ${e.message}")
                val reason = e.message.orEmpty()
                if (attempt == attempts || reason.startsWith("identity:")) throw e
                if (reason.startsWith("pin:")) {
                    state.update { it.copy(message = "PIN errato, guarda il nuovo codice sulla TV.") }
                } else {
                    finder.restart()
                }
                delay(1000L * attempt)
            }
        }
    }

    private suspend fun openOnce(tv: Tv): Session = suspendCancellableCoroutine { cont ->
        val opening = AtomicBoolean(true)
        lateinit var s: Session
        s = Airplaylib.newSession(object : EventHandler {
            override fun onConnected(audio: Boolean) {
                if (!audio) log("la TV non accetta l'audio")
                if (opening.getAndSet(false)) cont.resume(s)
            }
            override fun onPin() {
                scope.launch { if (connecting === s) state.update { it.copy(phase = Phase.PIN) } }
            }
            override fun onClosed(reason: String) {
                log("chiuso: $reason")
                if (opening.getAndSet(false)) cont.resumeWithException(IOException(reason))
                else scope.launch { if (session === s) onLost() }
            }
            override fun onLog(line: String) = log(line)
            override fun setBitrateKbps(kbps: Long) { service?.setBitrate(kbps.toInt()) }
            override fun requestKeyFrame() { service?.requestKeyFrame() }
        })
        connecting = s
        cont.invokeOnCancellation { closeInBackground(s) }
        s.connect(tv.ip, tv.port.toLong())
    }

    private fun explain(reason: String) = when {
        reason.startsWith("connect:") || reason.startsWith("reconnect:") ->
            "TV non raggiungibile. Controlla che sia accesa e sulla stessa rete Wi-Fi del telefono."
        reason.startsWith("pin:") -> "PIN non accettato dalla TV."
        reason.startsWith("identity:") ->
            "La TV non è più quella abbinata (forse è stata ripristinata). Tieni premuto sul suo nome per dimenticarla."
        else -> "Collegamento non riuscito: $reason"
    }

    // registro locale: esce dal telefono solo se l'utente lo condivide
    private val lines = ArrayDeque<String>()

    fun log(line: String) = synchronized(lines) {
        android.util.Log.i("ScreenShare", line)
        lines.addLast("${LocalTime.now().truncatedTo(ChronoUnit.MILLIS)} $line")
        while (lines.size > 1000) lines.removeFirst()
    }

    fun logText() = synchronized(lines) { lines.joinToString("\n") }
}
