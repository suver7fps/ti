package app.ti

import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZonedDateTime

/** Dates and times without Android classes, covered by ReminderTest. */
object Days {
    /** A day starts at 5 am: most shots are taken after midnight and belong to the evening before. */
    fun of(ms: Long, zone: ZoneId = ZoneId.systemDefault()): LocalDate =
        Instant.ofEpochMilli(ms).atZone(zone).toLocalDateTime().minusHours(5).toLocalDate()

    /** The first moment strictly after [now] when the clock shows [minutes] since midnight. */
    fun next(now: ZonedDateTime, minutes: Int): ZonedDateTime {
        fun on(day: LocalDate) = day.atTime(minutes / 60, minutes % 60).atZone(now.zone)
        return on(now.toLocalDate()).takeIf { it.isAfter(now) } ?: on(now.toLocalDate().plusDays(1))
    }
}

/**
 * The daily "take a selfie" notification. One exact alarm at a time: [ReminderReceiver] shows the notification and sets
 * the next one. Android drops alarms on reboot and force-stop, so [schedule] also runs on boot and on every app start.
 */
object Reminder {
    const val ACTION = "app.ti.REMIND"
    private const val CHANNEL = "reminder"
    private const val ID = 1

    private fun prefs(c: Context) = c.getSharedPreferences("ti", Context.MODE_PRIVATE)

    fun isOn(c: Context) = prefs(c).getBoolean("reminderOn", true)

    /** Minutes since midnight. */
    fun time(c: Context) = prefs(c).getInt("reminderAt", 21 * 60)

    fun set(c: Context, on: Boolean = isOn(c), time: Int = time(c)) {
        prefs(c).edit().putBoolean("reminderOn", on).putInt("reminderAt", time).apply()
        if (!on) dismiss(c)
        schedule(c)
    }

    fun schedule(c: Context) {
        val alarms = c.getSystemService(AlarmManager::class.java)
        val pending = PendingIntent.getBroadcast(
            c, 0, Intent(c, ReminderReceiver::class.java).setAction(ACTION),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        if (!isOn(c)) { alarms.cancel(pending); return }
        val at = Days.next(ZonedDateTime.now(), time(c)).toInstant().toEpochMilli()
        if (Build.VERSION.SDK_INT < 31 || alarms.canScheduleExactAlarms()) {
            alarms.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pending)
        } else {
            alarms.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pending)
        }
    }

    /** Called at the chosen time. Silent if today's photo is already there. */
    fun remind(c: Context) {
        if (!isOn(c)) return
        val last = Storage.photos().lastOrNull()?.let { Storage.dateOf(it).time }
        if (last != null && Days.of(last) == Days.of(System.currentTimeMillis())) {
            android.util.Log.i("ti", "reminder skipped: already shot today")
            return
        }
        createChannel(c)
        // CLEAR_TOP: straight to the camera, whichever screen was open
        val open = Intent(c, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        val n = Notification.Builder(c, CHANNEL)
            .setSmallIcon(R.drawable.ic_reminder)
            .setContentTitle("Время для селфи")
            .setContentText("Сними сегодняшний кадр")
            .setCategory(Notification.CATEGORY_REMINDER)
            .setContentIntent(PendingIntent.getActivity(c, 0, open, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE))
            .setAutoCancel(true)
            .build()
        manager(c).notify(ID, n)
        android.util.Log.i("ti", "reminder shown, allowed=${allowed(c)}")
    }

    fun dismiss(c: Context) = manager(c).cancel(ID)

    /** False if notifications are off in the system settings, for the whole app or for this channel. */
    fun allowed(c: Context): Boolean {
        val channel = manager(c).getNotificationChannel(CHANNEL)
        return manager(c).areNotificationsEnabled() && channel?.importance != NotificationManager.IMPORTANCE_NONE
    }

    private fun createChannel(c: Context) = manager(c).createNotificationChannel(
        NotificationChannel(CHANNEL, "Напоминание о селфи", NotificationManager.IMPORTANCE_HIGH)
    )

    private fun manager(c: Context) = c.getSystemService(NotificationManager::class.java)
}

/** The alarm itself, plus reboot, app update and clock changes, after which the alarm has to be set again. */
class ReminderReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == Reminder.ACTION) Reminder.remind(context)
        Reminder.schedule(context)
    }
}
