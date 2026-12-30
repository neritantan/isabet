package org.isabet.app

import android.graphics.PointF
import android.os.Bundle
import android.os.SystemClock
import android.util.Log
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import androidx.activity.ComponentActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import kotlinx.serialization.json.jsonPrimitive
import org.isabet.app.ui.FrameGeometry
import org.isabet.app.ui.GuidanceScreen
import org.isabet.app.ui.GuidePage
import org.isabet.app.ui.AfterDropPage
import org.isabet.app.ui.AskPage
import org.isabet.app.ui.CarePage
import org.isabet.app.ui.MedicinePage
import org.isabet.app.ui.MedicinesPage
import org.isabet.app.ui.OpeningView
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
import org.isabet.core.Box
import org.isabet.core.SharedFiles
import org.isabet.core.plan.DayMark
import org.isabet.core.plan.Dose
import org.isabet.core.plan.Eye
import org.isabet.core.plan.MedicineAnswers
import org.isabet.core.plan.MedicineText
import org.isabet.core.plan.PastDrop
import org.isabet.core.plan.PastList
import org.isabet.core.plan.PlanBook
import org.isabet.core.plan.PlanEye
import org.isabet.core.plan.PlanQuestions
import org.isabet.core.plan.PlanText
import org.isabet.core.plan.Today
import org.isabet.core.ui.AimLook
import org.isabet.core.ui.Backdrop
import org.isabet.core.ui.ResultText
import org.isabet.core.ui.Screen
import org.isabet.core.ui.ScreenModel
import org.isabet.core.ui.Spoken
import org.isabet.core.ui.TipMove
import org.isabet.core.ui.VisionState
import org.isabet.core.ui.Warnings
import java.time.DayOfWeek
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZoneId

