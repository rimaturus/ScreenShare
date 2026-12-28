package com.rimaturus.screenshare

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Color
import android.graphics.PixelFormat
import android.view.GestureDetector
import android.view.Gravity
import android.view.MotionEvent
import android.view.SurfaceControl
import android.view.View
import android.view.WindowManager
import android.view.WindowManager.LayoutParams
import android.widget.TextView
import org.lsposed.hiddenapibypass.HiddenApiBypass

/**
 * Telefono nero (su AMOLED = pixel spenti) mentre la TV continua a vedere lo schermo vero.
 * La finestra è marcata "salta screenshot" (API nascosta, senza permessi): SurfaceFlinger la mostra solo sul
 * telefono e la esclude dalla cattura. Doppio tocco per tornare.
 */
@SuppressLint("ClickableViewAccessibility", "SetTextI18n")
class BlackScreen(context: Context, onDismiss: () -> Unit) {
    private val manager = context.getSystemService(WindowManager::class.java)
    private val taps = GestureDetector(context, object : GestureDetector.SimpleOnGestureListener() {
        override fun onDown(e: MotionEvent) = true
        override fun onDoubleTap(e: MotionEvent): Boolean { onDismiss(); return true }
    })
    private val view = TextView(context).apply {
        text = "Doppio tocco per riaccendere"
        gravity = Gravity.CENTER
        setTextColor(Color.GRAY)
        setBackgroundColor(Color.BLACK)
        setOnTouchListener { _, e -> taps.onTouchEvent(e) }
        viewTreeObserver.addOnDrawListener { if (!hideFromCapture(this)) dimInstead() }
        postDelayed({ text = "" }, 3000)
    }
    private val params = LayoutParams(
        LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT, LayoutParams.TYPE_APPLICATION_OVERLAY,
        LayoutParams.FLAG_NOT_FOCUSABLE or LayoutParams.FLAG_LAYOUT_IN_SCREEN or LayoutParams.FLAG_LAYOUT_NO_LIMITS,
        PixelFormat.TRANSLUCENT,
    ).apply {
        layoutInDisplayCutoutMode = LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
        fitInsetsTypes = 0 // copre anche le zone delle barre di sistema
    }

    init { manager.addView(view, params) }

    fun remove() = manager.removeView(view)

    private fun hideFromCapture(view: View): Boolean = try {
        val root = View::class.java.getMethod("getViewRootImpl").invoke(view)!!
        val surface = root.javaClass.getMethod("getSurfaceControl").invoke(root) as SurfaceControl
        SurfaceControl.Transaction().use { t ->
            t.javaClass.getMethod("setSkipScreenshot", SurfaceControl::class.java, Boolean::class.javaPrimitiveType)
                .invoke(t, surface, true)
            t.apply()
        }
        true
    } catch (e: ReflectiveOperationException) {
        Cast.log("telefono nero non disponibile, uso la luminosità minima: $e")
        false
    }

    /** Ripiego: finestra trasparente e luminosità al minimo. */
    private fun dimInstead() {
        if (params.screenBrightness == 0f) return
        params.screenBrightness = 0f
        view.setBackgroundColor(Color.TRANSPARENT)
        view.post { runCatching { manager.updateViewLayout(view, params) } }
    }

    private companion object {
        init {
            HiddenApiBypass.addHiddenApiExemptions("Landroid/view/View;", "Landroid/view/ViewRootImpl;", "Landroid/view/SurfaceControl\$Transaction;")
        }
    }
}
