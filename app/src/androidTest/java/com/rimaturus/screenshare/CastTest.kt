package com.rimaturus.screenshare

import android.Manifest
import android.app.Instrumentation
import android.app.KeyguardManager
import android.app.UiAutomation
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.net.Uri
import android.os.SystemClock
import android.provider.Settings
import android.view.Display
import android.view.Gravity
import android.view.View
import android.view.WindowInsets
import android.view.WindowManager
import android.view.WindowManager.LayoutParams
import android.widget.FrameLayout
import android.widget.TextView
import android.widget.VideoView
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.rule.GrantPermissionRule
import androidx.test.uiautomator.By
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.UiScrollable
import androidx.test.uiautomator.UiSelector
import androidx.test.uiautomator.Until
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.FixMethodOrder
import org.junit.Rule
import org.junit.Test
import org.junit.runners.MethodSorters
import java.io.File
import java.util.regex.Pattern
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin

/** Prova completa contro doubletake-test-receiver (vedi .github/workflows/build.yml), una "TV" con PIN 1234. */
@FixMethodOrder(MethodSorters.NAME_ASCENDING)
class CastTest {
    @get:Rule val permissions: GrantPermissionRule =
        GrantPermissionRule.grant(Manifest.permission.RECORD_AUDIO, Manifest.permission.POST_NOTIFICATIONS)

    private val instrumentation: Instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context: Context = instrumentation.targetContext
    private val ui = UiDevice.getInstance(instrumentation)
    private val overlays = mutableListOf<View>()

