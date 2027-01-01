package ru.uzel.bridge

import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.util.Log
import ru.uzel.bridge.core.Reminders

/**
 * Однократное уведомление «Нет связи с кулоном» (ТЗ 23.11.2026, раздел 2, A2).
 * Обычное смахиваемое, не постоянное (правило владельца: шторка чистая);
 * когда кулон снова на связи — служба снимает его сама. Когда показывать,
 * решает `PendantAlarm` из `:core`.
 */
object PendantNotifier {

    private const val CHANNEL_ID = "uzel_pendant_quiet"
    private const val NOTE_ID = 43

    fun show(context: Context) {
        val nm = context.getSystemService(NotificationManager::class.java) ?: return
        nm.createNotificationChannel(
            NotificationChannel(
                CHANNEL_ID,
                context.getString(R.string.pendant_alert_channel),
                NotificationManager.IMPORTANCE_LOW,
            ).apply {
                description = context.getString(R.string.pendant_alert_channel_text)
                setSound(null, null)
                enableVibration(false)
                setShowBadge(false)
            },
        )
        val open = PendingIntent.getActivity(
            context,
            NOTE_ID,
            Intent(context, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE,
        )
        val note = Notification.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_uzel)
            .setContentTitle(context.getString(R.string.pendant_alert_title))
            .setContentText(context.getString(R.string.pendant_alert_text))
            .setContentIntent(open)
            .setAutoCancel(true)
            .setOnlyAlertOnce(true)
            .setCategory(Notification.CATEGORY_STATUS)
            // Ни имён, ни сути — можно и на экране блокировки.
            .setVisibility(Notification.VISIBILITY_PUBLIC)
            .build()
        try {
            nm.notify(NOTE_ID, note)
        } catch (e: SecurityException) {
            // Уведомления запрещены — состояние кулона видно на главном экране.
        }
    }

    fun clear(context: Context) {
        context.getSystemService(NotificationManager::class.java)?.cancel(NOTE_ID)
    }
}

/**
 * «Напомнить сегодня» (Н1): одно системное напоминание на выбранное время,
 * срабатывает и при закрытом приложении. Точный будильник, если система
 * разрешает (`USE_EXACT_ALARM` уже есть ради сторожа), иначе — неточный
 * «сквозь сон». Список — в [Prefs.reminders]; на ПК не уходит.
 */
object TailReminder {

    private const val TAG = "UzelReminder"
    const val CHANNEL_ID = "uzel_reminders"
    private const val REQUEST_BASE = 20_000
    const val EXTRA_TAIL_ID = "tail_id"

    fun schedule(context: Context, tailId: Long, atMs: Long) {
        val prefs = Prefs(context)
        prefs.reminders = Reminders.active(prefs.reminders, System.currentTimeMillis()) + (tailId to atMs)
        arm(context, tailId, atMs)
    }

    fun cancel(context: Context, tailId: Long) {
        val prefs = Prefs(context)
        prefs.reminders = prefs.reminders - tailId
        context.getSystemService(AlarmManager::class.java)?.cancel(pendingIntent(context, tailId))
        context.getSystemService(NotificationManager::class.java)?.cancel(requestCode(tailId))
    }

    /** После перезагрузки будильники пропадают — вернуть те, что ещё впереди. */
    fun rearmAll(context: Context) {
        val prefs = Prefs(context)
        val active = Reminders.active(prefs.reminders, System.currentTimeMillis())
        prefs.reminders = active
        active.forEach { (id, at) -> arm(context, id, at) }
    }

    private fun arm(context: Context, tailId: Long, atMs: Long) {
        val am = context.getSystemService(AlarmManager::class.java) ?: return
        val pi = pendingIntent(context, tailId)
        try {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S || am.canScheduleExactAlarms()) {
                am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, atMs, pi)
            } else {
                am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, atMs, pi)
            }
        } catch (e: SecurityException) {
            Log.w(TAG, "точный будильник не разрешён: $e")
            am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, atMs, pi)
        }
    }

    /** Время срабатывания пришло: показать уведомление и вычеркнуть из списка. */
    fun fire(context: Context, tailId: Long) {
        val prefs = Prefs(context)
        prefs.reminders = prefs.reminders - tailId
        val nm = context.getSystemService(NotificationManager::class.java) ?: return
        nm.createNotificationChannel(
            NotificationChannel(
                CHANNEL_ID,
                context.getString(R.string.reminder_channel),
                // HIGH: время выбрал сам человек — сигнал должен быть заметен.
                NotificationManager.IMPORTANCE_HIGH,
            ).apply { description = context.getString(R.string.reminder_channel_text) },
        )
        val open = PendingIntent.getActivity(
            context,
            requestCode(tailId),
            Intent(context, MainActivity::class.java).setAction(MainActivity.ACTION_OPEN_TAILS),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        // Текст нейтральный: ни имени, ни сути обещания — экран блокировки виден всем.
        val note = Notification.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_uzel)
            .setContentTitle(context.getString(R.string.reminder_text))
            .setContentIntent(open)
            .setAutoCancel(true)
            .setCategory(Notification.CATEGORY_REMINDER)
            .setVisibility(Notification.VISIBILITY_PUBLIC)
            .setShowWhen(true)
            .build()
        try {
            nm.notify(requestCode(tailId), note)
        } catch (e: SecurityException) {
            Log.w(TAG, "уведомления запрещены — напоминание не показано")
        }
    }

    private fun requestCode(tailId: Long): Int = REQUEST_BASE + (tailId and 0xFFFF).toInt()

    // Данные в Intent — чтобы будильники разных хвостов не склеились в один PendingIntent.
    private fun pendingIntent(context: Context, tailId: Long): PendingIntent =
        PendingIntent.getBroadcast(
            context,
            requestCode(tailId),
            Intent(context, ReminderReceiver::class.java)
                .setData(Uri.parse("uzel://reminder/$tailId"))
                .putExtra(EXTRA_TAIL_ID, tailId),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
}

/** Будильник «Напомнить сегодня». */
class ReminderReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val id = intent.getLongExtra(TailReminder.EXTRA_TAIL_ID, -1L)
        if (id >= 0) TailReminder.fire(context, id)
    }
}
