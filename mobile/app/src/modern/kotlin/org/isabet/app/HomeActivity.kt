package org.isabet.app

import android.Manifest
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.View
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import kotlinx.serialization.json.jsonPrimitive
import org.isabet.app.ui.AskPage
import org.isabet.app.ui.CarePage
import org.isabet.app.ui.CareTopic
import org.isabet.app.ui.GuidePage
import org.isabet.app.ui.MedicinePage
import org.isabet.app.ui.MedicinesPage
import org.isabet.app.ui.Page
import org.isabet.app.ui.PastPage
import org.isabet.app.ui.QuestionPage
import org.isabet.app.ui.Tab
import org.isabet.app.ui.TabBar
import org.isabet.app.ui.TodayDosesPage
import org.isabet.app.ui.TodayPage
import org.isabet.app.ui.UiTexts
import org.isabet.app.ui.WeekPage
import org.isabet.app.ui.WelcomePage
import org.isabet.core.SharedFiles
import org.isabet.core.plan.DayMark
import org.isabet.core.plan.Dose
import org.isabet.core.plan.Medicine
import org.isabet.core.plan.MedicineText
import org.isabet.core.plan.PastList
import org.isabet.core.plan.PlanQuestions
import org.isabet.core.plan.PlanText
import org.isabet.core.plan.Today
import org.isabet.core.plan.Today.Companion.dose
import org.isabet.core.ui.Spoken
import java.io.IOException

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
    private lateinit var tabs: TabBar
    private lateinit var texts: UiTexts
    private lateinit var voice: Voice
    private lateinit var reader: ReadAloud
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

    /** For a page made from the plan and the clock: shows it anew, and what it was made from. */
    private var again: (() -> Unit)? = null
    private var madeFrom: Any? = null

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
        voice = Voice(this)
        reader = ReadAloud(this) { (root.getChildAt(0) as? CarePage)?.let(::showRead) }
        root = FrameLayout(this)
        tabs = TabBar(this) { if (it == Tab.TODAY) showToday() else showCare() }
        val all = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(root, LinearLayout.LayoutParams(-1, 0, 1f))
            addView(tabs, LinearLayout.LayoutParams(-1, -2))
        }
        ViewCompat.setOnApplyWindowInsetsListener(all) { _, i ->
            val b = i.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout() or WindowInsetsCompat.Type.ime())
            insets = intArrayOf(b.top, b.bottom, b.left, b.right)
            pad()
            i
        }
        setContentView(all)
        onBackPressedDispatcher.addCallback(this, onBack)
        if (guideSeen.exists() || plans.book.medicines.isNotEmpty()) showToday() else firstGuide()
    }

    override fun onStart() {
        super.onStart()
        ResultUploader.get(this).start() // no session now: kept results may go
        DoseAlarm.sessionEnds(this)
        DoseAlarm.clear(this)
        if (root.getChildAt(0) is CarePage) reader.connect()
        registerReceiver(clockChanged, IntentFilter().apply {
            addAction(Intent.ACTION_TIME_CHANGED)
            addAction(Intent.ACTION_TIMEZONE_CHANGED)
        })
    }

    /** A tap on the notification opens Today, whatever showed. */
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        if (intent.action == DoseAlarm.ACTION_TODAY) showToday()
    }

    override fun onResume() {
        super.onResume()
        refresh()
        nextMinute()
    }

    override fun onPause() {
        super.onPause()
        voice.stop()
        reader.stop()
        main.removeCallbacks(minute)
    }

    override fun onStop() {
        super.onStop()
        reader.release() // nothing of it stays during a session
        unregisterReceiver(clockChanged)
    }

    private fun nextMinute() {
        main.removeCallbacks(minute)
        main.postDelayed(minute, 60_000 - Plans.now().toInstant().toEpochMilli() % 60_000 + 20)
    }

    /** Keeps the page and the tabs clear of the system bars and the keyboard. */
    private fun pad() {
        val (t, below, l, r) = insets
        tabs.setInsets(below, l, r)
        val b = if (tabs.visibility == View.VISIBLE) 0 else below
        (root.getChildAt(0) as? Page)?.setInsets(t, b, l, r)
    }

    /** [tab]: the page is the first one of this tab; the others take the whole screen. */
    private fun show(v: View, tab: Tab? = null, onBack: (() -> Unit)?) {
        voice.stop()
        reader.stop()
        today = v as? TodayPage
        opening = v is WelcomePage
        again = null
        back = onBack
        this.onBack.isEnabled = onBack != null
        tabs.visibility = if (tab == null) View.GONE else View.VISIBLE
        tab?.let(tabs::select)
        root.removeAllViews()
        root.addView(v)
        pad()
    }

    /** [show] for a page of doses: [refresh] makes it anew once they are others. */
    private fun showDoses(v: View, onBack: () -> Unit, tab: Tab? = null, again: () -> Unit) {
        show(v, tab, onBack)
        this.again = again
        madeFrom = doses()
    }

    /** Today's doses and the week, as they are now. */
    private fun doses(): Any = Plans.now().let { now ->
        plans.book.dosesOn(now.toLocalDate(), now.toLocalDateTime()) to DayMark.week(plans.book, now)
    }

    // ---- the guide ----

    /** Kept out of backups: another phone, another first time. */
    private val guideSeen get() = noBackupFilesDir.resolve("guide_seen")

    /** At the first start, before the plan: its last Next goes on to the plan's questions, Skip to the opening screen. */
    private fun firstGuide() = guide(0, onFirstBack = null) { skipped ->
        try { guideSeen.createNewFile() } catch (_: IOException) {} // no room: it shows once more
        if (skipped) showToday() else ask(PlanQuestions(), null) { showToday() }
    }

    private fun guide(card: Int, onFirstBack: (() -> Unit)?, leave: (skipped: Boolean) -> Unit) {
        val say = Spoken.GUIDE.getOrNull(card) ?: return leave(false)
        show(GuidePage(this, say, voice.text(say), onNext = { guide(card + 1, onFirstBack, leave) }, onSkip = { leave(true) }),
            onBack = if (card == 0) onFirstBack else ({ guide(card - 1, onFirstBack, leave) }))
        voice.say(say)
    }

    // ---- Today ----

    private fun showToday() {
        val now = Plans.now()
        when (val t = Today.of(plans.book, now)) {
            Today.NoPlan -> show(WelcomePage(this, texts, onStart = { start(null) }, onPlan = { ask(PlanQuestions(), null) { showToday() } }), Tab.TODAY, null)
            else -> show(TodayPage(this, onStart = { startDue() }, onEarly = { askEarly() }).also { it.show(t, now.toLocalDate()) }, Tab.TODAY, null)
        }
    }

    /** Works Today, or a page of doses, out again if it shows. */
    private fun refresh() {
        again?.let { if (doses() != madeFrom) it() }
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
        show(AskPage(this, question, getString(R.string.early_yes), getString(R.string.early_no), onMain = { showToday(); start(dose) }, onOther = { showToday() })) { showToday() }
    }

    // ---- My eye care ----

    /** The past list as far as it is known, and whether the server is still being asked. */
    private var past = PastList(emptyList(), fresh = false)
    private var asking = false

    private fun showCare() {
        val page = CarePage(this, plans.book, Plans.now(), onRead = { read() }, onGuide = { guide(0, onFirstBack = { showCare() }) { showCare() } }) { topic ->
            when (topic) {
                CareTopic.TODAY -> showTodayDoses()
                CareTopic.MEDICINES -> showMedicines()
                CareTopic.PAST -> showPast()
                CareTopic.WEEK -> showWeek()
            }
        }
        page.show(past, asking)
        showDoses(page, onBack = { showToday() }, Tab.CARE) { showCare() }
        showRead(page)
        reader.connect()
        askPast()
    }

    private fun showRead(page: CarePage) = page.showRead(when (reader.state) {
        ReadAloud.State.UNKNOWN -> null
        ReadAloud.State.READY -> true
        ReadAloud.State.NONE -> false
    }, reader.reading)

    /** "Read to me", and the same button stops it. */
    private fun read() {
        if (reader.reading) return reader.stop()
        reader.read((root.getChildAt(0) as? CarePage)?.words() ?: return)
    }

    /** Asks for the past list; the page that shows when the answer comes gets it. */
    private fun askPast() {
        if (asking) return
        asking = true
        var answers = 0
        ResultUploader.get(this).pastDrops { l ->
            answers++
            if (answers == 2) asking = false
            if (answers == 2 || l.drops.isNotEmpty()) past = l
            when (val v = root.getChildAt(0)) {
                is CarePage -> v.show(past, asking)
                is PastPage -> v.show(past, asking)
            }
        }
    }

    private fun showPast() {
        val page = PastPage(this, Plans.now()) { showCare() }
        page.show(past, asking)
        show(page) { showCare() }
    }

    private fun showTodayDoses() {
        val now = Plans.now().toLocalDateTime()
        showDoses(TodayDosesPage(this, plans.book.dosesOn(now.toLocalDate(), now)) { showCare() }, onBack = { showCare() }) { showTodayDoses() }
    }

    private fun showWeek() {
        val now = Plans.now()
        showDoses(WeekPage(this, DayMark.week(plans.book, now), now.toLocalDate()) { showCare() }, onBack = { showCare() }) { showWeek() }
    }

    // ---- the plan ----

    /** The questions for a new medicine, or for a change to [id]; [leave]: Back on the first one. */
    private fun ask(q: PlanQuestions, id: String?, leave: () -> Unit) {
        if (q.step == PlanQuestions.Step.FINISHED) return finished(q, id)
        fun go() = ask(q, id, leave)
        show(QuestionPage(this, q, voice.text(q.spoken), go = { go() }, leave = leave)) { if (q.back()) go() else leave() }
        voice.say(q.spoken)
    }

    /** Saves at once, so nothing is lost if the app is closed at "Add another?". */
    private fun finished(q: PlanQuestions, id: String?) {
        val answers = q.answers ?: return showToday()
        val now = Plans.now().toLocalDateTime()
        val saved = plans.update { if (id == null) it.add(answers, now) else it.change(id, answers, now) }
        if (!saved) Toast.makeText(this, R.string.plan_not_saved, Toast.LENGTH_LONG).show()
        if (id != null) return showMedicines()
        val done = {
            showToday()
            askToNotify()
        }
        show(AskPage(this, voice.text(q.spoken), getString(R.string.plan_another_no), getString(R.string.plan_another_yes),
            onMain = done, onOther = { ask(PlanQuestions(), null) { done() } })) { done() }
        voice.say(q.spoken)
    }

    /** Once a plan is saved, not over its last question. Refused: the app works the same, and Android asks no third time. */
    private fun askToNotify() {
        val permission = Manifest.permission.POST_NOTIFICATIONS
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && checkSelfPermission(permission) != PackageManager.PERMISSION_GRANTED) requestPermissions(arrayOf(permission), 0)
    }

    private fun showMedicines() {
        show(MedicinesPage(this, plans.book, Plans.now().toLocalDateTime(), onOpen = { showMedicine(it) },
            onAdd = { ask(PlanQuestions(), null) { showMedicines() } }, onBack = { showCare() })) { showCare() }
    }

    private fun showMedicine(m: Medicine) {
        show(MedicinePage(this, plans.book, m, Plans.now().toLocalDateTime(), onChange = { ask(PlanQuestions(m.answers), m.id) { showMedicine(m) } },
            onRemove = { askRemove(m) }, onBack = { showMedicines() })) { showMedicines() }
    }

    /** The second step of taking a medicine out: says which one, and keeping it is the large button. */
    private fun askRemove(m: Medicine) {
        show(AskPage(this, MedicineText.removeQuestion(m.answers), getString(R.string.medicine_keep), getString(R.string.medicine_remove_yes),
            onMain = { showMedicine(m) },
            onOther = { plans.update { it.remove(m.id, Plans.now().toLocalDateTime()) }; showMedicines() })) { showMedicine(m) }
    }

    // ---- the session ----

    private fun start(dose: Dose?) {
        voice.stop()
        reader.release()
        ResultUploader.get(this).quiet = true // no network during the session
        startActivity(SessionIntent.make(this, dose))
    }
}
