package ru.uzel.bridge

import android.app.ActivityManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Build
import android.util.Log
import android.view.View
import android.widget.RemoteViews
import org.json.JSONArray
import org.json.JSONObject
import ru.uzel.bridge.core.ApiResult
import ru.uzel.bridge.core.CallCardItem
import ru.uzel.bridge.core.CardWatch
import ru.uzel.bridge.core.CoreApi
import ru.uzel.bridge.core.CoreRoute
import ru.uzel.bridge.core.ExitDiagnosis
import ru.uzel.bridge.core.ExitKind
import ru.uzel.bridge.core.TailsList
import ru.uzel.bridge.core.TailsSignal
import java.io.File

/**
 * Сигнал «есть новое» из ответа `/device/status` (раз в 30 с, отдельного
 * опроса нет): карточки-уведомления о разобранных звонках и данные виджета.
 * Вызывается со служебного сетевого потока.
 */
object TailsNotifier {

    private const val TAG = "UzelTails"
    const val CHANNEL_ID = "uzel_cards"
    private const val NOTE_BASE = 10_000

    fun onSignal(context: Context, signal: TailsSignal) {
        val prefs = Prefs(context)
        val countsChanged = prefs.tailsNew != signal.new || prefs.tailsOpen != signal.open
        prefs.tailsNew = signal.new
        prefs.tailsOpen = signal.open
        val api = CoreApi(prefs.coreUrl, prefs.apiToken, route = CoreRoute.shared(prefs.coreUrl, prefs.coreUrlRemote))
        var fetched = false
        when (val step = CardWatch.step(prefs.cardsSeenAt, signal.cardsAt)) {
            is CardWatch.Step.Baseline -> prefs.cardsSeenAt = step.at
            is CardWatch.Step.Fetch -> when (val r = api.cards(step.since)) {
                is ApiResult.Ok -> {
                    CardWatch.notifiable(r.value.cards).forEach { notifyCard(context, it) }
                    // Ядро отдаёт не больше limit карточек: следующий сигнал доберёт остальные.
                    prefs.cardsSeenAt = r.value.cards.mapNotNull { it.analysedAt }.maxOrNull()
                        ?: r.value.latest ?: signal.cardsAt
                    fetched = true
                }
                // Не достучались — попробуем на следующем отчёте, точка отсчёта прежняя.
                is ApiResult.Fail -> Log.d(TAG, "карточки не получены: ${r.message}")
            }
            CardWatch.Step.Nothing -> Unit
        }
        if (countsChanged || fetched) {
            (api.tails() as? ApiResult.Ok)?.let { TailsWidget.save(context, it.value) }
        }
    }

    fun createChannel(context: Context) {
        val nm = context.getSystemService(NotificationManager::class.java) ?: return
        nm.createNotificationChannel(
            NotificationChannel(
                CHANNEL_ID,
                context.getString(R.string.cards_channel),
                // LOW: в шторке и в строке состояния, но без звука и всплывания.
                NotificationManager.IMPORTANCE_LOW,
            ).apply {
                description = context.getString(R.string.cards_channel_text)
                setSound(null, null)
                enableVibration(false)
                lockscreenVisibility = Notification.VISIBILITY_PRIVATE
            },
        )
    }

    private fun notifyCard(context: Context, card: CallCardItem) {
        createChannel(context)
        val res = context.resources
        val person = card.person ?: res.getString(R.string.card_unknown_person)
        val n = card.tails.size
        val count = res.getQuantityString(R.plurals.card_tails, n, n)
        val id = NOTE_BASE + ((card.callId ?: card.conversationId?.toString() ?: "").hashCode() and 0xFFFF)
        val open = PendingIntent.getActivity(
            context,
            id,
            Intent(context, MainActivity::class.java)
                .setAction(MainActivity.ACTION_OPEN_TAILS)
                .putExtra(MainActivity.EXTRA_CALL_ID, card.callId),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val body = buildString {
            card.summary?.let { append(it) }
            card.tails.take(5).forEach { append(if (isEmpty()) "" else "\n").append("· ").append(it.text) }
        }
        // На экране блокировки — без имени и сути разговора.
        val public = Notification.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_uzel)
            .setContentTitle(res.getString(R.string.card_public))
            .setContentText(count)
            .build()
        val note = Notification.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_uzel)
            .setContentTitle(res.getString(R.string.card_title, person))
            .setContentText(card.summary ?: card.tails.first().text)
            .setSubText(count)
            .setStyle(Notification.BigTextStyle().bigText(body))
            .setContentIntent(open)
            .setAutoCancel(true)
            .setCategory(Notification.CATEGORY_REMINDER)
            .setVisibility(Notification.VISIBILITY_PRIVATE)
            .setPublicVersion(public)
            .apply { card.analysedAt?.let { setWhen((it * 1000).toLong()).setShowWhen(true) } }
            .build()
        try {
            context.getSystemService(NotificationManager::class.java)?.notify(id, note)
        } catch (e: SecurityException) {
            // Уведомления запрещены — карточка видна во вкладке «Хвосты».
        }
    }
}