    @Before fun setUp() {
        ui.executeShellCommand("appops set ${context.packageName} SYSTEM_ALERT_WINDOW allow")
        context.getSystemService(AudioManager::class.java).setStreamVolume(AudioManager.STREAM_MUSIC, 7, 0)
        context.startActivity(Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }

    @After fun tearDown() {
        main { overlays.forEach { windows().removeView(it) }; overlays.clear(); Cast.frameTap = null; Cast.stop() }
        instrumentation.uiAutomation.setRotation(UiAutomation.ROTATION_FREEZE_0)
        waitFor("servizio fermo") { Cast.service == null }
        SystemClock.sleep(1500)
    }

    @Test fun a_duplica() {
        main { Cast.setMode(Mode.DUPLICA) }
        connect(pin = true)
        val service = Cast.service!!

        // audio: arriva alla TV anche con il telefono muto
        val audio = context.getSystemService(AudioManager::class.java)
        assertEquals(1, audio.getStreamVolume(AudioManager.STREAM_MUSIC))
        val tone = tone()
        waitFor("audio catturato") { service.audio!!.peak > 3000 }
        tone.release()

        // i tasti volume comandano la TV e il telefono resta al minimo
        val loud = Cast.session!!.volume()
        ui.executeShellCommand("input keyevent KEYCODE_VOLUME_DOWN")
        waitFor("volume TV abbassato") { Cast.session!!.volume() < loud }
        waitFor("volume telefono al minimo") { audio.getStreamVolume(AudioManager.STREAM_MUSIC) == 1 }
        val low = Cast.session!!.volume()
        ui.executeShellCommand("input keyevent KEYCODE_VOLUME_UP")
        waitFor("volume TV alzato") { Cast.session!!.volume() > low }

        // telefono nero: la cattura non lo vede, neanche dopo una rotazione
        waitFor("schermo catturato") { lit(service.renderer!!.lastProbe) }
        main { service.setBlack(true) }
        SystemClock.sleep(1000)
        assertTrue(Cast.state.value.black)
        val before = service.renderer!!.lastProbe
        instrumentation.uiAutomation.setRotation(UiAutomation.ROTATION_FREEZE_90)
        SystemClock.sleep(3000)
        repeat(5) { Runtime.getRuntime().gc() } // il disegno non deve dipendere da memoria liberabile
        SystemClock.sleep(1000)
        dump("nero")
        val after = service.renderer!!.lastProbe
        assertTrue("nessuna immagine nuova", after !== before)
        assertTrue("il telefono nero finisce sulla TV", lit(after))
        val right = after.filterIndexed { i, _ -> i / 4 % 64 == 60 }.toByteArray()
        assertTrue("dopo la rotazione l'immagine non riempie lo schermo", lit(right))
        main { service.setBlack(false) }

        // controprova: una normale finestra nera invece si vede
        overlay(Color.BLACK, null)
        waitFor("finestra normale catturata") { !lit(service.renderer!!.lastProbe) }

        // "video" 16:9 al centro con bande nere: la TV lo riceve a tutto schermo
        overlay(Color.BLACK, Color.rgb(220, 120, 0))
        waitFor("schermo intero automatico") { service.renderer!!.fill }
        SystemClock.sleep(1000)
        dump("video")

        // caduta del collegamento: si riprende da sola e senza PIN
        Cast.session!!.disconnect()
        waitFor("riconnessione") { Cast.state.value.phase == Phase.RECONNECTING }
        waitFor("di nuovo in onda") { Cast.state.value.phase == Phase.LIVE && Cast.session != null }

        val stopped = SystemClock.uptimeMillis()
        main { Cast.stop() }
        assertTrue("disconnessione lenta", SystemClock.uptimeMillis() - stopped < 500)
        waitFor("volume ripristinato") { audio.getStreamVolume(AudioManager.STREAM_MUSIC) == 7 }
    }

    /** App che mostra i video solo in verticale: sulla TV deve arrivare il video a tutto schermo. */
    @Test fun c_videoInVerticale() {
        main { Cast.setMode(Mode.DUPLICA) }
        connect(pin = false)
        val renderer = Cast.service!!.renderer!!
        main {
            val width = windows().maximumWindowMetrics.bounds.width()
            val root = FrameLayout(context).apply { setBackgroundColor(Color.WHITE) }
            val video = VideoView(context).apply {
                setVideoURI(Uri.parse("http://10.0.2.2:8000/video.webm"))
                start()
            }
            root.addView(video, FrameLayout.LayoutParams(width, width * 9 / 16, Gravity.TOP).apply { topMargin = 500 })
            root.addView(TextView(context).apply { text = "Titolo e commenti\n".repeat(12); textSize = 20f },
                FrameLayout.LayoutParams(width, LayoutParams.WRAP_CONTENT, Gravity.BOTTOM))
            val params = LayoutParams(LayoutParams.TYPE_APPLICATION_OVERLAY, LayoutParams.FLAG_NOT_FOCUSABLE)
            windows().addView(root, params)
            overlays += root
        }
        waitFor("video riconosciuto") { renderer.crop[3] < 0.5f }
        Cast.log("ritaglio ${renderer.crop.toList()} autoFill=${Cast.autoFill.value}")
        SystemClock.sleep(4000) // l'encoder software dell'emulatore è lento
        dump("verticale")
        val (_, _, w, h) = renderer.crop.toList()
        Cast.log("ritaglio dopo ${renderer.crop.toList()}")
        val screen = windows().maximumWindowMetrics.bounds
        assertEquals(16f / 9, w * screen.width() / (h * screen.height()), 0.05f)
        main { overlays.forEach { windows().removeView(it) }; overlays.clear() }
        waitFor("schermo intero di nuovo") { renderer.crop[3] == 1f }
    }

    @Test fun b_schermoEsterno() {
        main { Cast.setMode(Mode.ESTERNO) }
        connect(pin = false)
        val screen = Cast.service!!.screen!!
        main { screen.openUrl("http://10.0.2.2:8000/") }
        SystemClock.sleep(6000)
        dump("browser")
        main { screen.tap() } // il cursore è al centro, sul video
        waitFor("video a schermo intero") { screen.isFullscreen }
        waitFor("audio del video") { Cast.service!!.audio!!.peak > 1000 }
        SystemClock.sleep(2000)
        val corner = Cast.service!!.renderer!!.lastProbe.take(3).map { it.toInt() and 255 }
        assertTrue("sulla TV c'è ancora la pagina: $corner", corner != listOf(0x22, 0x33, 0x55))
        dump("browser-intero")
        main { screen.goBack() }
        waitFor("uscita da schermo intero") { !screen.isFullscreen }
    }

    /** Abbinamento vero dalle Impostazioni di Android, con il codice letto dallo schermo. */
    @Test fun d_abbinamentoDebugWireless() {
        ui.executeShellCommand("settings put global development_settings_enabled 1")
        context.startActivity(Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        waitFor("opzioni sviluppatore") { ui.hasObject(By.scrollable(true)) }
        UiScrollable(UiSelector().scrollable(true)).apply { maxSearchSwipes = 60 }.scrollTextIntoView("Wireless debugging")
        tap("Wireless debugging")
        waitFor("pagina debug wireless") { ui.hasObject(By.textContains("Use wireless debugging")) }
        ui.findObject(By.textContains("Use wireless debugging")).click()
        ui.wait(Until.hasObject(By.textContains("wireless debugging on this network")), 5000)
        waitFor("abbinamento con codice") { ui.hasObject(By.textContains("pairing code")) }
        ui.findObject(By.textContains("pairing code")).click()
        val digits = Pattern.compile("\\d{6}")
        waitFor("codice") { ui.hasObject(By.text(digits)) }
        val code = ui.findObject(By.text(digits)).text
        runBlocking { Adb.pairWith(code) }
        assertTrue(Adb.shell("id"), "uid=2000" in Adb.shell("id"))
        assertTrue(Adb.paired.value)
        // spento e riacceso dall'app da sola, come dopo un riavvio
        Adb.shutDown()
        ui.executeShellCommand("settings put global adb_wifi_enabled 0")
        SystemClock.sleep(3000)
        runBlocking { Adb.open() }
        assertTrue("uid=2000" in Adb.shell("id"))
        Adb.shutDown()
        waitFor("debug wireless spento") { Settings.Global.getInt(context.contentResolver, "adb_wifi_enabled", 1) == 0 }
        ui.pressHome()
    }

    /** Un'app qualunque sulla TV, anche con il telefono bloccato. */
    @Test fun e_tutteLeApp() {
        ui.executeShellCommand("locksettings set-pin 1111")
        try {
            main { Cast.setMode(Mode.ESTERNO) }
            connect(pin = false, consent = false)
            val service = Cast.service!!
            val apps = service.apps!!
            apps.startApp("com.android.settings")
            waitFor("app sulla TV") { lit(service.renderer!!.lastProbe) }
            SystemClock.sleep(2000)
            dump("app")
            val tone = tone()
            waitFor("audio delle app") { apps.peak > 3000 }
            tone.release()

            ui.executeShellCommand("input keyevent KEYCODE_SLEEP")
            waitFor("telefono bloccato") { context.getSystemService(KeyguardManager::class.java).isDeviceLocked }
            waitFor("schermo del telefono spento") {
                context.getSystemService(DisplayManager::class.java).getDisplay(Display.DEFAULT_DISPLAY).state != Display.STATE_ON
            }
            SystemClock.sleep(3000)
            val before = service.renderer!!.lastProbe
            apps.startApp("com.google.android.deskclock", restart = true)
            waitFor("altra app a telefono bloccato") {
                val now = service.renderer!!.lastProbe
                now.size == before.size && now.indices.count { abs(now[it] - before[it]) > 20 } > now.size / 10
            }
            SystemClock.sleep(2000)
            dump("bloccato")
            assertEquals(Phase.LIVE, Cast.state.value.phase)
        } finally {
            ui.executeShellCommand("input keyevent KEYCODE_WAKEUP")
            ui.executeShellCommand("locksettings clear --old 1111")
            ui.executeShellCommand("wm dismiss-keyguard")
        }
    }

    private fun connect(pin: Boolean, consent: Boolean = true) {
        tap("Aggiungi per IP")
        ui.wait(Until.findObject(By.clazz("android.widget.EditText")), 5000).text = "10.0.2.2:7000"
        tap("OK")
        if (pin) {
            waitFor("richiesta PIN") { Cast.state.value.phase == Phase.PIN }
            ui.wait(Until.findObject(By.clazz("android.widget.EditText")), 5000).text = "1234"
            tap("OK")
        }
        if (!consent) return waitFor("in onda") { Cast.state.value.phase == Phase.LIVE }
        waitFor("collegamento") { Cast.state.value.phase == Phase.CONSENT }
        val start = ui.wait(Until.findObject(By.text(Pattern.compile("(?i)start|start now|share screen"))), 15_000)
        if (start == null) {
            ui.dumpWindowHierarchy(File(out(), "consenso.xml"))
            error("finestra di consenso non trovata")
        }
        start.click()
        waitFor("in onda") { Cast.state.value.phase == Phase.LIVE }
    }

    private fun tap(text: String) {
        waitFor("pulsante $text") { ui.hasObject(By.text(text)) }
        ui.findObject(By.text(text)).click()
    }

    private fun main(block: () -> Unit) = instrumentation.runOnMainSync(block)

    private fun waitFor(what: String, condition: () -> Boolean) {
        clearDialogs()
        val end = SystemClock.uptimeMillis() + 30_000
        while (!condition()) {
            if (SystemClock.uptimeMillis() > end) {
                ui.takeScreenshot(File(out(), "errore.png"))
                error("timeout: $what - stato ${Cast.state.value}\n${Cast.logText().takeLast(4000)}")
            }
            SystemClock.sleep(50)
            if (SystemClock.uptimeMillis() % 40 < 4) clearDialogs()
        }
    }

    /** Avvisi di altre app sull'emulatore, e la conferma del debug wireless sulla rete. */
    private fun clearDialogs() {
        ui.findObject(By.text("Close app"))?.click()
        if (ui.hasObject(By.textContains("wireless debugging on this network"))) {
            ui.findObject(By.textContains("Always allow"))?.click()
            ui.findObject(By.text("Allow"))?.click()
        }
    }

    private fun out() = context.getExternalFilesDir(null)!!

    /** Un secondo del video H.264 inviato alla TV, da guardare con ffmpeg. */
    private fun dump(name: String) {
        val file = File(out(), "$name.h264").outputStream()
        Cast.frameTap = { synchronized(file) { file.write(it) } }
        Cast.service!!.requestKeyFrame()
        SystemClock.sleep(1500)
        Cast.frameTap = null
        synchronized(file) { file.close() }
    }

    private fun lit(rgba: ByteArray): Boolean =
        rgba.isNotEmpty() && rgba.indices.count { it % 4 != 3 && (rgba[it].toInt() and 255) > 60 } > rgba.size / 20

    private fun windows() = context.getSystemService(WindowManager::class.java)

    private fun overlay(background: Int, video: Int?) = main {
        val root = FrameLayout(context).apply { setBackgroundColor(background) }
        if (video != null) {
            val height = context.resources.displayMetrics.run { minOf(widthPixels, heightPixels) }
            val size = windows().maximumWindowMetrics.bounds.run { minOf(width(), height()) }.coerceAtLeast(height)
            root.addView(View(context).apply { setBackgroundColor(video) }, FrameLayout.LayoutParams(size * 16 / 9, size, Gravity.CENTER))
        }
        val params = LayoutParams(
            LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT, LayoutParams.TYPE_APPLICATION_OVERLAY,
            LayoutParams.FLAG_NOT_FOCUSABLE or LayoutParams.FLAG_LAYOUT_IN_SCREEN or LayoutParams.FLAG_LAYOUT_NO_LIMITS, PixelFormat.OPAQUE,
        ).apply {
            layoutInDisplayCutoutMode = LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
            fitInsetsTypes = 0
        }
        // come un vero lettore a schermo intero: nasconde le barre di sistema
        if (video != null) params.flags = params.flags and LayoutParams.FLAG_NOT_FOCUSABLE.inv()
        windows().addView(root, params)
        overlays += root
        if (video != null) root.post { root.windowInsetsController?.hide(WindowInsets.Type.systemBars()) }
    }

    private fun tone(): AudioTrack {
        val rate = 44_100
        val pcm = ShortArray(rate) { (sin(2 * PI * 440 * it / rate) * 16_000).toInt().toShort() }
        return AudioTrack.Builder()
            .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).build())
            .setAudioFormat(
                AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_16BIT).setSampleRate(rate)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build(),
            )
            .setTransferMode(AudioTrack.MODE_STATIC).setBufferSizeInBytes(pcm.size * 2).build().apply {
                write(pcm, 0, pcm.size)
                setLoopPoints(0, pcm.size, -1)
                play()
            }
    }
}
