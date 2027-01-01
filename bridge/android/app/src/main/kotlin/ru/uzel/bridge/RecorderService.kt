package ru.uzel.bridge

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Looper
import android.util.Log
import ru.uzel.bridge.core.AlertSettings
import ru.uzel.bridge.core.BridgeSnapshot
import ru.uzel.bridge.core.CoreRoute
import ru.uzel.bridge.core.CoreClient
import ru.uzel.bridge.core.DiskSpool
import ru.uzel.bridge.core.OpusFrameBuffer
import ru.uzel.bridge.core.PendantAlarm
import ru.uzel.bridge.core.SendResult
import ru.uzel.bridge.core.Uploader
import java.io.File
import java.time.ZoneId

/**
 * Служба переднего плана: держит соединение с кулоном, копит кадры Opus,
 * раз в 5 секунд сливает буфер и досылает спул, раз в 30 секунд
 * рассказывает ядру о состоянии по `/device/status`, раз в 2 секунды
 * пишет снимок состояния для экрана ([BridgeSnapshot]). С 1.3.0 ответ на
 * отчёт приносит настройки тревоги и пульс ПК, а служба по ним сама решает,
 * пора ли сказать «Нет связи с кулоном» ([PendantAlarm]).
 *
 * Уведомление обязательное для службы переднего плана, но в шторке оно не
 * нужно (решение автора 23.10.2026): канал минимальной важности, без
 * значка и звука. Без разрешения на уведомления (Android 13+) служба
 * работает так же, уведомление просто не показывается.
 */
class RecorderService : Service() {

    private lateinit var prefs: Prefs
    private lateinit var client: CoreClient
    private lateinit var spool: DiskSpool
    private lateinit var uploader: Uploader
    private lateinit var buffer: OpusFrameBuffer
    private lateinit var snapshotFile: File
    private var ble: BleClient? = null

    /** Сетевые операции — на своём потоке, main занят уведомлениями. */
    private lateinit var netThread: HandlerThread
    private lateinit var netHandler: Handler
    private lateinit var callsThread: HandlerThread
    private lateinit var callsHandler: Handler
    // Looper.getMainLooper(), а НЕ mainLooper: поле службы вычисляется в
    // конструкторе, когда Context ещё не присоединён (attach() идёт позже),
    // и обращение к ContextWrapper.getMainLooper() роняет службу с NPE.
    private val main = Handler(Looper.getMainLooper())

    @Volatile private var connected = false
    @Volatile private var codecName: String? = null
    @Volatile private var batteryPercent: Int? = null
    @Volatile private var running = false
    @Volatile private var lastFrameAt = 0L
    @Volatile private var lastSentAt = 0L
    private var startedAt = 0L

    private val flushTick = object : Runnable {
        override fun run() {
            if (!running) return
            netHandler.post { flushOnce() }
            main.postDelayed(this, FLUSH_INTERVAL_MS)
        }
    }

    private val statusTick = object : Runnable {
        override fun run() {
            if (!running) return
            netHandler.post { reportStatusOnce() }
            main.postDelayed(this, STATUS_INTERVAL_MS)
        }
    }

    /** Записи звонков → ядро (1.2.0). Выключено в настройках — проход ничего не делает. */
    private val callsTick = object : Runnable {
        override fun run() {
            if (!running) return
            // Свой поток: запись звонка грузится дольше фрагмента и не должна задерживать слив звука.
            callsHandler.post { CallsSync.runOnce(this@RecorderService) }
            main.postDelayed(this, CALLS_INTERVAL_MS)
        }
    }

    private val snapshotTick = object : Runnable {
        override fun run() {
            if (!running) return
            writeSnapshot()
            main.postDelayed(this, SNAPSHOT_INTERVAL_MS)
        }
    }

