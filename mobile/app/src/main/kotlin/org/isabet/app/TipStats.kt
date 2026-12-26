package org.isabet.app

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import org.isabet.app.camera.SiseRun
import org.isabet.app.camera.TipRun
import org.isabet.core.tip.AcquireDelay
import org.isabet.core.tip.BoxState
import org.isabet.core.tip.TipPlaceCheck

/**
 * Once a second, one log line (tag IsabetTip, "sum ...") with what the tip
 * chain and MediaPipe did in that second: runs and median times of sise, uc and
 * MediaPipe, the delivered camera fps, end-to-end latency (sensor timestamp to
 * tip result), how often the face was missing, and the phone's heat (thermal
 * status, headroom, battery temperature). For the phone measurements
 * (docs/notes/android-real-tip.md); called from several threads.
 */
class TipStats(private val context: Context, maxGapMs: Long) {
    private val lock = Any()
    private val siseMs = ArrayList<Double>()
    private val sisePrep = ArrayList<Double>()
    private val ucMs = ArrayList<Double>()
    private val ucPrep = ArrayList<Double>()
    private val tipE2e = ArrayList<Double>()
    private val boxAge = ArrayList<Double>()
    private val mpMs = ArrayList<Double>()
    private var frames = 0
    private var bottles = 0
    private var ucRuns = 0
    private var ucNoBox = 0
    private var tips = 0
    private var passed = 0
    private var farFromEye = 0
    private val held = HashMap<String, Int>()
    private val acquire = AcquireDelay(maxGapMs)
    /** Passed tips against sise's later box of the same moment (one 60 fps frame). */
    private val place = TipPlaceCheck(17_000_000, 0.1)
    private var placeOk = 0
    private var placeBad = 0
    /** Capture times of the passed tips in the window, ms since the first frame seen. */
    private val passT = ArrayList<Double>()
    private var t0Ns = Long.MIN_VALUE
    /** Camera frames by where the box stood (a share of time: one per frame). */
    private val boxTime = java.util.EnumMap<BoxState, Int>(BoxState::class.java)
    /** Session frames with a filtered tip paired, and with a tip reaching guidance (after the eye rule). */
    private var paired = 0
    private var guided = 0
    private val guidedT = ArrayList<Double>()
    /** Tip to nearer eye, mm, for every paired (filtered) tip. */
    private val eyeMm = ArrayList<Double>()
    private var pairTimeouts = 0L
    private var pairMaxHeld = 0
    /** Tip appeared -> first tip let through, ms, in the window. */
    private val acquireMs = ArrayList<Double>()
    private var faceFrames = 0
    private var faceMissing = 0
    private var windowStart = 0L
    private var lastFaceNs = Long.MIN_VALUE
    private var lostSinceNs = Long.MIN_VALUE
    /** Face losses that ended in the window, ms each. */
    private val losses = ArrayList<Double>()
    private val power = context.getSystemService(PowerManager::class.java)

    fun onFrame() = synchronized(lock) { frames++ }

    fun onBoxState(s: BoxState) = synchronized(lock) { boxTime.merge(s, 1, Int::plus); Unit }

    /** A session frame: a filtered tip was paired with it, it reached guidance, its distance to the eye. */
    fun onGuidance(tNs: Long, paired: Boolean, guided: Boolean, eyeMm: Double?) = synchronized(lock) {
        if (t0Ns == Long.MIN_VALUE) t0Ns = tNs
        if (paired) {
            this.paired++
            eyeMm?.let(this.eyeMm::add)
        }
        if (guided) {
            this.guided++
            guidedT.add((tNs - t0Ns) / 1e6)
        }
    }

    /** The pairing queue's totals so far (session thread). */
    fun onPairQueue(timedOut: Long, maxHeld: Int) = synchronized(lock) {
        pairTimeouts = timedOut
        pairMaxHeld = maxHeld
    }

    fun onSise(r: SiseRun) = synchronized(lock) {
        siseMs.add(r.runMs); sisePrep.add(r.prepMs)
        if (r.bottle != null) {
            bottles++
            val (ok, bad) = place.onBox(r.tNs, r.bottle)
            placeOk += ok; placeBad += bad
        }
    }

    /** [passed]: the safety filter let the tip through; else [reason] why not. */
    fun onTip(r: TipRun, passed: Boolean, reason: String) = synchronized(lock) {
        if (t0Ns == Long.MIN_VALUE) t0Ns = r.tNs
        if (passed && r.tip != null) {
            place.onTip(r.tNs, r.tip)
            passT.add((r.tNs - t0Ns) / 1e6)
        }
        if (passed) this.passed++ else if (r.tip != null && reason.isNotEmpty()) held.merge(reason, 1, Int::plus)
        acquire.offer(r.tNs, r.tip != null, passed)?.let(acquireMs::add)
        if (r.bottle == null) {
            ucNoBox++
            return@synchronized
        }
        ucRuns++
        ucMs.add(r.runMs); ucPrep.add(r.prepMs)
        r.boxFrameNs?.let { boxAge.add((r.tNs - it) / 1e6) }
        if (r.tip != null) {
            tips++
            tipE2e.add((r.doneNs - r.tNs) / 1e6)
        }
    }

