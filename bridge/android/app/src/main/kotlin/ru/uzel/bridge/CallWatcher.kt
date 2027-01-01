package ru.uzel.bridge

import android.content.Context
import android.database.ContentObserver
import android.net.Uri
import android.os.Handler
import android.os.SystemClock
import android.provider.CallLog
import android.provider.MediaStore
import android.util.Log
import ru.uzel.bridge.core.CallScanSchedule

/** Привязан к одному запуску службы. Обходы, сеть и подписки живут в потоке звонков. */
internal class CallWatcher(context: Context, private val handler: Handler) {
    private val app = context.applicationContext
    private val prefs = Prefs(app)
    private val schedule = CallScanSchedule()
    private var subscribed = false
    @Volatile private var closed = false
    private var unsubscribe: (() -> Unit)? = null

    private val observer = object : ContentObserver(handler) {
        override fun onChange(selfChange: Boolean) = signal()
        override fun onChange(selfChange: Boolean, uri: Uri?) = signal()
    }

    private val scan: Runnable = object : Runnable {
        override fun run() {
            schedule.clear()
            if (closed || !prefs.callsEnabled) return
            val pending = CallsSync.runOnce(app) { !closed }
            // При отсутствии уведомлений от производителя остаётся прежняя резервная проверка.
            request(if (pending) CallScanSchedule.STABLE_MS else CallScanSchedule.SAFETY_MS)
        }
    }

    fun start() {
        unsubscribe = prefs.watchCalls { handler.post { refresh() } }
        handler.post { refresh() }
    }

    fun stop() {
        closed = true
        unsubscribe?.invoke()
        unsubscribe = null
        // quitSafely() службы выполнит уже переданное снятие подписки.
        handler.post { detach() }
    }

    private fun detach() {
        handler.removeCallbacks(scan)
        schedule.clear()
        if (subscribed) {
            runCatching { app.contentResolver.unregisterContentObserver(observer) }
            subscribed = false
        }
    }

    private fun refresh() {
        detach()
        if (closed || !prefs.callsEnabled) return
        if (CallsSync.missing(app).isEmpty()) {
            for (uri in listOf(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, CallLog.Calls.CONTENT_URI)) {
                try {
                    app.contentResolver.registerContentObserver(uri, true, observer)
                    subscribed = true
                } catch (_: RuntimeException) {
                    Log.w("UzelCalls", "Подписка недоступна, оставлена периодическая проверка")
                }
            }
        }
        signal()
    }

    private fun signal() = request(CallScanSchedule.SIGNAL_MS)

    private fun request(delay: Long) {
        if (closed || !prefs.callsEnabled) return
        val now = SystemClock.uptimeMillis()
        if (!schedule.reserve(now, delay)) return
        handler.removeCallbacks(scan)
        handler.postAtTime(scan, now + delay)
    }
}
