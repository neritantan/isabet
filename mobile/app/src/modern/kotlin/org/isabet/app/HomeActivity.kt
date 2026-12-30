package org.isabet.app

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.View
import android.widget.FrameLayout
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import kotlinx.serialization.json.jsonPrimitive
import org.isabet.app.ui.AskPage
import org.isabet.app.ui.OpeningView
import org.isabet.app.ui.Page
import org.isabet.app.ui.TodayPage
import org.isabet.app.ui.UiTexts
import org.isabet.core.SharedFiles
import org.isabet.core.plan.Dose
import org.isabet.core.plan.PlanText
import org.isabet.core.plan.Today
import org.isabet.core.plan.Today.Companion.dose

/**
 * The modern app outside a session: what is next today, and everything around it. No
 * camera and no models here; Start opens [MainActivity], which is one session and comes
 * back here. Without a plan it is the opening screen, as the app was before it had plans.
 *
 * Today is worked out from the phone's clock each time it shows: on return to the app, at
 * every new minute and when the clock or the time zone is changed.
 */
class HomeActivity : ComponentActivity() {
    private lateinit var root: FrameLayout
    private lateinit var texts: UiTexts
    private val main = Handler(Looper.getMainLooper())
    private val plans get() = Plans.get(this)
    private var insets = IntArray(4)

    /** What Back does here; null: it leaves the app. */
    private var back: (() -> Unit)? = null
    private val onBack = object : OnBackPressedCallback(false) {
        override fun handleOnBackPressed() { back?.invoke() }
    }

    /** Today is what shows. */
    private var today: TodayPage? = null
    private var opening = false

    private val minute = object : Runnable {
        override fun run() {
            refresh()
            nextMinute()
        }
    }
    private val clockChanged = object : BroadcastReceiver() {
        override fun onReceive(c: Context, i: Intent) {
            main.removeCallbacks(minute)
            minute.run()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val language = SharedFiles.rules(GuidanceActivity.RULES_OVERRIDE).getValue("language").jsonPrimitive.content
        texts = UiTexts(this, language, SharedFiles.alerts())
        root = FrameLayout(this)
        ViewCompat.setOnApplyWindowInsetsListener(root) { _, i ->
            val b = i.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout() or WindowInsetsCompat.Type.ime())
            insets = intArrayOf(b.top, b.bottom, b.left, b.right)
            for (n in 0 until root.childCount) pad(root.getChildAt(n))
            i
        }
        setContentView(root)
        onBackPressedDispatcher.addCallback(this, onBack)
        showToday()
    }

    override fun onStart() {
        super.onStart()
        ResultUploader.get(this).start() // no session now: kept results may go
        registerReceiver(clockChanged, IntentFilter().apply {
            addAction(Intent.ACTION_TIME_CHANGED)
            addAction(Intent.ACTION_TIMEZONE_CHANGED)
        })
    }

    override fun onResume() {
        super.onResume()
        refresh()
        nextMinute()
    }

    override fun onPause() {
        super.onPause()
        main.removeCallbacks(minute)
    }

    override fun onStop() {
        super.onStop()
        unregisterReceiver(clockChanged)
    }

    private fun nextMinute() {
        main.removeCallbacks(minute)
        main.postDelayed(minute, 60_000 - Plans.now().toInstant().toEpochMilli() % 60_000 + 20)
    }

    private fun pad(v: View) {
        val (t, b, l, r) = insets
        when (v) {
            is Page -> v.setInsets(t, b, l, r)
            is OpeningView -> v.setInsets(t, b, l, r)
        }
    }

    private fun show(v: View, onBack: (() -> Unit)?) {
        today = v as? TodayPage
        opening = v is OpeningView
        back = onBack
        this.onBack.isEnabled = onBack != null
        root.removeAllViews()
        pad(v)
        root.addView(v)
    }

    // ---- Today ----

    private fun showToday() {
        val now = Plans.now()
        when (val t = Today.of(plans.book, now)) {
            Today.NoPlan -> show(OpeningView(this, texts) { start(null) }, null)
            else -> show(TodayPage(this, onStart = { startDue() }, onEarly = { askEarly() }).also { it.show(t, now.toLocalDate()) }, null)
        }
    }

    /** Works Today out again, if it shows. */
    private fun refresh() {
        val now = Plans.now()
        val t = Today.of(plans.book, now)
        val page = today
        when {
            page != null && t != Today.NoPlan -> page.show(t, now.toLocalDate())
            page != null || opening && t != Today.NoPlan -> showToday()
        }
    }

    private fun startDue() = start(Today.of(plans.book, Plans.now()).dose()?.dose)

    /** Before its time: says when the next drop is and when the last one was, and asks. */
    private fun askEarly() {
        val now = Plans.now()
        val t = Today.of(plans.book, now)
        if (t is Today.Due) return startDue() // its time has just come
        val dose = t.dose()?.dose
        val question = PlanText.early(dose ?: (t as? Today.Over)?.next?.dose, plans.book.lastDrop, now)
        show(AskPage(this, question, getString(R.string.early_yes), getString(R.string.early_no), onYes = { showToday(); start(dose) }, onNo = { showToday() })) { showToday() }
    }

    private fun start(dose: Dose?) {
        ResultUploader.get(this).quiet = true // no network during the session
        startActivity(SessionIntent.make(this, dose))
    }
}