    private val bleListener = object : BleClient.Listener {
        // Колбэки приходят из BLE-стека; буфер потокобезопасен,
        // остальное — только volatile-флаги.
        override fun onAudioFrame(frame: ByteArray) {
            buffer.add(frame)
            lastFrameAt = System.currentTimeMillis()
        }

        override fun onConnectionState(connected: Boolean) {
            this@RecorderService.connected = connected
            main.post { updateNotification() }
            // Сразу, а не на ближайшем отчёте: время обрыва — точное, снятие сигнала — без задержки.
            netHandler.post { checkPendant() }
        }

        override fun onCodec(codecName: String?) {
            this@RecorderService.codecName = codecName
        }

        override fun onBatteryLevel(percent: Int?) {
            batteryPercent = percent
        }

        override fun onLog(message: String) {
            Log.d(TAG, "кулон: $message")
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        prefs = Prefs(this)
        client = CoreClient(
            prefs.coreUrl, prefs.uid, token = prefs.apiToken,
            route = CoreRoute.shared(prefs.coreUrl, prefs.coreUrlRemote),
        )
        spool = DiskSpool(File(filesDir, "spool"))
        uploader = Uploader(client, spool)
        buffer = OpusFrameBuffer()
        snapshotFile = Watchdog.snapshotFile(this)
        netThread = HandlerThread("uzel-recorder-net").apply { start() }
        netHandler = Handler(netThread.looper)
        callsThread = HandlerThread("uzel-recorder-calls").apply { start() }
        callsHandler = Handler(callsThread.looper)
        createChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopEverything()
                return START_NOT_STICKY
            }
            else -> startRecording()
        }
        return START_STICKY
    }

    private fun startRecording() {
        if (running) {
            updateNotification()
            return
        }
        running = true
        alive = true
        startedAt = System.currentTimeMillis()
        startForegroundCompat(buildNotification())
        alarm = PendantAlarm.onServiceStart(prefs.pendantAlarm, startedAt)
        prefs.pendantAlarm = alarm
        ble = BleClient(this, bleListener).also { it.start() }
        main.postDelayed(flushTick, FLUSH_INTERVAL_MS)
        main.postDelayed(statusTick, STATUS_INTERVAL_MS)
        main.postDelayed(callsTick, CALLS_FIRST_DELAY_MS)
        main.post(snapshotTick)
        Watchdog.schedule(this)
        // Для разбора остановок на ColorOS: чем кончился прошлый процесс — в журнал.
        ExitInfo.last(this)?.let {
            Log.i(TAG, "прошлый процесс: ${it.kind}, reason=${it.reason}, «${it.description ?: ""}», at=${it.atMs}")
        }
    }

    /** Слив буфера и досылка спула — только на сетевом потоке. */
    private fun flushOnce() {
        val payload = buffer.drain()
        if (payload != null) {
            if (uploader.submit(payload, System.currentTimeMillis()) == SendResult.ACCEPTED) {
                lastSentAt = System.currentTimeMillis()
            }
        }
        if (uploader.flush() > 0) lastSentAt = System.currentTimeMillis()
        main.post { updateNotification() }
    }

    private fun reportStatusOnce() {
        val stats = ble?.packetStats()
        val reply = client.reportStatusReply(
            batteryPercent = batteryPercent,
            codec = codecName,
            connected = connected,
            packets = stats?.received?.toLong() ?: 0L,
            lost = stats?.lost?.toLong() ?: 0L,
            spooled = spool.count(),
            // Версия применяемых настроек: по ней окно ПК видит, дошли ли они до телефона.
            alertsVersion = prefs.alerts?.version,
        )
        if (reply.delivered) {
            prefs.lastReportOkAt = System.currentTimeMillis()
        } else {
            Log.d(TAG, "отчёт о состоянии не дошёл до ядра")
        }
        // Ядро 1.2.0+: настройки тревоги кешируются и действуют без связи с ПК.
        reply.alerts?.let { prefs.alerts = it }
        reply.pulse?.let { prefs.pulse = it }
        checkPendant()
        // Ядро 1.1.0+ отвечает сигналом «есть новое»: карточки звонков и виджет.
        reply.tails?.let {
            try {
                TailsNotifier.onSignal(this, it)
            } catch (e: Exception) {
                Log.w(TAG, "хвосты: $e")
            }
        }
    }

    /** Состояние сигнала «Нет связи с кулоном»: читается и пишется на сетевом потоке (и при старте службы). */
    @Volatile private var alarm = PendantAlarm.State()

    /**
     * Пора ли сказать «Нет связи с кулоном» или снять сказанное. Настройки — последние
     * полученные с ПК (без них — умолчание из ТЗ), «Приват» — по последнему пульсу ПК.
     */
    private fun checkPendant() {
        if (!running) return
        val step = PendantAlarm.step(
            prev = alarm,
            connected = connected,
            quiet = prefs.pulse?.isPrivate == true,
            now = System.currentTimeMillis(),
            settings = prefs.alerts ?: AlertSettings.DEFAULT,
            zone = ZoneId.systemDefault(),
        )
        if (step.state != alarm) {
            alarm = step.state
            prefs.pendantAlarm = alarm
        }
        try {
            when (step.action) {
                PendantAlarm.Action.NOTIFY -> PendantNotifier.show(this)
                PendantAlarm.Action.CLEAR -> PendantNotifier.clear(this)
                PendantAlarm.Action.NONE -> Unit
            }
        } catch (e: Exception) {
            Log.w(TAG, "уведомление о кулоне: $e")
        }
    }

    private fun writeSnapshot(isRunning: Boolean = running) {
        val stats = ble?.packetStats()
        try {
            BridgeSnapshot(
                running = isRunning,
                connected = connected,
                batteryPercent = batteryPercent,
                codec = codecName,
                packets = stats?.received ?: 0,
                lost = stats?.lost ?: 0,
                sent = uploader.sent,
                spooled = spool.count(),
                muted = uploader.muted,
                lastFrameAt = lastFrameAt,
                startedAt = startedAt,
                lastSentAt = lastSentAt,
                writtenAt = System.currentTimeMillis(),
            ).writeTo(snapshotFile)
        } catch (e: Exception) {
            Log.w(TAG, "снимок состояния не записан: $e")
        }
    }

    private fun stopEverything() {
        running = false
        alive = false
        Watchdog.cancel(this)
        main.removeCallbacks(flushTick)
        main.removeCallbacks(statusTick)
        main.removeCallbacks(callsTick)
        main.removeCallbacks(snapshotTick)
        ble?.stop()
        ble = null
        connected = false
        writeSnapshot(isRunning = false)
        // Мост выключили кнопкой — обрыва нет, сигнал о кулоне неуместен.
        netHandler.post {
            alarm = PendantAlarm.State()
            prefs.pendantAlarm = alarm
            PendantNotifier.clear(this)
        }
        // Финальный слив — после него можно умирать.
        netHandler.post {
            buffer.drain()?.let { uploader.submit(it, System.currentTimeMillis()) }
            uploader.flush()
            main.post {
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
            }
        }
    }

    /**
     * Карточку смахнули из «Недавних». На чистом Android служба переживает
     * это сама; на ColorOS процесс убивают следом — ставим сторожа на
     * ближайшие секунды, вдруг система даст подняться.
     */
    override fun onTaskRemoved(rootIntent: Intent?) {
        super.onTaskRemoved(rootIntent)
        if (prefs.autoStart) Watchdog.schedule(this, delayMs = 3_000)
    }

    override fun onDestroy() {
        if (running) writeSnapshot(isRunning = false)
        running = false
        alive = false
        main.removeCallbacksAndMessages(null)
        ble?.stop()
        netThread.quitSafely()
        callsThread.quitSafely()
        super.onDestroy()
    }

    // ---- Уведомление ----

    private fun createChannel() {
        val nm = getSystemService(NotificationManager::class.java)
        // Канал 0.1.0 был обычной важности — убираем, чтобы не висел в шторке.
        nm.deleteNotificationChannel(OLD_CHANNEL_ID)
        nm.createNotificationChannel(
            NotificationChannel(
                CHANNEL_ID,
                getString(R.string.notification_channel),
                NotificationManager.IMPORTANCE_MIN,
            ).apply {
                setShowBadge(false)
                setSound(null, null)
                enableVibration(false)
                lockscreenVisibility = Notification.VISIBILITY_SECRET
            }
        )
    }

    private fun startForegroundCompat(notification: Notification) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTE_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
        } else {
            startForeground(NOTE_ID, notification)
        }
    }

    private fun buildNotification(): Notification {
        val intent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE,
        )
        val state = if (connected) {
            getString(R.string.state_connected)
        } else {
            getString(R.string.state_disconnected)
        }
        return Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_uzel)
            .setContentTitle(getString(R.string.notification_title))
            .setContentText(state)
            .setContentIntent(intent)
            .setOnlyAlertOnce(true)
            .setShowWhen(false)
            .setVisibility(Notification.VISIBILITY_SECRET)
            .setCategory(Notification.CATEGORY_SERVICE)
            .build()
    }

    private var lastNotifiedConnected: Boolean? = null

    /** Текст уведомления меняется только при смене связи — без дёрганья раз в 5 с. */
    private fun updateNotification() {
        if (lastNotifiedConnected == connected) return
        lastNotifiedConnected = connected
        val nm = getSystemService(NotificationManager::class.java)
        try {
            nm.notify(NOTE_ID, buildNotification())
        } catch (e: SecurityException) {
            // Уведомления запрещены — служба работает и без них.
        }
    }

    companion object {
        const val ACTION_START = "ru.uzel.bridge.action.START"
        const val ACTION_STOP = "ru.uzel.bridge.action.STOP"
        private const val TAG = "RecorderService"
        private const val OLD_CHANNEL_ID = "uzel_recorder"
        private const val CHANNEL_ID = "uzel_quiet"
        private const val NOTE_ID = 42
        private const val FLUSH_INTERVAL_MS = 5_000L
        private const val STATUS_INTERVAL_MS = 30_000L
        private const val SNAPSHOT_INTERVAL_MS = 2_000L
        private const val CALLS_INTERVAL_MS = 60_000L
        private const val CALLS_FIRST_DELAY_MS = 15_000L

        /**
         * Служба работает прямо сейчас, в этом процессе. Флаг в памяти, а не файл:
         * процесс убили (обновление приложения, ColorOS) — флаг сбрасывается сам,
         * а снимок на диске ещё 15 секунд выглядит свежим и врёт (поймано 10.11.2026).
         */
        @Volatile
        var alive = false
            private set

        fun start(context: Context) {
            val intent = Intent(context, RecorderService::class.java).setAction(ACTION_START)
            context.startForegroundService(intent)
        }

        fun stop(context: Context) {
            val intent = Intent(context, RecorderService::class.java).setAction(ACTION_STOP)
            try {
                context.startService(intent)
            } catch (e: Exception) {
                // Служба ещё не запускалась — останавливать нечего.
            }
        }
    }
}
