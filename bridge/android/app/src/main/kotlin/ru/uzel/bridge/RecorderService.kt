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
import ru.uzel.bridge.core.SnapshotCache
import ru.uzel.bridge.core.CoreClient
import ru.uzel.bridge.core.DiskSpool
import ru.uzel.bridge.core.OpusFrameBuffer
import ru.uzel.bridge.core.PendantAlarm
import ru.uzel.bridge.core.AudioBatch
import ru.uzel.bridge.core.Uploader
import ru.uzel.bridge.core.UploadRetry
import java.util.concurrent.atomic.AtomicBoolean
import android.os.SystemClock
import java.io.File
import java.time.ZoneId

/**
 * Служба переднего плана: держит соединение с кулоном, копит кадры Opus,
 * раз в 5 секунд сливает буфер и досылает спул, раз в 30 секунд
 * рассказывает ядру о состоянии по `/device/status`, раз в 2 секунды на экране и раз в 8 секунд в фоне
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
    // Этот поток продолжает сохранять фрагменты, даже если сеть зависла.
    private lateinit var diskThread: HandlerThread
    private lateinit var diskHandler: Handler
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

    private val retry = UploadRetry()
    private val sending = AtomicBoolean()
    private val reporting = AtomicBoolean()
    private var callsWatcher: CallWatcher? = null

    // Медленная сеть не должна накапливать очередь одинаковых заданий.
    private fun postOnce(handler: Handler, busy: AtomicBoolean, action: () -> Unit) {
        if (!busy.compareAndSet(false, true)) return
        if (!handler.post {
            try {
                if (running) action()
            } catch (e: Exception) {
                Log.w(TAG, "Фоновый проход пропущен: " + e.javaClass.simpleName)
            } finally {
                busy.set(false)
            }
        }) busy.set(false)
    }

    private val flushTick = object : Runnable {
        override fun run() {
            if (!running) return
            scheduleUpload(buffer.drainBatch())
            main.postDelayed(this, FLUSH_INTERVAL_MS)
        }
    }

    private val catchUp = Runnable {
        if (running) scheduleUpload(null)
    }

    private val statusTick = object : Runnable {
        override fun run() {
            if (!running) return
            postOnce(netHandler, reporting) { reportStatusOnce() }
            main.postDelayed(this, STATUS_INTERVAL_MS)
        }
    }

    private val snapshotTick = object : Runnable {
        override fun run() {
            if (!running) return
            writeSnapshot()
            main.postDelayed(this, if (screenOpen) 2_000L else SNAPSHOT_INTERVAL_MS)
        }
    }

    private val bleListener = object : BleClient.Listener {
        // Колбэки приходят из BLE-стека; буфер потокобезопасен,
        // остальное — только volatile-флаги.
        override fun onAudioFrame(frame: ByteArray) {
            if (!running) return
            val receivedAt = System.currentTimeMillis()
            buffer.add(frame, receivedAt)
            lastFrameAt = receivedAt
        }

        override fun onConnectionState(connected: Boolean) {
            if (!running) return
            this@RecorderService.connected = connected
            val tail = if (connected) null else buffer.connectionLost(System.currentTimeMillis())
            if (tail != null) {
                diskHandler.post {
                    saveOnDisk(tail)
                    main.post(catchUp)
                }
            }
            main.post { writeSnapshot() }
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
        client = configuredClient()
        diskThread = HandlerThread("uzel-recorder-disk").apply { start() }
        diskHandler = Handler(diskThread.looper)
        spool = audioQueue(this)
        uploader = Uploader(client, spool)
        buffer = OpusFrameBuffer()
        snapshotFile = Watchdog.snapshotFile(this)
        netThread = HandlerThread("uzel-recorder-net").apply { start() }
        netHandler = Handler(netThread.looper)
        callsThread = HandlerThread("uzel-recorder-calls").apply { start() }
        callsHandler = Handler(callsThread.looper)
        createChannel()
    }

    private fun configuredClient() = prefs.uploadClient()

    private fun reloadClient() {
        netHandler.post {
            client = configuredClient()
            uploader.useClient(client)
            retry.connected()
            main.post(catchUp)
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (prefs.coreUrl.isBlank() || (intent == null && !prefs.autoStart)) {
            stopSelfResult(startId)
            return START_NOT_STICKY
        }
        when (intent?.action) {
            ACTION_STOP -> {
                stopEverything(startId)
                return START_NOT_STICKY
            }
            ACTION_RELOAD -> {
                if (running) reloadClient()
                else if (prefs.autoStart) startRecording()
                else {
                    stopSelfResult(startId)
                    return START_NOT_STICKY
                }
            }
            else -> startRecording()
        }
        return START_STICKY
    }

    private fun startRecording() {
        if (running) return
        buffer = OpusFrameBuffer()
        lastFrameAt = 0L
        lastSentAt = 0L
        batteryPercent = null
        codecName = null
        connected = false
        running = true
        alive = true
        startedAt = System.currentTimeMillis()
        startForegroundCompat(buildNotification())
        reloadClient()
        alarm = PendantAlarm.onServiceStart(prefs.pendantAlarm, startedAt)
        prefs.pendantAlarm = alarm
        ble = BleClient(this, bleListener).also { it.start() }
        main.postDelayed(flushTick, FLUSH_INTERVAL_MS)
        main.postDelayed(statusTick, STATUS_INTERVAL_MS)
        callsWatcher = CallWatcher(this, callsHandler).also { it.start() }
        main.post(snapshotTick)
        Watchdog.schedule(this)
        // Для разбора остановок на ColorOS: чем кончился прошлый процесс — в журнал.
        ExitInfo.last(this)?.let {
            Log.i(TAG, "прошлый процесс: ${it.kind}, reason=${it.reason}, «${it.description ?: ""}», at=${it.atMs}")
        }
    }

    private fun saveOnDisk(batch: AudioBatch) {
        try {
            uploader.saveOffline(batch.payload, batch.deviceTimeMs)
        } catch (e: Exception) {
            Log.e(TAG, "Запись в очередь не удалась: " + e.javaClass.simpleName)
        }
    }

    /** При долгом запросе следующий фрагмент уходит на диск, а не теряется в памяти. */
    private fun scheduleUpload(batch: AudioBatch?) {
        if (sending.compareAndSet(false, true)) {
            val posted = netHandler.post {
                try {
                    val result = uploader.deliver(batch, retry, SystemClock::elapsedRealtime) { running }
                    if (result.delivered > 0) lastSentAt = System.currentTimeMillis()
                    if (result.more && running) {
                        main.removeCallbacks(catchUp)
                        main.postDelayed(catchUp, 350L)
                    }
                } catch (e: Exception) {
                    Log.w(TAG, "Отправка отложена: " + e.javaClass.simpleName)
                    retry.failed(SystemClock.elapsedRealtime())
                } finally {
                    sending.set(false)
                }
            }
            if (posted) return
            sending.set(false)
        }
        if (batch != null) diskHandler.post { saveOnDisk(batch) }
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
            interruptions = buffer.interruptions,
        )
        if (retry.report(reply.delivered) && spool.cachedCount > 0) main.post(catchUp)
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
                TailsSync.onSignal(this, it)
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
        val state = BridgeSnapshot(
                running = isRunning,
                connected = connected,
                batteryPercent = batteryPercent,
                codec = codecName,
                packets = stats?.received ?: 0,
                lost = stats?.lost ?: 0,
                sent = uploader.sent,
                spooled = spool.cachedCount,
                muted = uploader.muted,
                lastFrameAt = lastFrameAt,
                startedAt = startedAt,
                lastSentAt = lastSentAt,
                writtenAt = System.currentTimeMillis(),
                interruptedAt = buffer.interruptedAtMs,
                interruptions = buffer.interruptions,
                bluetoothUnavailable = isRunning && ble?.bluetoothUnavailable == true,
            )
        if (!snapshots.publish(state, SystemClock.elapsedRealtime())) return
        diskHandler.post {
            try {
                state.copy(spooled = spool.cachedCount).writeTo(snapshotFile)
            } catch (e: Exception) {
                Log.w(TAG, "Снимок состояния не записан: " + e.javaClass.simpleName)
            }
        }
    }

    private fun stopEverything(startId: Int) {
        running = false
        alive = false
        Watchdog.cancel(this)
        main.removeCallbacks(flushTick)
        main.removeCallbacks(catchUp)
        main.removeCallbacks(statusTick)
        callsWatcher?.stop()
        callsWatcher = null
        main.removeCallbacks(snapshotTick)
        ble?.stop()
        ble = null
        connected = false
        writeSnapshot(isRunning = false)
        // Хвост берём сейчас. Поздний ответ от ПК не должен захватить новую запись
        // или остановить службу, если пользователь уже нажал «Включить».
        val tail = buffer.drainBatch()
        diskHandler.post {
            if (tail != null) saveOnDisk(tail)
            netHandler.post {
                try {
                    if (!running) {
                        alarm = PendantAlarm.State()
                        prefs.pendantAlarm = alarm
                        PendantNotifier.clear(this)
                        val result = uploader.deliver(null, retry, SystemClock::elapsedRealtime) { !running }
                        if (result.delivered > 0) lastSentAt = System.currentTimeMillis()
                    }
                } catch (e: Exception) {
                    Log.w(TAG, "Финальная досылка отложена: " + e.javaClass.simpleName)
                } finally {
                    main.post {
                        if (!running && stopSelfResult(startId)) {
                            writeSnapshot(isRunning = false)
                            stopForeground(STOP_FOREGROUND_REMOVE)
                        }
                    }
                }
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
        val interrupted = running
        running = false
        if (interrupted) {
            val tail = buffer.drainBatch()
            if (tail != null) diskHandler.post { saveOnDisk(tail) }
            writeSnapshot(isRunning = false)
        }
        alive = false
        main.removeCallbacksAndMessages(null)
        ble?.stop()
        diskThread.quitSafely()
        netThread.quitSafely()
        callsWatcher?.stop()
        callsWatcher = null
        callsThread.quitSafely()
        super.onDestroy()
    }

    // ---- Уведомление ----

    private fun createChannel() {
        val nm = getSystemService(NotificationManager::class.java)
        // Канал 0.1.0 был обычной важности — убираем, чтобы не висел в шторке.
        nm.deleteNotificationChannel(OLD_CHANNEL_ID)
        // Сведения о разборе звонков остались в приложении.
        nm.deleteNotificationChannel("uzel_cards")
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
        return Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_uzel)
            .setContentTitle(getString(R.string.notification_title))
            .setContentText(getString(R.string.quiet_service_note))
            .setContentIntent(intent)
            .setOnlyAlertOnce(true)
            .setShowWhen(false)
            .setVisibility(Notification.VISIBILITY_SECRET)
            .setCategory(Notification.CATEGORY_SERVICE)
            .build()
    }

    companion object {
        private val snapshots = SnapshotCache()
        val currentSnapshot: BridgeSnapshot? get() = snapshots.latest

        @Volatile private var sharedQueue: DiskSpool? = null

        fun audioQueue(context: Context): DiskSpool = sharedQueue ?: synchronized(this) {
            sharedQueue ?: DiskSpool(File(context.applicationContext.filesDir, "spool")).also { sharedQueue = it }
        }

        const val ACTION_START = "ru.uzel.bridge.action.START"
        const val ACTION_STOP = "ru.uzel.bridge.action.STOP"
        private const val ACTION_RELOAD = "ru.uzel.bridge.action.RELOAD"
        private const val TAG = "RecorderService"
        private const val OLD_CHANNEL_ID = "uzel_recorder"
        private const val CHANNEL_ID = "uzel_quiet"
        private const val NOTE_ID = 42
        private const val FLUSH_INTERVAL_MS = 5_000L
        private const val STATUS_INTERVAL_MS = 30_000L
        @Volatile var screenOpen = false
        private const val SNAPSHOT_INTERVAL_MS = 8_000L

        /**
         * Служба работает прямо сейчас, в этом процессе. Флаг в памяти, а не файл:
         * процесс убили (обновление приложения, ColorOS) — флаг сбрасывается сам,
         * а снимок на диске ещё может выглядеть свежим (поймано 10.11.2026).
         */
        @Volatile
        var alive = false
            private set

        fun start(context: Context) {
            val intent = Intent(context, RecorderService::class.java).setAction(ACTION_START)
            context.startForegroundService(intent)
        }

        fun reload(context: Context) {
            context.startForegroundService(Intent(context, RecorderService::class.java).setAction(ACTION_RELOAD))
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
