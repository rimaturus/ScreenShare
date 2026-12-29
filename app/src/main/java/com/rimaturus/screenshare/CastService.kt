package com.rimaturus.screenshare

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.graphics.Point
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.net.wifi.WifiManager
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import android.view.Display
import kotlinx.coroutines.flow.update
import kotlin.concurrent.thread

/** Tiene viva la trasmissione: cattura lo schermo (o disegna quello della TV), l'audio e i comandi nella notifica. */
class CastService : Service() {
    private val main = Handler(Looper.getMainLooper())
    private val displays by lazy { getSystemService(DisplayManager::class.java) }
    private var projection: MediaProjection? = null
    private var encoder: VideoEncoder? = null
    private var display: VirtualDisplay? = null
    private var black: BlackScreen? = null
    private var releaseLocks = {}
    private var volumeKeys: VolumeKeys? = null
    var renderer: ScreenRenderer? = null
        private set
    var audio: AudioSender? = null
        private set
    var screen: TvScreen? = null
        private set
    var apps: AppCast? = null
        private set

    override fun onBind(intent: Intent?) = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            STOP -> Cast.stop()
            BLACK -> setBlack(true)
            APPS -> {
                startForeground(1, notification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK)
                if (Cast.state.value.phase != Phase.CONNECTING) stopSelf() else beginApps()
            }
            START -> {
                startForeground(1, notification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
                if (Cast.state.value.phase != Phase.CONSENT) stopSelf()
                else try {
                    begin(intent)
                } catch (e: Exception) {
                    Cast.log("avvio: ${e.stackTraceToString()}")
                    Cast.stop("Avvio non riuscito: ${e.message}")
                    stopSelf()
                }
            }
        }
        return START_NOT_STICKY
    }

    @Suppress("DEPRECATION")
    private fun begin(intent: Intent) {
        val data = intent.getParcelableExtra("data", Intent::class.java)!!
        val projection = getSystemService(MediaProjectionManager::class.java)
            .getMediaProjection(intent.getIntExtra("code", 0), data)!!.also { projection = it }
        projection.registerCallback(object : MediaProjection.Callback() {
            // Android la interrompe anche quando il telefono viene bloccato
            override fun onStop() {
                if (Cast.service === this@CastService) Cast.stop("Trasmissione interrotta: Android la ferma se blocchi il telefono. Usa «Telefono nero».")
            }
        }, main)

        val renderer = startVideo()
        val external = Cast.state.value.mode == Mode.ESTERNO
        if (external) {
            renderer.resize(Point(TV_WIDTH, TV_HEIGHT))
            val tv = displays.createVirtualDisplay(
                "ScreenShare TV", TV_WIDTH, TV_HEIGHT, 240, renderer.input,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_PRESENTATION or DisplayManager.VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY,
            ).also { display = it }
            screen = TvScreen(this, tv.display).apply { show() }
            Cast.pendingUrl?.let { screen?.openUrl(it) }
            Cast.pendingUrl = null
        } else {
            val size = phoneSize()
            lastSize = size
            renderer.resize(size)
            display = projection.createVirtualDisplay(
                "ScreenShare", size.x, size.y, resources.configuration.densityDpi,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, renderer.input, null, main,
            )
            displays.registerDisplayListener(rotation, main)
        }
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED)
            audio = AudioSender(projection, onlyThisApp = external) { Cast.session?.sendAudio(it) }

        volumeKeys = VolumeKeys(this) { Cast.volume?.step(it) }

        // schermo acceso (il blocco fermerebbe la cattura) e Wi-Fi senza risparmio energetico
        val screenOn = getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.SCREEN_DIM_WAKE_LOCK, "screenshare:screen").apply { acquire() }
        val wifi = wifiLock(WifiManager.WIFI_MODE_FULL_LOW_LATENCY)
        releaseLocks = { screenOn.release(); wifi.release() }
        Cast.onLive(this)
    }

    /** Schermo esterno con controllo completo: niente cattura, quindi niente consenso e il telefono si può bloccare. */
    @Suppress("DEPRECATION")
    private fun beginApps() {
        val renderer = startVideo()
        renderer.resize(Point(TV_WIDTH, TV_HEIGHT))
        renderer.kick()
        val cpu = getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "screenshare:cpu").apply { acquire() }
        val wifi = listOf(WifiManager.WIFI_MODE_FULL_LOW_LATENCY, WifiManager.WIFI_MODE_FULL_HIGH_PERF).map(::wifiLock)
        releaseLocks = { cpu.release(); wifi.forEach { it.release() } }
        volumeKeys = VolumeKeys(this) { Cast.volume?.step(it) }
        val apps = AppCast(this, renderer) { reason -> main.post { if (Cast.service === this) Cast.stop(reason) } }.also { apps = it }
        Cast.onStarting(this)
        thread(name = "AppCast") {
            try {
                apps.start()
                main.post { if (Cast.service === this) Cast.onLive(this) }
            } catch (e: Exception) {
                Cast.log("schermo TV: ${e.stackTraceToString()}")
                main.post { if (Cast.service === this) Cast.stop("Schermo esterno non avviato: ${e.message}") }
            }
        }
    }

    private fun startVideo(): ScreenRenderer {
        val encoder = VideoEncoder { frame, key, age ->
            Cast.frameTap?.invoke(frame)
            Cast.session?.sendFrame(frame, key, age)
        }.also { encoder = it }
        return ScreenRenderer(encoder.surface).also { renderer = it }
    }

    private fun wifiLock(mode: Int) =
        getSystemService(WifiManager::class.java).createWifiLock(mode, "screenshare:$mode").apply { acquire() }

    private var lastSize = Point()

    private val rotation = object : DisplayManager.DisplayListener {
        override fun onDisplayChanged(id: Int) {
            val size = phoneSize()
            if (id != Display.DEFAULT_DISPLAY || size == lastSize) return
            lastSize = size
            renderer?.resize(size)
            display?.resize(size.x, size.y, resources.configuration.densityDpi)
        }
        override fun onDisplayAdded(id: Int) {}
        override fun onDisplayRemoved(id: Int) {}
    }

    @Suppress("DEPRECATION")
    private fun phoneSize() = Point().also { displays.getDisplay(Display.DEFAULT_DISPLAY).getRealSize(it) }

    fun requestKeyFrame() { encoder?.requestKeyFrame() }
    fun setBitrate(kbps: Int) { encoder?.setBitrate(kbps) }

    fun setBlack(on: Boolean) {
        if (on == (black != null)) return
        if (on) {
            if (!Settings.canDrawOverlays(this)) return
            black = BlackScreen(this) { setBlack(false) }
        } else {
            black?.remove()
            black = null
        }
        Cast.state.update { it.copy(black = on) }
    }

    override fun onDestroy() {
        setBlack(false)
        if (Cast.service === this) Cast.stop()
        displays.unregisterDisplayListener(rotation)
        volumeKeys?.close()
        screen?.close()
        releaseLocks()
        // chiudere codec e cattura richiede tempo: non sul thread dell'interfaccia
        val (audio, display, renderer) = Triple(audio, display, renderer)
        val (encoder, projection, apps) = Triple(encoder, projection, apps)
        thread {
            apps?.close()
            audio?.stop()
            display?.release()
            renderer?.stop()
            encoder?.stop()
            projection?.stop()
        }
    }

    private fun notification(): Notification {
        val channel = "cast"
        getSystemService(NotificationManager::class.java)
            .createNotificationChannel(NotificationChannel(channel, "Trasmissione", NotificationManager.IMPORTANCE_LOW))
        fun action(label: String, what: String) = Notification.Action.Builder(
            null, label,
            PendingIntent.getService(this, 0, Intent(what, null, this, CastService::class.java), PendingIntent.FLAG_IMMUTABLE),
        ).build()
        val builder = Notification.Builder(this, channel)
            .setSmallIcon(R.drawable.ic_cast)
            .setContentTitle("In trasmissione su ${Cast.state.value.tv?.name ?: "TV"}")
            .setContentIntent(
                PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE),
            )
            .setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE)
        if (Settings.canDrawOverlays(this)) builder.addAction(action("Telefono nero", BLACK))
        return builder.addAction(action("Disconnetti", STOP)).build()
    }

    companion object {
        private const val START = "start"
        private const val APPS = "apps"
        private const val STOP = "stop"
        private const val BLACK = "black"

        fun startApps(context: Context) = Intent(APPS, null, context, CastService::class.java)

        fun start(context: Context, code: Int, data: Intent) =
            Intent(START, null, context, CastService::class.java).putExtra("code", code).putExtra("data", data)
    }
}