    /** The session dropped a model tip as far from the eyes. */
    fun onTipFarFromEye() = synchronized(lock) { farFromEye++ }

    /** A MediaPipe result: [face] found or not, for the frame at [tNs]. */
    fun onFace(tNs: Long, face: Boolean, ms: Double) = synchronized(lock) {
        faceFrames++
        mpMs.add(ms)
        if (face) {
            if (lostSinceNs != Long.MIN_VALUE) losses.add((tNs - lostSinceNs) / 1e6)
            lostSinceNs = Long.MIN_VALUE
            lastFaceNs = tNs
        } else {
            faceMissing++
            if (lostSinceNs == Long.MIN_VALUE) lostSinceNs = if (lastFaceNs == Long.MIN_VALUE) tNs else lastFaceNs
        }
    }

    /** Logs and starts a new window once a second has passed. */
    fun maybeLog() {
        val now = SystemClock.elapsedRealtime()
        val line = synchronized(lock) {
            if (windowStart == 0L) windowStart = now
            val dt = now - windowStart
            if (dt < 1000) return
            val s = "sum dt_ms=$dt fps=%.1f mp=%d mp_ms=%s sise=%d sise_ms=%s sise_prep=%s bottle=%d uc=%d uc_ms=%s uc_prep=%s ".format(
                frames * 1000.0 / dt, faceFrames, med(mpMs), siseMs.size, med(siseMs), med(sisePrep), bottles, ucRuns, med(ucMs), med(ucPrep),
            ) + "uc_nobox=%d tips=%d passed=%d held=%s far_from_eye=%d paired=%d guided=%d pair_timeouts=%d pair_max_held=%d box_time=%s place_ok=%d place_bad=%d acquire_ms=%s e2e_ms=%s e2e_p90=%s box_age_ms=%s face_missing=%d/%d losses_ms=%s".format(
                ucNoBox, tips, passed, held.entries.joinToString(",") { "${it.key.replace(' ', '_')}:${it.value}" }, farFromEye, paired, guided, pairTimeouts, pairMaxHeld,
                boxTime.entries.joinToString(",") { "${it.key.name.lowercase()}:${it.value}" }, placeOk, placeBad, acquireMs.joinToString(",") { "%.0f".format(it) }, med(tipE2e), p90(tipE2e), med(boxAge), faceMissing, faceFrames, losses.joinToString(",") { "%.0f".format(it) },
            )
            // Every value of the window, for medians and p95s over a whole test (tag IsabetTipRaw).
            raw = "raw sise=${csv(siseMs)} sise_prep=${csv(sisePrep)} uc=${csv(ucMs)} uc_prep=${csv(ucPrep)} " +
                "mp=${csv(mpMs)} box_age=${csv(boxAge)} e2e=${csv(tipE2e)} pass_t=${csv(passT)} guided_t=${csv(guidedT)} eye_mm=${csv(eyeMm)}"
            listOf(siseMs, sisePrep, ucMs, ucPrep, tipE2e, boxAge, mpMs, losses).forEach { it.clear() }
            frames = 0; bottles = 0; ucRuns = 0; ucNoBox = 0; tips = 0; faceFrames = 0; faceMissing = 0
            passed = 0; farFromEye = 0; held.clear(); acquireMs.clear(); passT.clear(); placeOk = 0; placeBad = 0
            boxTime.clear(); paired = 0; guided = 0; guidedT.clear(); eyeMm.clear()
            windowStart = now
            s
        }
        Log.i(TAG, "$line ${heat()}")
        Log.i(RAW_TAG, raw)
    }

    private var raw = ""

    private fun csv(v: List<Double>) = v.joinToString(",") { "%.1f".format(it) }

    private fun heat(): String {
        val battery = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
            ?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, Int.MIN_VALUE)?.takeIf { it != Int.MIN_VALUE }
        return "thermal=%d headroom=%.2f battery_c=%s".format(
            power.currentThermalStatus, power.getThermalHeadroom(0), battery?.let { "%.1f".format(it / 10.0) } ?: "?",
        )
    }

    private fun med(v: List<Double>) = if (v.isEmpty()) "-" else "%.1f".format(v.sorted()[v.size / 2])
    private fun p90(v: List<Double>) = if (v.isEmpty()) "-" else "%.1f".format(v.sorted()[minOf(v.size - 1, (v.size * 0.9).toInt())])

    companion object {
        const val TAG = "IsabetTip"
        const val RAW_TAG = "IsabetTipRaw"
    }
}
