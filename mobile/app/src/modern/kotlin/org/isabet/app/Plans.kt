package org.isabet.app

import android.content.Context
import android.content.Intent
import android.util.Log
import org.isabet.core.plan.Dose
import org.isabet.core.plan.Eye
import org.isabet.core.plan.PlanBook
import org.isabet.core.plan.PlanStore
import java.time.LocalDateTime
import java.time.ZonedDateTime

/**
 * The medicine plan of this phone: one per process, read once. In noBackupFilesDir, so it
 * is in no backup and no phone-to-phone copy; nothing here sends it anywhere. A plan that
 * cannot be read counts as none. Main thread only.
 */
class Plans private constructor(private val app: Context) {
    private val store = PlanStore(app.noBackupFilesDir.resolve("plan/plan.json")) { Log.w(TAG, it) }

    var book: PlanBook = store.load()
        private set

    /** Changes the plan and writes it down. False: only this run of the app knows the change. */
    fun update(change: (PlanBook) -> PlanBook): Boolean {
        book = change(book).pruned(now().toLocalDateTime())
        return store.save(book).also { DoseAlarm.set(app) }
    }

    companion object {
        private const val TAG = "IsabetPlan"

        /** The phone's clock and time zone as they are now. A var for the gallery and tests. */
        var now: () -> ZonedDateTime = { ZonedDateTime.now() }

        private var instance: Plans? = null

        fun get(context: Context): Plans = instance ?: Plans(context.applicationContext).also { instance = it }

        /** For tests: reads the file again. */
        fun forget() { instance = null }
    }
}

/** How [HomeActivity] starts a session, and for which dose. */
object SessionIntent {
    private const val FROM_HOME = "from_home"
    private const val MEDICINE = "dose_medicine"
    private const val EYE = "dose_eye"
    private const val AT = "dose_at"

    fun make(context: Context, dose: Dose?): Intent = Intent(context, MainActivity::class.java).apply {
        addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP)
        putExtra(FROM_HOME, true)
        if (dose != null) {
            putExtra(MEDICINE, dose.medicine)
            putExtra(EYE, dose.eye?.name)
            putExtra(AT, dose.at.toString())
        }
    }

    fun fromHome(i: Intent): Boolean = i.getBooleanExtra(FROM_HOME, false)

    fun dose(i: Intent): Dose? = try {
        i.getStringExtra(MEDICINE)?.let { Dose(it, i.getStringExtra(EYE)?.let(Eye::valueOf), LocalDateTime.parse(i.getStringExtra(AT))) }
    } catch (_: Exception) {
        null
    }
}
