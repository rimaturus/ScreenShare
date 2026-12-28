package com.rimaturus.screenshare

import android.annotation.SuppressLint
import android.app.Presentation
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.ImageDecoder
import android.graphics.drawable.GradientDrawable
import android.graphics.pdf.PdfRenderer
import android.net.Uri
import android.os.Bundle
import android.os.SystemClock
import android.view.Display
import android.view.Gravity
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.TextView
import android.widget.VideoView
import org.json.JSONObject

/** Quello che si vede sulla TV in modalità "Schermo esterno": browser, foto, video o PDF, comandati dal telefono. */
@SuppressLint("SetJavaScriptEnabled", "SetTextI18n")
class TvScreen(context: Context, display: Display) : Presentation(context, display) {
    private val root by lazy { FrameLayout(getContext()).apply { setBackgroundColor(Color.BLACK) } }
    private val content by lazy { FrameLayout(getContext()) }
    private val cursor by lazy {
        View(getContext()).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(0xCCFFFFFF.toInt())
                setStroke(4, 0xCC000000.toInt())
            }
        }
    }
    private var web: WebView? = null
    private var video: VideoView? = null
    private var fullscreen: WebChromeClient.CustomViewCallback? = null
    private var pdf: PdfRenderer? = null
    private var page = 0
    private var x = TV_WIDTH / 2f
    private var y = TV_HEIGHT / 2f

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        root.addView(content, MATCH_PARENT, MATCH_PARENT)
        root.addView(cursor, 28, 28)
        cursor.visibility = View.GONE
        setContentView(root)
        show(TextView(context).apply {
            text = "ScreenShare\n\nScegli dal telefono cosa aprire"
            textSize = 28f
            gravity = Gravity.CENTER
            setTextColor(Color.LTGRAY)
        })
    }

    private fun show(view: View) {
        video?.stopPlayback()
        video = null
        pdf?.close()
        pdf = null
        web?.destroy()
        web = null
        fullscreen = null
        cursor.visibility = View.GONE
        content.removeAllViews()
        content.addView(view, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT, Gravity.CENTER))
    }

    fun openUrl(text: String) {
        val url = toUrl(text)
        web?.let { return it.loadUrl(url) }
        val view = WebView(context)
        show(view)
        web = view
        cursor.visibility = View.VISIBLE
        moveCursor(0f, 0f)
        view.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            mediaPlaybackRequiresUserGesture = false
            useWideViewPort = true
            loadWithOverviewMode = true
            mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
            allowContentAccess = false
            // sito in versione desktop, adatta a uno schermo grande
            userAgentString = userAgentString.replace(Regex("\\(Linux; Android[^)]*\\)"), "(X11; Linux x86_64)")
                .replace("Version/4.0 ", "").replace(" Mobile", "")
        }
        view.webViewClient = object : WebViewClient() {
            // solo pagine web: niente intent:// o altre app
            override fun shouldOverrideUrlLoading(v: WebView, r: WebResourceRequest) = r.url.scheme !in setOf("https", "http")
            override fun onPageFinished(v: WebView, url: String) = v.evaluateJavascript(AUTO_FULLSCREEN, null)
        }
        view.webChromeClient = object : WebChromeClient() {
            override fun onShowCustomView(v: View, callback: CustomViewCallback) {
                fullscreen = callback
                view.visibility = View.GONE
                content.addView(v, MATCH_PARENT, MATCH_PARENT)
                cursor.visibility = View.GONE
            }
            override fun onHideCustomView() {
                fullscreen = null
                while (content.childCount > 1) content.removeViewAt(1)
                view.visibility = View.VISIBLE
                cursor.visibility = View.VISIBLE
            }
        }
        view.loadUrl(url)
    }

    /** Foto, video o PDF scelto sul telefono. Restituisce un messaggio se non si può aprire. */
    fun openFile(uri: Uri): String? = try {
        val type = context.contentResolver.getType(uri).orEmpty()
        when {
            type.startsWith("image/") -> show(ImageView(context).apply {
                setImageBitmap(ImageDecoder.decodeBitmap(ImageDecoder.createSource(context.contentResolver, uri)) { d, info, _ ->
                    val scale = maxOf(info.size.width / TV_WIDTH, info.size.height / TV_HEIGHT, 1)
                    d.setTargetSampleSize(scale)
                })
            })
            type.startsWith("video/") -> {
                val view = VideoView(context)
                show(view)
                video = view
                view.setOnErrorListener { _, what, extra -> Cast.log("video: errore $what/$extra"); true }
                view.setVideoURI(uri)
                view.start()
            }
            type == "application/pdf" -> {
                val image = ImageView(context)
                show(image)
                pdf = PdfRenderer(context.contentResolver.openFileDescriptor(uri, "r")!!)
                page = 0
                drawPage()
            }
            else -> error("formato non supportato ($type)")
        }
        null
    } catch (e: Exception) {
        Cast.log("apertura file: $e")
        "Non riesco ad aprire il file: ${e.message}"
    }

    private fun drawPage() {
        val document = pdf ?: return
        document.openPage(page).use { p ->
            val scale = minOf(TV_WIDTH / p.width.toFloat(), TV_HEIGHT / p.height.toFloat())
            val bitmap = Bitmap.createBitmap((p.width * scale).toInt(), (p.height * scale).toInt(), Bitmap.Config.ARGB_8888)
            bitmap.eraseColor(Color.WHITE)
            p.render(bitmap, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
            (content.getChildAt(0) as ImageView).setImageBitmap(bitmap)
        }
    }

    val isFullscreen get() = fullscreen != null

    // --- comandi dal telefono ---

    fun moveCursor(dx: Float, dy: Float) {
        x = (x + dx).coerceIn(0f, TV_WIDTH - 1f)
        y = (y + dy).coerceIn(0f, TV_HEIGHT - 1f)
        cursor.translationX = x - 14
        cursor.translationY = y - 14
        web?.dispatchGenericMotionEvent(event(MotionEvent.ACTION_HOVER_MOVE, InputDevice.SOURCE_MOUSE))
    }

    fun tap() {
        val start = SystemClock.uptimeMillis()
        root.dispatchTouchEvent(event(MotionEvent.ACTION_DOWN, InputDevice.SOURCE_TOUCHSCREEN, start))
        root.postDelayed({ root.dispatchTouchEvent(event(MotionEvent.ACTION_UP, InputDevice.SOURCE_TOUCHSCREEN, start)) }, 50)
    }

    fun scroll(amount: Float) {
        web?.dispatchGenericMotionEvent(event(MotionEvent.ACTION_SCROLL, InputDevice.SOURCE_MOUSE, scroll = amount))
    }

    private fun event(action: Int, source: Int, down: Long = SystemClock.uptimeMillis(), scroll: Float = 0f): MotionEvent {
        val pointer = MotionEvent.PointerProperties().apply {
            toolType = if (source == InputDevice.SOURCE_MOUSE) MotionEvent.TOOL_TYPE_MOUSE else MotionEvent.TOOL_TYPE_FINGER
        }
        val coords = MotionEvent.PointerCoords().apply {
            x = this@TvScreen.x; y = this@TvScreen.y; pressure = 1f; size = 1f
            setAxisValue(MotionEvent.AXIS_VSCROLL, scroll)
        }
        return MotionEvent.obtain(
            down, SystemClock.uptimeMillis(), action, 1, arrayOf(pointer), arrayOf(coords), 0, 0, 1f, 1f, 0, 0, source, 0,
        )
    }

    fun type(text: String) {
        web?.evaluateJavascript("document.execCommand('insertText', false, ${JSONObject.quote(text)})", null)
    }

    fun enter() {
        for (action in intArrayOf(KeyEvent.ACTION_DOWN, KeyEvent.ACTION_UP))
            web?.dispatchKeyEvent(KeyEvent(action, KeyEvent.KEYCODE_ENTER))
    }

    fun goBack() {
        fullscreen?.let { return it.onCustomViewHidden() }
        web?.let { if (it.canGoBack()) it.goBack() }
    }

    fun playPause() {
        video?.let { if (it.isPlaying) it.pause() else it.start() }
        web?.evaluateJavascript("(()=>{const v=$MAIN_VIDEO; if(v) v.paused ? v.play() : v.pause()})()", null)
    }

    /** Avanti o indietro: 10 secondi nei video, una pagina nei PDF. */
    fun skip(direction: Int) {
        video?.let { it.seekTo((it.currentPosition + direction * 10_000).coerceAtLeast(0)) }
        web?.evaluateJavascript("(()=>{const v=$MAIN_VIDEO; if(v) v.currentTime += ${direction * 10}})()", null)
        pdf?.let {
            page = (page + direction).coerceIn(0, it.pageCount - 1)
            drawPage()
        }
    }

    fun close() {
        show(View(context))
        dismiss()
    }

    private companion object {
        const val MAIN_VIDEO = "[...document.querySelectorAll('video')].sort((a,b)=>b.clientWidth-a.clientWidth)[0]"

        // un video avviato con un tocco (non le anteprime mute) va da solo a schermo intero
        const val AUTO_FULLSCREEN = """
            if (!window.__screenshare) {
              window.__screenshare = true;
              document.addEventListener('playing', e => {
                const v = e.target;
                if (v.muted || document.fullscreenElement || v.clientWidth < 300 || v.__done === v.currentSrc) return;
                v.requestFullscreen().then(() => { v.__done = v.currentSrc }).catch(() => {});
              }, true);
            }"""
    }
}

/** Indirizzo così com'è, oppure ricerca. */
fun toUrl(text: String): String {
    val t = text.trim()
    return when {
        t.startsWith("https://") || t.startsWith("http://") -> t
        ' ' !in t && '.' in t -> "https://$t"
        else -> "https://duckduckgo.com/?q=" + java.net.URLEncoder.encode(t, "UTF-8")
    }
}
