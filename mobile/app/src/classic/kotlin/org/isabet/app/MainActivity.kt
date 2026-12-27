package org.isabet.app

import android.graphics.Color
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import androidx.camera.core.Preview
import androidx.camera.view.PreviewView
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import org.isabet.core.Box
import org.isabet.core.SessionResult
import org.isabet.core.UploadStatus
import org.isabet.core.UploadStatusText
import java.util.ArrayDeque

/**
 * "İsabet Test" (flavor classic, org.isabet.app): the technical screen, the
 * debug app. Over the preview: eye outlines, iris centres, the bottle box and
 * the tip ([OverlayView]). When the face is lost, the eyes vanish and "face not
 * visible" shows after [FACE_STALE_NS]. A bottom bar, clear of the system bars
 * and the camera cutout, shows the state, the alert text being spoken, fps and
 * MediaPipe time; the DAMLA button sends DROP. At RESULT a plain text screen
 * shows the result and the upload line, and "Yeniden başla" starts over.
 */
class MainActivity : GuidanceActivity() {
    private lateinit var preview: PreviewView
    private lateinit var overlay: OverlayView
    private lateinit var status: TextView
    private lateinit var camera: FrameLayout
    private lateinit var resultScreen: LinearLayout
    private lateinit var resultText: TextView
    private val recent = ArrayDeque<Pair<Long, Double>>() // (result time ns, mp ms), last 1 s

    override val previewSurface: Preview.SurfaceProvider get() = preview.surfaceProvider
    override val drawMs: Double get() = overlay.lastDrawMs

    override fun createUi(): View {
        preview = PreviewView(this).apply { scaleType = PreviewView.ScaleType.FIT_CENTER }
        overlay = OverlayView(this, FACE_STALE_NS)
        status = TextView(this).apply {
            setTextColor(Color.WHITE)
            setBackgroundColor(0xB3000000.toInt()) // 70% black: readable on light and dark
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            typeface = android.graphics.Typeface.MONOSPACE
        }
        val dropButton = Button(this).apply {
            text = "DAMLA"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 32f)
            setOnClickListener { pressDrop() }
        }
        val bottom = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(0xB3000000.toInt())
            addView(dropButton, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, (96 * resources.displayMetrics.density).toInt()))
            addView(status)
        }
        camera = FrameLayout(this).also {
            it.addView(preview)
            it.addView(overlay)
            it.addView(bottom, FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM,
            ))
        }
        resultText = TextView(this).apply {
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 22f)
            typeface = android.graphics.Typeface.MONOSPACE
        }
        resultScreen = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setBackgroundColor(Color.BLACK)
            visibility = View.GONE
            addView(resultText)
            addView(Button(context).apply {
                text = "Yeniden başla"
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 24f)
                setOnClickListener {
                    startSession()
                    resultScreen.visibility = View.GONE
                    camera.visibility = View.VISIBLE
                }
            })
        }
        val root = FrameLayout(this).also {
            it.addView(camera)
            it.addView(resultScreen)
        }
        // Edge to edge (targetSdk 35+): keep the status text off the system bars and the cutout.
        val pad = (12 * resources.displayMetrics.density).toInt()
        ViewCompat.setOnApplyWindowInsetsListener(root) { _, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            status.setPadding(pad + bars.left, pad, pad + bars.right, pad + bars.bottom)
            resultScreen.setPadding(pad + bars.left, pad + bars.top, pad + bars.right, pad + bars.bottom)
            insets
        }
        return root
    }

    override fun onCameraFrameUi(tNs: Long) = overlay.tick(tNs)

    override fun onTipUi(safe: Box?, bottle: Box?, tNs: Long, w: Int, h: Int) = overlay.showTip(safe, bottle, tNs, w, h)

    override fun onSessionFrame(f: FaceFrame, run: GuidanceRun, out: GuidanceRun.Out) {
        val now = android.os.SystemClock.elapsedRealtimeNanos()
        val alertText = voiceAt(out.m.tMs)?.let { run.text(it) } ?: "-"
        val text = synchronized(recent) {
            recent.addLast(now to f.mediapipeMs)
            while (now - recent.first().first > 1_000_000_000L) recent.removeFirst()
            val ms = recent.map { it.second }.sorted()
            "${out.state}\n$alertText\n" +
                "%s  %s  MP %d Hz %.1f ms  tip %s%s".format(
                    pipeline?.delegate ?: "?", cameraMode, recent.size, ms[ms.size / 2], if (out.tip != null) "yes" else "no",
                    if (tipProblem.isEmpty()) "" else "\n$tipProblem",
                )
        }
        overlay.show(f)
        if (out.state != org.isabet.core.GuidanceState.RESULT) status.post { status.text = text }
    }

    override fun onSessionResult(res: SessionResult, run: GuidanceRun) {
        status.post { showResult(res) }
    }

    override fun onUpload(status: UploadStatus) {
        UploadStatusText.tr(status)?.let { line -> resultText.append("\n$line\n") }
    }

    private fun showResult(res: SessionResult) {
        resultText.text = buildString {
            appendLine("SONUÇ")
            appendLine()
            appendLine("eye: ${res.eye}")
            appendLine("drop_count: ${res.dropCount}")
            appendLine("eye_closed_s: ${res.eyeClosedS?.let { "%.1f".format(it) } ?: "null"}")
            appendLine("calibration_verified: ${res.calibrationVerified}")
        }
        camera.visibility = View.GONE
        resultScreen.visibility = View.VISIBLE
    }
}