/**
 * Debug only: every screen of the modern app with fake data, no camera, no
 * models; the camera block shows the design's scene drawing. One screen per
 * launch, for screenshots:
 * `adb shell am start -n org.isabet.app.modern/org.isabet.app.GalleryActivity --es screen F07`
 * (F01..F11, D1 the camera found the drop, V1 vision mode, V2 the same with a drop, N1 neutral aim, N2 aim face lost, W:<alert id> a warning).
 * The screens around the session: see [SHELL]. A tap goes to the next one.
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
        val tab = when {
            v is TodayPage || v is WelcomePage -> Tab.TODAY
            v is CarePage -> Tab.CARE
            else -> null
        }
        val tabs = tab?.let { t -> TabBar(this) { next() }.apply { select(t) } }
        root.addView(LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(v, LinearLayout.LayoutParams(-1, 0, 1f))
            if (tabs != null) addView(tabs, LinearLayout.LayoutParams(-1, -2))
        })
        // a tap anywhere outside the buttons: the next screen
        root.setOnClickListener { index = (index + 1) % NAMES.size; show() }
        ViewCompat.setOnApplyWindowInsetsListener(root) { _, insets ->
            val b = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            tabs?.setInsets(b.bottom, b.left, b.right)
            val below = if (tabs == null) b.bottom else 0
            when (v) {
                is GuidanceScreen -> v.setInsets(b.top, b.bottom, b.left, b.right)
                is OpeningView -> v.setInsets(b.top, below, b.left, b.right)
                is Page -> v.setInsets(b.top, below, b.left, b.right)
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
        fun place(id: String, scene: String = "F04", g: FrameGeometry = FrameGeometry(390, 441, false)) =
            guidance(scene, ScreenModel(Screen.PLACE, id, Warnings.backdrop(id), icon = Warnings.ICON[id], ovalDashed = id == "FACE_NOT_VISIBLE"), g)
        return when {
            name == "F01" -> OpeningView(this, texts) { next() }
            name == "F02" -> guidance("F02", ScreenModel(Screen.PREPARE, "LOOK_STRAIGHT", lav, drops = 3))
            name == "F03" -> guidance("F03", ScreenModel(Screen.PREPARE, "TOO_FAR", lav, icon = Warnings.ICON["TOO_FAR"], ovalDashed = true, drops = 3))
            name == "F04" -> place("TILT_HEAD_BACK")
            name == "F05" -> place("BOTTLE_NOT_VISIBLE", "F05")
            name == "F06" -> place("FACE_NOT_VISIBLE", "F06")
            name == "F07" -> guidance("F07", ScreenModel(Screen.AIM, "TIP_NOT_OVER_EYE", lav, look = AimLook.NOT_ALIGNED, targetEye = 'r', dial = 276.0 to 82.0, arrow = 4, move = TipMove.LEFT),
                eye.copy(tipCentre = pt(305f, 258f), tipTop = 150f))
            name == "F08" -> guidance("F08", ScreenModel(Screen.AIM, "TIP_TOO_CLOSE", Backdrop.PEACH, look = AimLook.TOO_CLOSE, targetEye = 'r', arrow = 6), eye.copy(tipTop = 150f))
            name == "F09" -> guidance("F09", ScreenModel(Screen.AIM, null, lav, look = AimLook.ALIGNED, targetEye = 'r'), eye.copy(tipTop = 150f))
            name == "F10" -> guidance(null, ScreenModel(Screen.COUNTDOWN, "CLOSE_EYE_GENTLY", lav, icon = Warnings.ICON["CLOSE_EYE_GENTLY"], secondsLeft = 7, arcsLeft = 7))
            name == "F11" -> guidance(null, ScreenModel(Screen.TIME_UP, "TIME_UP", Backdrop.MINT, icon = Warnings.ICON["TIME_UP"]))
            name == "D1" -> guidance(null, ScreenModel(Screen.COUNTDOWN, null, Backdrop.MINT, icon = Warnings.ICON["CLOSE_EYE_GENTLY"], secondsLeft = 10, arcsLeft = 10, dropSeen = true))
            name == "V1" || name == "V2" -> vision(drop = name == "V2")
            name == "N1" -> guidance("F07", ScreenModel(Screen.AIM, null, lav, look = AimLook.NEUTRAL, targetEye = 'r'), eye)
            name == "N2" -> guidance("F06", ScreenModel(Screen.AIM, "FACE_NOT_VISIBLE", lav, icon = Warnings.ICON["FACE_NOT_VISIBLE"], look = AimLook.FACE_LOST, ovalDashed = true))
            name == "N3" -> guidance(null, ScreenModel(Screen.COUNTDOWN, "DONT_SQUEEZE_EYE", lav, icon = Warnings.ICON["DONT_SQUEEZE_EYE"], secondsLeft = 4, arcsLeft = 4))
            name.startsWith("W:") -> place(name.removePrefix("W:"))
            name in SHELL -> shell(name)
            else -> OpeningView(this, texts) { next() }
        }
    }

    /** The screens around the session, with an invented plan on Wednesday 2027-01-06. */
    private fun shell(name: String): View {
        fun at(time: String) = LocalDateTime.parse("2027-01-06T$time").atZone(ZoneId.of("Europe/Istanbul"))
        val times = listOf("09:00", "15:00", "21:00").map(LocalTime::parse)
        fun plan(eye: PlanEye, medicine: String? = null) = PlanBook().add(MedicineAnswers(medicine, eye, times = times), at("08:00").toLocalDateTime(), "a")
        fun PlanBook.done(time: String, eye: Eye = Eye.RIGHT) = at(time).let { markDone(Dose("a", eye, it.toLocalDateTime()), it.toInstant()).dropAt(it.toInstant()) }
        fun today(b: PlanBook, time: String) = TodayPage(this, { next() }, { next() }).apply { show(Today.of(b, at(time)), at(time).toLocalDate()) }
        return when (name) {
            "T1" -> today(plan(PlanEye.RIGHT), "09:00")
            "T2" -> today(plan(PlanEye.LEFT, "Blue bottle"), "15:25")
            "T3" -> today(plan(PlanEye.RIGHT, "Blue bottle").done("09:00").done("15:00"), "18:45")
            "T4" -> today(plan(PlanEye.RIGHT).done("09:00").done("15:00").done("21:00"), "21:05")
            "P0" -> WelcomePage(this, texts, { next() }, { next() })
            in PLAN -> QuestionPage(this, questions(name), voice.text(questions(name).spoken), { next() }, { next() })
            "PA" -> AskPage(this, voice.text(Spoken.PLAN_ANOTHER), getString(R.string.plan_another_no), getString(R.string.plan_another_yes), { next() }, { next() })
            "A1", "A2", "A3" -> AfterDropPage(this, texts).apply {
                showCloud(if (name == "A2") ResultText.Cloud.QUEUED else ResultText.Cloud.SAVED)
                when (name) {
                    "A1" -> done(true, "Next: 21:00") { next() }
                    "A2" -> done(true, "Next: tomorrow 09:00") { next() }
                    else -> ask(voice.text(Spoken.MARK_DONE), "Right eye, 21:00", { next() }, { next() })
                }
            }
            "G1", "G2", "G3", "G4" -> Spoken.GUIDE[name[1] - '1'].let { GuidePage(this, it, voice.text(it), { next() }, { next() }) }
            "C1", "C2", "C3", "C4" -> {
                val from = LocalDateTime.parse("2027-01-04T08:00")
                var b = PlanBook().add(MedicineAnswers("Blue bottle", PlanEye.RIGHT, times = times, length = 11), from, "a")
                for (t in listOf("04T09:00", "04T15:00", "04T21:00", "05T09:00", "06T09:00", "06T15:00")) b = b.markDone(Dose("a", Eye.RIGHT, LocalDateTime.parse("2027-01-$t")), at("16:00").toInstant())
                if (name == "C2") b = PlanBook(b.medicines, b.done.filterKeys { it.at.toString() != "2027-01-06T09:00" })
                val now = at("16:00")
                fun drop(time: String, eye: Eye?, closed: Long?) = PastDrop(at(time).toInstant(), eye, 1, closed)
                val past = PastList(listOf(drop("15:02", Eye.RIGHT, 10), drop("09:04", null, null), PastDrop(at("09:04").minusDays(1).toInstant(), Eye.RIGHT, 2, 9)), fresh = false)
                when (name) {
                    "C1" -> CarePage(this, b, now, { next() }, { next() }) { next() }.apply { show(past, asking = false); showRead(true, reading = false) }
                    "C2" -> TodayDosesPage(this, b.dosesOn(now.toLocalDate(), now.toLocalDateTime())) { next() }
                    "C3" -> PastPage(this, now) { next() }.apply { show(past, asking = false) }
                    else -> WeekPage(this, DayMark.week(b, now.plusDays(1)), now.plusDays(1).toLocalDate()) { next() }
                }
            }
            "M1", "M2", "M3" -> {
                val now = at("08:30").toLocalDateTime()
                val b = PlanBook().add(MedicineAnswers("Blue bottle", PlanEye.RIGHT, times = times, length = 9), now, "a").add(MedicineAnswers(eye = PlanEye.BOTH, times = times.take(1)), now, "b")
                val m = b.current.first()
                when (name) {
                    "M1" -> MedicinesPage(this, b, now, { next() }, { next() }, { next() })
                    "M2" -> MedicinePage(this, b, m, now, { next() }, { next() }, { next() })
                    else -> AskPage(this, MedicineText.removeQuestion(m.answers), getString(R.string.medicine_keep), getString(R.string.medicine_remove_yes), { next() }, { next() })
                }
            }
            else -> AskPage(this, PlanText.early(Dose("a", Eye.RIGHT, at("21:00").toLocalDateTime()), at("15:40").toInstant(), at("18:45")),
                getString(R.string.early_yes), getString(R.string.early_no), { next() }, { next() })
        }
    }

    private val voice by lazy { Voice(this) }

    /** The plan's questions, stopped at [name]'s. */
    private fun questions(name: String) = PlanQuestions(if (name == "P3b") MedicineAnswers(times = listOf(LocalTime.NOON), days = setOf(DayOfWeek.MONDAY, DayOfWeek.THURSDAY)) else null).apply {
        val steps = PLAN.indexOf(name)
        if (steps > 0) name("Blue bottle")
        if (steps > 1) eye(PlanEye.RIGHT)
        if (name == "P3b") return@apply chooseDays()
        if (steps > 3) everyDay()
        if (steps > 4) { count(2); countChosen(); timeChosen() }
        if (steps > 5) { timeChosen(); timeChosen() }
    }

    /** Vision mode over the scene, with invented places that follow the drawing's face. */
    private fun vision(drop: Boolean): View {
        val seen = VisionState()
        val s = GuidanceScreen(this, SvgScene(this, "gallery/F09scene.svg"), texts, seen, mirror = false) {}
        val points = FloatArray(2 * VisionState.MAX_POINTS)
        fun put(i: Int, x: Double, y: Double) { points[2 * i] = (x / 390).toFloat(); points[2 * i + 1] = ((y - 80) / 441).toFloat() }
        for (i in 0 until VisionState.MAX_POINTS) { // sunflower seeds
            val r = Math.sqrt((i + 0.5) / VisionState.MAX_POINTS)
            put(i, 195 + 100 * r * Math.cos(i * 2.39996), 320 + 150 * r * Math.sin(i * 2.39996))
        }
        fun eye(around: IntArray, iris: IntArray, cx: Double) {
            around.forEachIndexed { k, i -> (2 * Math.PI * k / around.size).let { put(i, cx + 28 * Math.cos(it), 322 + 12 * Math.sin(it)) } }
            put(iris[0], cx, 322.0)
            for (k in 0..3) put(iris[k + 1], cx + 11 * Math.cos(k * Math.PI / 2), 322 + 11 * Math.sin(k * Math.PI / 2))
        }
        // the lines' points: [n] lines from the [from]th on, whose points lie at f(0), f(1), ...
        fun line(from: Int, n: Int, f: (Int) -> Pair<Double, Double>) {
            for (k in 0..n) f(k).let { put(VisionState.FACE_LINES[if (k < n) 2 * (from + k) else 2 * (from + n) - 1], it.first, it.second) }
        }
        fun round(from: Int, n: Int, cx: Double, cy: Double, rx: Double, ry: Double, start: Double, turn: Int) =
            line(from, n) { k -> (start + turn * 2 * Math.PI * k / n).let { cx + rx * Math.cos(it) to cy + ry * Math.sin(it) } }
        round(0, 36, 195.0, 328.0, 104.0, 156.0, -Math.PI / 2, -1)
        for ((i, side) in listOf(143.0 to -1, 247.0 to 1).withIndex()) for ((j, up) in listOf(0, 9).withIndex()) {
            line(36 + 8 * i + 4 * j, 4) { k -> side.first + side.second * (32 - 16.0 * k) to 300.0 - up - k * (4 - k) * 2 }
        }
        round(52, 20, 195.0, 446.0, 36.0, 14.0, 0.0, 1)
        round(72, 20, 195.0, 446.0, 28.0, 4.0, 0.0, 1)
        eye(VisionState.LEFT_EYE, VisionState.LEFT_IRIS, 143.0)
        eye(VisionState.RIGHT_EYE, VisionState.RIGHT_IRIS, 247.0)
        val feed = object : Runnable {
            override fun run() {
                if (!s.isAttachedToWindow) return
                val now = SystemClock.elapsedRealtimeNanos()
                seen.face(points, 0.93f, 0.96f, 31.4, now)
                seen.tips(Box(243.0, 170.0, 251.0, 178.0, 0.88, "tip"), Box(218.0, 14.0, 276.0, 172.0, 0.94, "bottle"), now, 390, 441)
                seen.frame(now)
                s.postDelayed(this, 50)
            }
        }
        s.post {
            s.show(ScreenModel(Screen.AIM, null, Backdrop.LAVENDER, look = AimLook.ALIGNED, targetEye = 'r'), FrameGeometry(390, 441, false))
            s.vision = true
            feed.run()
            if (drop) SystemClock.elapsedRealtimeNanos().let { seen.drop(it, it + 640_000_000) }
        }
        return s
    }

    companion object {
        /** The plan's questions: name, eye, days, which days, how often, a time, how long. */
        private val PLAN = listOf("P1", "P2", "P3", "P3b", "P4", "P5", "P6")

        /**
         * T1 a dose is due, T2 late, T3 the wait, T4 the day is done, T5 before its time;
         * P0 the opening screen without a plan, P1..P6 the questions, PA another one;
         * M1 my medicines, M2 one of them, M3 taking it out;
         * A1, A2 after a drop, A3 when the app cannot say whether the dose was done;
         * C1 my eye care, C2 today's doses, C3 past drops without a connection, C4 this week;
         * G1..G4 the guide.
         */
        val SHELL = listOf("T1", "T2", "T3", "T4", "T5", "P0") + PLAN + listOf("PA", "M1", "M2", "M3", "A1", "A2", "A3", "C1", "C2", "C3", "C4", "G1", "G2", "G3", "G4")
        val NAMES = listOf("F01", "F02", "F03", "F04", "F05", "F06", "F07", "F08", "F09", "F10", "F11", "D1", "V1", "V2", "N1", "N2", "N3") +
            Warnings.ICON.keys.map { "W:$it" } + SHELL
    }
}
