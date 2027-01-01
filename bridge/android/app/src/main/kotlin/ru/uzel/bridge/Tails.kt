package ru.uzel.bridge

import android.app.ActivityManager
import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Build
import android.view.View
import android.widget.RemoteViews
import org.json.JSONArray
import org.json.JSONObject
import ru.uzel.bridge.core.ApiResult
import ru.uzel.bridge.core.ExitDiagnosis
import ru.uzel.bridge.core.ExitKind
import ru.uzel.bridge.core.TailsList
import ru.uzel.bridge.core.TailsSignal
import java.io.File

/** Счётчики обновляются в приложении. За текстом идём только для видимого виджета. */
object TailsSync {
    fun onSignal(context: Context, signal: TailsSignal) {
        val prefs = Prefs(context)
        val previous = TailsSignal(prefs.tailsNew, prefs.tailsOpen, prefs.cardsSeenAt)
        if (previous == signal) return
        val ids = AppWidgetManager.getInstance(context)?.getAppWidgetIds(
            ComponentName(context, TailsWidget::class.java),
        )
        if (signal.refreshWidget(previous, ids != null && ids.isNotEmpty())) {
            val result = prefs.api().tails(source = "all")
            if (result !is ApiResult.Ok) return // повторим при следующем отчёте
            TailsWidget.save(context, result.value)
        }
        if (previous.new != signal.new) prefs.tailsNew = signal.new
        if (previous.open != signal.open) prefs.tailsOpen = signal.open
        if (previous.cardsAt != signal.cardsAt) prefs.cardsSeenAt = signal.cardsAt
    }
}

/**
 * Виджет «Хвосты» на главном экране: счётчик новых и до трёх верхних хвостов.
 * RemoteViews без зависимостей; данные — из файла, который пишут экран и служба,
 * когда получают список от ядра. Сам виджет в сеть не ходит.
 */
class TailsWidget : AppWidgetProvider() {

    override fun onEnabled(context: Context) {
        // При первом размещении обновим виджет на следующем сигнале.
        Prefs(context).tailsOpen = -1
    }

    override fun onUpdate(context: Context, manager: AppWidgetManager, ids: IntArray) {
        ids.forEach { manager.updateAppWidget(it, render(context)) }
    }

    companion object {
        private fun cache(context: Context) = File(context.filesDir, "tails-widget.json")

        /** Запомнить список для виджета и перерисовать его. */
        fun save(context: Context, list: TailsList) {
            val top = JSONArray()
            ru.uzel.bridge.core.TailView.active(list.items).take(3).forEach {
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
