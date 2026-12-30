package org.isabet.app

import android.graphics.PointF
import android.os.Bundle
import android.util.Log
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import androidx.activity.ComponentActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import kotlinx.serialization.json.jsonPrimitive
import org.isabet.app.ui.FrameGeometry
import org.isabet.app.ui.GuidanceScreen
import org.isabet.app.ui.OpeningView
import org.isabet.app.ui.ResultView
import org.isabet.app.ui.UiTexts
import org.isabet.core.EnteredEye
import org.isabet.core.SessionResult
import org.isabet.core.SharedFiles
import org.isabet.core.ui.AimLook
import org.isabet.core.ui.Backdrop
import org.isabet.core.ui.ResultText
import org.isabet.core.ui.Screen
import org.isabet.core.ui.ScreenModel
import org.isabet.core.ui.TipMove
import org.isabet.core.ui.Warnings

/**
 * Debug only: every screen of the modern app with fake data, no camera, no
 * models; the camera block shows the design's scene drawing. One screen per
 * launch, for screenshots:
 * `adb shell am start -n org.isabet.app.modern/org.isabet.app.GalleryActivity --es screen F07`
 * (F01..F15, D1 the camera found the drop, N1 neutral aim, N2 aim face lost, W:<alert id> a warning).
 * A tap goes to the next one.
 */