/**
 * Виджет «Хвосты» на главном экране: счётчик новых и до трёх верхних хвостов.
 * RemoteViews без зависимостей; данные — из файла, который пишут экран и служба,
 * когда получают список от ядра. Сам виджет в сеть не ходит.
 */
class TailsWidget : AppWidgetProvider() {

    override fun onUpdate(context: Context, manager: AppWidgetManager, ids: IntArray) {
        ids.forEach { manager.updateAppWidget(it, render(context)) }
    }

    companion object {
        private fun cache(context: Context) = File(context.filesDir, "tails-widget.json")

        /** Запомнить список для виджета и перерисовать его. */
        fun save(context: Context, list: TailsList) {
            val top = JSONArray()
            list.items.take(3).forEach {
                top.put(JSONObject().put("text", it.text).put("person", it.person ?: JSONObject.NULL).put("new", it.status == "new"))
            }
            try {
                cache(context).writeText(JSONObject().put("new", list.counts.new).put("top", top).toString(), Charsets.UTF_8)
            } catch (e: Exception) {
                return
            }
            refresh(context)
        }

        fun refresh(context: Context) {
            val manager = AppWidgetManager.getInstance(context) ?: return
            val ids = manager.getAppWidgetIds(ComponentName(context, TailsWidget::class.java))
            if (ids.isEmpty()) return
            val views = render(context)
            ids.forEach { manager.updateAppWidget(it, views) }
        }

        private fun render(context: Context): RemoteViews {
            val views = RemoteViews(context.packageName, R.layout.widget_tails)
            val data = try {
                JSONObject(cache(context).readText(Charsets.UTF_8))
            } catch (e: Exception) {
                null
            }
            val new = data?.optInt("new") ?: 0
            views.setTextViewText(R.id.widget_count, new.toString())
            views.setViewVisibility(R.id.widget_count, if (new > 0) View.VISIBLE else View.GONE)
            val rows = intArrayOf(R.id.widget_row1, R.id.widget_row2, R.id.widget_row3)
            val top = data?.optJSONArray("top")
            for ((i, row) in rows.withIndex()) {
                val o = top?.optJSONObject(i)
                if (o == null) {
                    views.setViewVisibility(row, View.GONE)
                    continue
                }
                val person = if (o.isNull("person")) null else o.optString("person")
                val text = (if (o.optBoolean("new")) "● " else "○ ") + o.optString("text") +
                    (person?.let { " — $it" } ?: "")
                views.setTextViewText(row, text)
                views.setViewVisibility(row, View.VISIBLE)
            }
            views.setViewVisibility(R.id.widget_empty, if ((top?.length() ?: 0) == 0) View.VISIBLE else View.GONE)
            views.setTextViewText(
                R.id.widget_empty,
                context.getString(if (data == null) R.string.widget_no_data else R.string.widget_empty),
            )
            val open = PendingIntent.getActivity(
                context,
                0,
                Intent(context, MainActivity::class.java).setAction(MainActivity.ACTION_OPEN_TAILS),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )
            views.setOnClickPendingIntent(R.id.widget_root, open)
            return views
        }
    }
}

/** Последняя остановка процесса (Android 11+). */
data class LastExit(val kind: ExitKind, val atMs: Long, val reason: Int, val description: String?)

object ExitInfo {
    fun last(context: Context): LastExit? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return null
        return try {
            val am = context.getSystemService(ActivityManager::class.java) ?: return null
            val e = am.getHistoricalProcessExitReasons(context.packageName, 0, 1).firstOrNull() ?: return null
            LastExit(ExitDiagnosis.classify(e.reason, e.description), e.timestamp, e.reason, e.description)
        } catch (e: Exception) {
            null
        }
    }
}
