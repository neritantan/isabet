package org.isabet.app

import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import android.util.Log
import org.isabet.app.ui.Theme
import org.isabet.core.plan.Reminders
import java.time.Duration
import java.time.Instant

/**
 * "Time for your eye drop", when [Reminders] says so. Only the next one is ever set, as one
 * alarm of the phone: no service, no work in the background. It is set anew after every
 * change of the plan, a dose that is done, a session, a restart of the phone and a change of
 * its clock. The notification never names the medicine.
 *
 * Without the permission, or if the phone refuses, the app works the same.
 */
object DoseAlarm {
    private const val TAG = "IsabetAlarm"
    private const val CHANNEL = "doses"
    private const val ID = 1
    const val ACTION_REMIND = "org.isabet.app.REMIND"
    const val ACTION_TODAY = "org.isabet.app.TODAY"
    const val EXTRA_AT = "at"

    /** No reminder goes off this long after a session has begun. */
    private val SESSION: Duration = Duration.ofMinutes(10)

    /** A session is on the screen: nothing is shown. */
    var session = false
        private set

    /** Sets the next reminder in place of the one before, or none. */
    fun set(context: Context) = quietly("set") {
        val now = Plans.now()
        val after = now.toInstant().let { if (session) it.plus(SESSION) else it }
        val at = Reminders.next(Plans.get(context).book, now, after)
        val alarms = context.getSystemService(AlarmManager::class.java)
        val intent = PendingIntent.getBroadcast(
            context, 0, Intent(context, DoseAlarmReceiver::class.java).setAction(ACTION_REMIND).putExtra(EXTRA_AT, at?.toEpochMilli() ?: 0),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        when {
            at == null -> alarms.cancel(intent)
            Build.VERSION.SDK_INT < Build.VERSION_CODES.S || alarms.canScheduleExactAlarms() ->
                alarms.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at.toEpochMilli(), intent)
            else -> alarms.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at.toEpochMilli(), intent) // some minutes late
        }
    }

    /** From here to [sessionEnds] no notification comes, and one that shows is gone. */
    fun sessionBegins(context: Context) {
        session = true
        clear(context)
        set(context) // if the app is closed during the session, a later one is still set
    }

    fun sessionEnds(context: Context) {
        session = false
        set(context)
    }

    fun clear(context: Context) = quietly("clear") { context.getSystemService(NotificationManager::class.java).cancel(ID) }

    /** The alarm of [at] has gone off: shows it if a dose is still open, and sets the next one. */
    fun goesOff(context: Context, at: Instant) {
        if (!session && Reminders.isDue(Plans.get(context).book, at, Plans.now())) show(context)
        set(context)
    }

    private fun show(context: Context) = quietly("show") {
        val manager = context.getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(NotificationChannel(CHANNEL, context.getString(R.string.notify_channel), NotificationManager.IMPORTANCE_HIGH))
        val today = Intent(context, HomeActivity::class.java).setAction(ACTION_TODAY)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        manager.notify(ID, Notification.Builder(context, CHANNEL)
            .setSmallIcon(R.drawable.ic_notify)
            .setColor(Theme.NAVY)
            .setContentTitle(context.getString(R.string.notify_dose))
            .setCategory(Notification.CATEGORY_REMINDER)
            .setVisibility(Notification.VISIBILITY_PUBLIC) // it says nothing private
            .setAutoCancel(true)
            .setContentIntent(PendingIntent.getActivity(context, 0, today, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE))
            .build())
    }

    /** A phone that refuses an alarm or a notification must not close the app. */
    private inline fun quietly(what: String, f: () -> Unit) {
        try {
            f()
        } catch (e: Exception) {
            Log.w(TAG, "$what: ${e.javaClass.simpleName}")
        }
    }
}

/** The alarm itself, and what makes the phone forget or shift alarms: a restart, an update of the app, a new time or zone. */
class DoseAlarmReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == DoseAlarm.ACTION_REMIND) DoseAlarm.goesOff(context, Instant.ofEpochMilli(intent.getLongExtra(DoseAlarm.EXTRA_AT, 0)))
        else DoseAlarm.set(context)
    }
}