class GalleryActivity : ComponentActivity() {
    private lateinit var texts: UiTexts
    private lateinit var root: FrameLayout
    private var index = 0

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        val rules = SharedFiles.rules(GuidanceActivity.RULES_OVERRIDE)
        texts = UiTexts(this, rules.getValue("language").jsonPrimitive.content, SharedFiles.alerts())
        root = FrameLayout(this)
        setContentView(root)
        index = NAMES.indexOf(intent.getStringExtra("screen") ?: "F01").coerceAtLeast(0)
        show()
    }

    private fun show() {
        val name = NAMES[index]
        Log.i("IsabetGallery", "screen $name")
        root.removeAllViews()
        val v = build(name)
        v.setOnClickListener(null)
        root.addView(v)
        // a tap anywhere outside the buttons: the next screen
        root.setOnClickListener { index = (index + 1) % NAMES.size; show() }
        ViewCompat.setOnApplyWindowInsetsListener(root) { _, insets ->
            val b = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            when (v) {
                is GuidanceScreen -> v.setInsets(b.top, b.bottom, b.left, b.right)
                is ResultView -> v.setInsets(b.top, b.bottom, b.left, b.right)
                is OpeningView -> v.setInsets(b.top, b.bottom, b.left, b.right)
            }
            insets
        }
        root.requestApplyInsets()
    }

    private fun next() { index = (index + 1) % NAMES.size; show() }

    /** Scene points: the design's view box (0 80 390 441) less its top. */
    private fun pt(x: Float, y: Float) = PointF(x, y - 80f)

    private fun build(name: String): View {
        fun guidance(scene: String?, m: ScreenModel, g: FrameGeometry = FrameGeometry(390, 441, false)): View {
            val content = if (scene != null) SvgScene(this, "gallery/${scene}scene.svg") else View(this)
            val s = GuidanceScreen(this, content, texts) { Log.i("IsabetGallery", "DAMLA pressed") }
            s.post { s.show(m, g) }
            return s
        }
        val eye = FrameGeometry(390, 441, false, eye = pt(247f, 322f), eyeHalfW = 28.75f)
        val lav = Backdrop.LAVENDER
        fun place(id: String, scene: String = "F04", g: FrameGeometry = FrameGeometry(390, 441, false), ring: Char? = null) =
            guidance(scene, ScreenModel(Screen.PLACE, id, Warnings.backdrop(id), icon = Warnings.ICON[id], ovalDashed = id == "FACE_NOT_VISIBLE", ringEye = ring), g)
        fun result(eyeS: String, decision: String, closed: Double?, cloud: ResultText.Cloud?): View =
            ResultView(this, texts) { next() }.apply {
                show(SessionResult(eyeS, EnteredEye(null, decision), null, 1, closed, false, true), cloud)
            }
        return when {
            name == "F01" -> OpeningView(this, texts) { next() }
            name == "F02" -> guidance("F02", ScreenModel(Screen.PREPARE, "LOOK_STRAIGHT", lav, drops = 3))
            name == "F03" -> guidance("F03", ScreenModel(Screen.PREPARE, "TOO_FAR", lav, icon = Warnings.ICON["TOO_FAR"], ovalDashed = true, drops = 3))
            name == "F04" -> place("TILT_HEAD_BACK")
            name == "F05" -> place("BOTTLE_NOT_VISIBLE", "F05", eye, ring = 'r')
            name == "F06" -> place("FACE_NOT_VISIBLE", "F06")
            name == "F07" -> guidance("F07", ScreenModel(Screen.AIM, "TIP_NOT_OVER_EYE", lav, look = AimLook.NOT_ALIGNED, ringEye = 'r', dial = 276.0 to 82.0, arrow = 4, move = TipMove.LEFT),
                eye.copy(tipCentre = pt(305f, 258f), tipTop = 150f))
            name == "F08" -> guidance("F08", ScreenModel(Screen.AIM, "TIP_TOO_CLOSE", Backdrop.PEACH, look = AimLook.TOO_CLOSE, ringEye = 'r', arrow = 6), eye.copy(tipTop = 150f))
            name == "F09" -> guidance("F09", ScreenModel(Screen.AIM, null, Backdrop.MINT, look = AimLook.ALIGNED, ringEye = 'r'), eye.copy(tipTop = 150f))
            name == "F10" -> guidance(null, ScreenModel(Screen.COUNTDOWN, "CLOSE_EYE_GENTLY", lav, icon = Warnings.ICON["CLOSE_EYE_GENTLY"], secondsLeft = 7, arcsLeft = 7))
            name == "F11" -> guidance(null, ScreenModel(Screen.TIME_UP, "TIME_UP", Backdrop.MINT, icon = Warnings.ICON["TIME_UP"]))
            name == "F12" -> result("right", "yes", 10.2, ResultText.Cloud.SAVED)
            name == "F13" -> result("right", "unsure", 9.6, ResultText.Cloud.QUEUED)
            name == "F14" -> result("left", "no", 10.0, ResultText.Cloud.REJECTED)
            name == "F15" -> result("unknown", "unsure", null, null)
            name == "D1" -> guidance(null, ScreenModel(Screen.COUNTDOWN, null, Backdrop.MINT, icon = Warnings.ICON["CLOSE_EYE_GENTLY"], secondsLeft = 10, arcsLeft = 10, dropSeen = true))
            name == "N1" -> guidance("F07", ScreenModel(Screen.AIM, null, lav, look = AimLook.NEUTRAL, ringEye = 'r'), eye)
            name == "N2" -> guidance("F06", ScreenModel(Screen.AIM, "FACE_NOT_VISIBLE", lav, icon = Warnings.ICON["FACE_NOT_VISIBLE"], look = AimLook.FACE_LOST, ovalDashed = true))
            name == "N3" -> guidance(null, ScreenModel(Screen.COUNTDOWN, "DONT_SQUEEZE_EYE", lav, icon = Warnings.ICON["DONT_SQUEEZE_EYE"], secondsLeft = 4, arcsLeft = 4))
            name.startsWith("W:") -> place(name.removePrefix("W:"))
            else -> OpeningView(this, texts) { next() }
        }
    }

    companion object {
        val NAMES = listOf("F01", "F02", "F03", "F04", "F05", "F06", "F07", "F08", "F09", "F10", "F11", "F12", "F13", "F14", "F15", "D1", "N1", "N2", "N3") +
            Warnings.ICON.keys.map { "W:$it" }
    }
}
