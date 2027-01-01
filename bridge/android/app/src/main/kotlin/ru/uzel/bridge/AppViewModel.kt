package ru.uzel.bridge

import android.app.Application
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import ru.uzel.bridge.core.ApiResult
import ru.uzel.bridge.core.Pairing
import ru.uzel.bridge.core.Uploader
import ru.uzel.bridge.core.UploadRetry
import ru.uzel.bridge.core.BatchState
import ru.uzel.bridge.core.BridgeSnapshot
import ru.uzel.bridge.core.CALLBACK_WINDOW_MS
import ru.uzel.bridge.core.CallJournal
import ru.uzel.bridge.core.CallScanSchedule
import ru.uzel.bridge.core.normalCallFolder
import ru.uzel.bridge.core.CallLedger
import ru.uzel.bridge.core.CallRemote
import ru.uzel.bridge.core.Callback
import ru.uzel.bridge.core.PcAudio
import ru.uzel.bridge.core.Reminders
import ru.uzel.bridge.core.ExitDiagnosis
import ru.uzel.bridge.core.Tail
import ru.uzel.bridge.core.TailAction
import ru.uzel.bridge.core.TailsList
import ru.uzel.bridge.core.callbacks
import ru.uzel.bridge.core.pruneHidden
import ru.uzel.bridge.core.CoreRoute
import ru.uzel.bridge.core.ConversationCard
import ru.uzel.bridge.core.ConversationDetail
import ru.uzel.bridge.core.CoreApi
import ru.uzel.bridge.core.CoreClient
import ru.uzel.bridge.core.CoreStatus
import ru.uzel.bridge.core.WakeHealth
import ru.uzel.bridge.core.DayFeed
import ru.uzel.bridge.core.DayRequests
import ru.uzel.bridge.core.RecentSpeech
import ru.uzel.bridge.core.FailReason
import ru.uzel.bridge.core.Note
import ru.uzel.bridge.core.PrivacyState
import ru.uzel.bridge.core.SearchResult
import ru.uzel.bridge.core.conversationAt
import ru.uzel.bridge.ui.hm
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

enum class Tab { HOME, DAY, TAILS, NOTES, SEARCH }

/** Разделы вкладки «Хвосты». */
enum class TailSection { NEW, MINE, THEIRS, CALLBACKS, PERSONAL, REVIEW, FILTERED }

/** Счётчики раздела «Звонки» в настройках: итог последнего прохода. */
data class CallsStats(val sent: Int, val waiting: Int, val errors: Int, val checkedAt: Long)

/** Звонок с телефона в «Дне» (1.3.0): найден журналом; [delivered] — ядро подтвердило приём файла. */
data class PhoneCall(val entry: CallLedger.Entry, val delivered: Boolean)

/** Что можно отменить из снэкбара: хвост до действия. */
data class TailUndo(val before: Tail, val text: String)

/** Загружаемое значение: пока грузится, что пришло, почему не пришло. */
data class Loadable<T>(val value: T? = null, val loading: Boolean = false, val error: String? = null)

/** Что держит экран. Сеть — только на Dispatchers.IO. */
class AppViewModel(app: Application) : AndroidViewModel(app) {

    private val ctx get() = getApplication<Application>()
    val prefs = Prefs(app)

    var configured by mutableStateOf(prefs.coreUrl.isNotBlank())
        private set
    val startTab get() = if (configured) Tab.DAY else Tab.NOTES
    var tab by mutableStateOf(startTab)
    var showSettings by mutableStateOf(!configured)

    // ---- мост ----
    var snapshot by mutableStateOf(BridgeSnapshot())
        private set

    /**
     * «Сейчас» для экрана, обновляется раз в секунду вместе со снимком. Без него
     * экран считал свежесть снимка по времени последней перерисовки: служба
     * умерла, снимок перестал меняться, перерисовки нет — и «Слушаю» висело вечно.
     */
    var nowMs by mutableLongStateOf(System.currentTimeMillis())
        private set
    var sendingSaved by mutableStateOf(false)
        private set
    var bridgeWanted by mutableStateOf(prefs.autoStart)
        private set
    var batteryUnrestricted by mutableStateOf(true)
        private set

    /** Телефон не дал мосту подняться самому — показать, как это исправить. */
    var wakeBlocked by mutableStateOf(prefs.wakeBlocked)
        private set

    /** Сколько минут мост молчал, когда это заметили. */
    var wakeSilenceMin by mutableLongStateOf(0L)
        private set

    /** Сторож хоть раз сам поднял мост из фона — автозапуск точно работает. */
    val selfRaiseProven: Boolean get() = prefs.selfRaisedAt > 0

    /** Человек включил автозапуск в настройках телефона — предупреждение убрать. */
    fun confirmAutostartFixed() {
        prefs.wakeBlocked = false
        wakeBlocked = false
    }

    private fun checkWakeHealth() {
        val last = RecorderService.currentSnapshot?.writtenAt
            ?: BridgeSnapshot.readFrom(Watchdog.snapshotFile(ctx)).writtenAt
        val now = System.currentTimeMillis()
        if (WakeHealth.blocked(
                wanted = prefs.autoStart,
                serviceAlive = RecorderService.alive,
                lastAliveAt = last,
                now = now,
                uptimeMs = android.os.SystemClock.elapsedRealtime(),
            )
        ) {
            prefs.wakeBlocked = true
            wakeSilenceMin = WakeHealth.silenceMinutes(last, now)
        }
        wakeBlocked = prefs.wakeBlocked
    }

    /** «Последний звук на ПК» на экране «Кулон»: по последнему пульсу, который принесла служба. */
    var pcAudio by mutableStateOf(PcAudio.line(prefs.pulse, prefs.lastReportOkAt, System.currentTimeMillis()))
        private set

    // ---- ядро ----
    var coreOnline by mutableStateOf<Boolean?>(null)
        private set
    var coreStatus by mutableStateOf<CoreStatus?>(null)
        private set
    var privacy by mutableStateOf<PrivacyState?>(null)
        private set
    var privacyBusy by mutableStateOf(false)
        private set
    /** Идёт запрос «расшифровать» / «остановить» — кнопки гасим, чтобы не слать дважды. */
    var batchBusy by mutableStateOf(false)
        private set

    // ---- день ----
    var date by mutableStateOf(LocalDate.now())
        private set
    private val dayRequests = DayRequests(date)
    var readingSpeech = false
    var day by mutableStateOf(Loadable<DayFeed>())
        private set

    // ---- разговор ----
    var openedId by mutableStateOf<Long?>(null)
        private set
    var detail by mutableStateOf(Loadable<ConversationDetail>())
        private set
    var transcriptShown by mutableStateOf(false)
        private set

    // ---- звонки с телефона в «Дне» (быстрая дорожка, 1.3.0) ----
    var phoneCalls by mutableStateOf<List<PhoneCall>>(emptyList())
        private set

    /** Что ПК знает о звонке (`GET /ui/api/calls/{id}`), по `call_id`. */
    val callRemote = mutableStateMapOf<String, CallRemote>()

    /** Отказ запуска (409) или сбой связи при запуске — показать в карточке. */
    val callNotice = mutableStateMapOf<String, String>()

    /** Звонки, по которым идёт запрос запуска, — кнопку гасим. */
    val callBusy = mutableStateMapOf<String, Boolean>()
    private var phoneCallsJob: Job? = null
    private var followUpCalls: Job? = null
    private var phoneCallsDate: LocalDate? = null

    // ---- заметки ----
    var notes by mutableStateOf<List<Note>>(emptyList())
        private set
    /** id заметки-метки → разговор, записанный в ту минуту. */
    val momentLinks = mutableStateMapOf<Long, ConversationCard>()

    // ---- поиск ----
    var query by mutableStateOf("")
    var search by mutableStateOf(Loadable<SearchResult>())
        private set

    // ---- хвосты ----
    var tails by mutableStateOf(Loadable<TailsList>())
        private set
    var tailSection by mutableStateOf(TailSection.MINE)

    /** Звонок, на котором открыть «Хвосты» (касание карточки-уведомления). */
    var focusCallId by mutableStateOf<String?>(null)
        private set

    /** Хвосты, по которым идёт запрос, — их кнопки гасим. */
    val tailBusy = mutableStateMapOf<Long, Boolean>()
    var tailUndo by mutableStateOf<TailUndo?>(null)
        private set

    /** «Напомнить сегодня»: id хвоста → время (мс); только телефон. */
    var reminders by mutableStateOf(Reminders.active(prefs.reminders, System.currentTimeMillis()))
        private set

    /** Хвост, для которого открыт выбор времени напоминания. */
    var remindPickFor by mutableStateOf<Tail?>(null)
        private set

    /** Новых хвостов — для значка на вкладке: из статуса ядра, пока его нет — из сигнала службы. */
    val tailsNew: Int get() = coreStatus?.tails?.new ?: tails.value?.counts?.new ?: prefs.tailsNew

    var callbackList by mutableStateOf<List<Callback>>(emptyList())
        private set
    var callLogAllowed by mutableStateOf(false)
        private set

    // ---- звонки ----
    var callsEnabled by mutableStateOf(prefs.callsEnabled)
        private set
    var callsRange by mutableIntStateOf(prefs.callsRange)
        private set
    var callsFolder by mutableStateOf(prefs.callsFolder)
        private set
    var callsStats by mutableStateOf(readCallsStats())
        private set
    var callsSyncing by mutableStateOf(false)
        private set

    // ---- живучесть ----
    var lastExit by mutableStateOf<LastExit?>(null)
        private set
    private var exitAckedAt by mutableLongStateOf(prefs.exitAckedAt)

    /** Красная карточка на главном: систему поймали на принудительной остановке моста. */
    val exitAlert: Boolean
        get() = lastExit?.let { ExitDiagnosis.alert(it.kind, it.atMs, exitAckedAt, bridgeWanted, prefs.enabledAtMs) } == true

    fun ackExit() {
        val at = lastExit?.atMs ?: return
        prefs.exitAckedAt = at
        exitAckedAt = at
    }

    // ---- настройки ----
    var themeMode by mutableIntStateOf(prefs.themeMode)
        private set
    var dynamicColor by mutableStateOf(prefs.dynamicColor)
        private set

    /** Сообщение для снэкбара (одноразовое). */
    var message by mutableStateOf<String?>(null)

    private var pollJob: Job? = null
    private var coreJob: Job? = null
    private val dayCache = HashMap<LocalDate, DayFeed>()

    private fun route() = CoreRoute.shared(prefs.coreUrl, prefs.coreUrlRemote)

    private fun api() = prefs.api()

    /** Ядро сейчас отвечает по запасному адресу — телефон вне домашней сети. */
    var coreViaRemote by mutableStateOf(false)
        private set

    /** Причина отказа ядра — на языке телефона. */
    private fun ApiResult.Fail.text(): String = when (reason) {
        FailReason.UNAUTHORIZED -> ctx.getString(R.string.api_unauthorized)
        FailReason.NOT_FOUND -> ctx.getString(R.string.api_not_found)
        FailReason.HTTP_ERROR -> ctx.getString(R.string.api_http, code ?: 0)
        FailReason.OFFLINE -> ctx.getString(R.string.api_offline)
        FailReason.BAD_RESPONSE -> ctx.getString(R.string.api_bad_response)
    }

    /** Экран на виду: опрашиваем снимок службы и ядро. */
    fun onResume() {
        bridgeWanted = prefs.autoStart
        batteryUnrestricted = Keepalive.ignoresBatteryOptimizations(ctx)
        reloadNotes()
        // Сначала диагноз (по снимку мёртвой службы), потом подъём: иначе
        // свежий снимок сотрёт след того, что мост молчал.
        checkWakeHealth()
        if (bridgeWanted) Watchdog.ensureRunning(ctx, "экран открыт")
        pollJob?.cancel()
        if (!configured) return
        val newDay = syncDay()
        pollWhileVisible()
        if (newDay || tab == Tab.DAY || day.value == null) loadDay()
        reminders = Reminders.active(prefs.reminders, System.currentTimeMillis())
        viewModelScope.launch {
            lastExit = withContext(Dispatchers.IO) { ExitInfo.last(ctx) }
        }
        // Звонки отправляются и при открытии приложения, не только службой.
        syncCalls()
        if (tab == Tab.TAILS) {
            loadTails()
            loadCallbacks()
        }
    }

    private fun pollWhileVisible() {
        RecorderService.screenOpen = true
        pollJob = viewModelScope.launch {
            var tick = 0
            while (isActive) {
                if (RecorderService.alive) {
                    RecorderService.currentSnapshot?.let { snapshot = it }
                } else {
                    // После аварийного выхода последний снимок устарел. Берём реальную очередь.
                    val count = withContext(Dispatchers.IO) {
                        runCatching { RecorderService.audioQueue(ctx).count() }.getOrNull()
                    }
                    snapshot = snapshot.copy(running = false, connected = false, spooled = count ?: snapshot.spooled)
                }
                nowMs = System.currentTimeMillis()
                pcAudio = PcAudio.line(prefs.pulse, prefs.lastReportOkAt, nowMs)
                // Мост должен работать, а не работает — поднимаем сразу, не ждём будильника.
                if (bridgeWanted && !RecorderService.alive && tick % 5 == 0) {
                    Watchdog.ensureRunning(ctx, "экран открыт")
                }
                // Пока идёт расшифровка — ядро раз в 3 с (этап и прогресс), иначе раз в 10 с.
                // Предыдущий опрос ещё висит (ядро не отвечает) — новый не плодим.
                val every = if (coreStatus?.batch?.running == true) 3 else 10
                if (tick > 0 && tick % 10 == 0 && syncDay()) loadDay()
                if (tick % every == 0 && coreJob?.isActive != true) refreshCore()
                // Карточки звонков в «Дне»: доставка — раз в 10 с, идущий разбор — раз в 4 с (контракт v2, п. 3).
                if (tab == Tab.DAY && callsEnabled) {
                    val polling = phoneCalls.any { (callRemote[it.entry.callId] as? CallRemote.Known)?.state?.status == "processing" }
                    if (tick > 0 && tick % (if (polling) 4 else 30) == 0) refreshPhoneCalls()
                }
                tick++
                delay(1_000)
            }
        }
    }

    fun onPause() {
        RecorderService.screenOpen = false
        followUpCalls?.cancel()
        pollJob?.cancel()
    }

    // ---- мост ----

    fun startBridge() {
        if (!configured) { showSettings = true; return }
        prefs.autoStart = true
        bridgeWanted = true
        try {
            RecorderService.start(ctx)
        } catch (e: Exception) {
            prefs.autoStart = false
            bridgeWanted = false
            message = ctx.getString(R.string.bridge_start_failed, e.message ?: "")
        }
    }

    /** Явная досылка ранее записанного. Не запускает BLE, службу и автозапуск. */
    fun sendSavedAudio() {
        if (!configured || bridgeWanted || sendingSaved) return
        sendingSaved = true
        viewModelScope.launch {
            try {
                message = withContext(Dispatchers.IO) {
                    val queue = RecorderService.audioQueue(ctx)
                    val sender = Uploader(prefs.uploadClient(), queue)
                    val retry = UploadRetry()
                    do {
                        val pass = sender.deliver(null, retry, android.os.SystemClock::elapsedRealtime) {
                            isActive && !prefs.autoStart
                        }
                        if (pass.more) delay(100)
                    } while (pass.more)
                    when {
                        queue.count() > 0 -> ctx.getString(R.string.pending_retry)
                        sender.muted + sender.dropped > 0 ->
                            ctx.getString(R.string.pending_partial, sender.sent, sender.muted, sender.dropped)
                        else -> ctx.getString(R.string.pending_sent, sender.sent)
                    }
                }
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                message = ctx.getString(R.string.pending_retry)
            } finally {
                sendingSaved = false
            }
        }
    }

    fun stopBridge() {
        prefs.autoStart = false
        bridgeWanted = false
        RecorderService.stop(ctx)
    }

    // ---- ядро ----

    fun refreshCore() {
        if (!configured) return
        coreJob = viewModelScope.launch {
            val r = withContext(Dispatchers.IO) { api().status() }
            val wasOffline = coreOnline == false || day.error != null
            val firstFailure = coreOnline != false
            coreOnline = r is ApiResult.Ok
            coreViaRemote = coreOnline == true && route().onFallback
            when (r) {
                is ApiResult.Ok -> {
                    if (wasOffline && tab == Tab.DAY && !day.loading) loadDay()
                    val hadStatus = coreStatus != null
                    val previous = coreStatus?.batch?.last?.finishedAt
                    val wasRunning = coreStatus?.batch?.running == true
                    val tailsBefore = coreStatus?.tails
                    coreStatus = r.value
                    // Ядро разобрало новое — открытый список «Хвостов» перечитываем сам.
                    if (tab == Tab.TAILS && tailsBefore != null && r.value.tails != tailsBefore) loadTails()
                    privacy = r.value.privacy ?: privacy
                    if ((wasRunning || (hadStatus && previous != r.value.batch?.last?.finishedAt))
                        && r.value.batch?.running != true) onBatchFinished()
                }
                is ApiResult.Fail -> if (r.code == 401 && firstFailure) message = r.text()
            }
        }
    }

    // ---- расшифровка по кнопке (ядро 1.0.0+) ----

    fun startBatch() {
        if (batchBusy) return
        batchBusy = true
        viewModelScope.launch {
            val r = withContext(Dispatchers.IO) { api().startBatch() }
            message = when (r) {
                is ApiResult.Ok -> {
                    applyBatch(r.value.batch)
                    when {
                        r.value.started -> ctx.getString(R.string.batch_started)
                        r.value.reason == "already_running" -> ctx.getString(R.string.batch_why_running)
                        r.value.reason == "stop_file" -> ctx.getString(R.string.batch_why_paused)
                        else -> ctx.getString(R.string.batch_spawn_failed)
                    }
                }
                is ApiResult.Fail -> batchFailText(r, R.string.batch_failed)
            }
            batchBusy = false
            if (r is ApiResult.Ok && r.value.batch == null) refreshCore()
        }
    }

    fun stopBatch() {
        if (batchBusy) return
        batchBusy = true
        viewModelScope.launch {
            val r = withContext(Dispatchers.IO) { api().stopBatch() }
            message = when (r) {
                is ApiResult.Ok -> {
                    applyBatch(r.value.batch)
                    ctx.getString(if (r.value.stopped) R.string.batch_stopped else R.string.batch_not_stopped)
                }
                is ApiResult.Fail -> batchFailText(r, R.string.batch_stop_failed)
            }
            batchBusy = false
            if (r is ApiResult.Ok && r.value.batch == null) refreshCore()
        }
    }

    private fun batchFailText(r: ApiResult.Fail, template: Int): String =
        if (r.reason == FailReason.OFFLINE) ctx.getString(R.string.batch_offline)
        else ctx.getString(template, r.text())

    /** Состояние расшифровки из ответа start/stop — сразу на экран, не дожидаясь опроса. */
    private fun applyBatch(batch: BatchState?) {
        if (batch == null) return
        val current = coreStatus ?: return
        val wasRunning = current.batch?.running == true
        coreStatus = current.copy(batch = batch)
        if (wasRunning && !batch.running) onBatchFinished()
    }

    /** Расшифровка закончилась: новые разговоры могли лечь в любой день — ленты перечитываем. */
    private fun onBatchFinished() {
        dayCache.keys.retainAll(setOf(date))
        if (day.value != null) loadDay(force = true)
    }

    fun mute(minutes: Int) = privacyCall { it.mute(minutes) }

    fun pausePrivacy() = privacyCall { it.pause() }

    fun unmute() = privacyCall { it.unmute() }

    private fun privacyCall(call: (CoreApi) -> ApiResult<PrivacyState>) {
        privacyBusy = true
        viewModelScope.launch {
            when (val r = withContext(Dispatchers.IO) { call(api()) }) {
                is ApiResult.Ok -> privacy = r.value
                is ApiResult.Fail -> message = r.text()
            }
            privacyBusy = false
        }
    }

    // ---- день ----

    /** Текущая дата обновляется только на видимом экране, без фонового будильника. */
    private fun syncDay(): Boolean {
        val today = LocalDate.now()
        if (!dayRequests.advance(date, today, openedId != null || readingSpeech)) return false
        date = today
        return true
    }

    fun shiftDay(days: Long) {
        val next = date.plusDays(days)
        if (next.isAfter(LocalDate.now())) return
        date = next
        loadDay()
    }

    fun goLatest() {
        val latest = day.value?.latest
        if (latest != null) {
            val target = runCatching { LocalDate.parse(latest) }.getOrNull() ?: return
            if (target.isAfter(LocalDate.now())) return
            date = target
            loadDay()
            return
        }
        // Ядра до 1.6 не сообщают последнюю дату. Поиск только по нажатию.
        if (day.loading) return
        val ticket = dayRequests.begin()
        val origin = date
        day = Loadable(day.value, loading = true)
        viewModelScope.launch {
            for (step in 1L..7L) {
                val target = origin.minusDays(step)
                val result = withContext(Dispatchers.IO) { api().day(target.toString()) }
                if (date != origin || !dayRequests.isCurrent(ticket)) return@launch
                if (result is ApiResult.Fail) {
                    day = Loadable(day.value, error = result.text())
                    return@launch
                }
                if (result is ApiResult.Ok && result.value.conversations.any { it.status == "closed" }) {
                    date = target
                    dayCache[target] = result.value
                    day = Loadable(result.value)
                    refreshPhoneCalls(restart = true)
                    return@launch
                }
            }
            day = Loadable(day.value, error = ctx.getString(R.string.log_no_week))
        }
    }

    fun goToday() {
        date = LocalDate.now()
        loadDay()
    }

    fun loadDay(force: Boolean = false) {
        if (!configured) return
        val ticket = dayRequests.begin()
        val target = date
        refreshPhoneCalls(restart = true)
        val cached = dayCache[target]
        day = Loadable(cached, loading = true)
        viewModelScope.launch {
            val r = withContext(Dispatchers.IO) {
                api().day(target.toString())
            }
            if (target != date || !dayRequests.isCurrent(ticket)) return@launch
            day = when (r) {
                is ApiResult.Ok -> {
                    dayCache[target] = r.value
                    Loadable(r.value)
                }
                is ApiResult.Fail -> Loadable(cached, error = r.text())
            }
            if (force) linkMoments()
        }
    }

    // ---- разговор ----

    /** Не кладём дословный текст в кэш дней и состояние приложения. */
    suspend fun recentSpeech(): Loadable<RecentSpeech> {
        val result = withContext(Dispatchers.IO) { api().recentSpeech() }
        return when (result) {
            is ApiResult.Ok -> Loadable(result.value)
            is ApiResult.Fail -> Loadable(error = result.text())
        }
    }

    fun openConversation(id: Long) {
        openedId = id
        transcriptShown = false
        loadDetail(id, withUtterances = false)
    }

    fun showTranscript() {
        val id = openedId ?: return
        transcriptShown = true
        loadDetail(id, withUtterances = true)
    }

    fun closeConversation() {
        openedId = null
        detail = Loadable()
    }

    private fun loadDetail(id: Long, withUtterances: Boolean) {
        detail = Loadable(detail.value?.takeIf { it.card.id == id }, loading = true)
        viewModelScope.launch {
            val r = withContext(Dispatchers.IO) { api().conversation(id, withUtterances) }
            if (openedId != id) return@launch
            detail = when (r) {
                is ApiResult.Ok -> Loadable(r.value)
                is ApiResult.Fail -> Loadable(error = r.text())
            }
        }
    }

    // ---- заметки ----

    fun reloadNotes() {
        viewModelScope.launch {
            notes = withContext(Dispatchers.IO) { ctx.notesStore().all() }
            linkMoments()
        }
    }

    fun addNote(text: String) {
        if (text.isBlank()) return
        notesIo { it.add(text) }
    }

    fun addMoment(text: String = "") {
        notesIo { ctx.addMoment(text) }
        message = ctx.getString(R.string.moment_saved)
    }

    fun editNote(id: Long, text: String) = notesIo { it.update(id) { n -> n.copy(text = text.trim()) } }

    fun togglePin(note: Note) = notesIo { it.update(note.id) { n -> n.copy(pinned = !n.pinned) } }

    fun toggleDone(note: Note) = notesIo { it.update(note.id) { n -> n.copy(done = !n.done) } }

    var lastDeleted by mutableStateOf<Note?>(null)
        private set

    fun deleteNote(note: Note) {
        lastDeleted = note
        notesIo { it.delete(note.id) }
    }

    fun undoDelete() {
        val note = lastDeleted ?: return
        lastDeleted = null
        notesIo { it.restore(note) }
    }

    private fun notesIo(block: (ru.uzel.bridge.core.NotesStore) -> Any?) {
        viewModelScope.launch {
            notes = withContext(Dispatchers.IO) {
                val store = ctx.notesStore()
                block(store)
                store.all()
            }
            linkMoments()
        }
    }

    /** Подбирает к каждой метке разговор из ленты её дня (ленты кэшируются). */
    private fun linkMoments() {
        if (!configured) return
        val moments = notes.filter { it.moment }
        if (moments.isEmpty()) return
        viewModelScope.launch {
            val zone = ZoneId.systemDefault()
            val byDay = moments.groupBy { Instant.ofEpochMilli(it.createdAt).atZone(zone).toLocalDate() }
            for ((d, list) in byDay) {
                val feed = dayCache[d] ?: withContext(Dispatchers.IO) {
                    (api().day(d.toString()) as? ApiResult.Ok)?.value
                }?.also { dayCache[d] = it } ?: continue
                for (note in list) {
                    conversationAt(feed.conversations, note.createdAt)?.let { momentLinks[note.id] = it }
                }
            }
        }
    }

    // ---- хвосты ----

    /** Открыть «Хвосты» (из уведомления, виджета); [callId] — звонок, на котором встать. */
    fun openTails(callId: String?) {
        if (!configured) { showSettings = true; return }
        tab = Tab.TAILS
        showSettings = false
        tailSection = TailSection.NEW
        focusCallId = callId
        loadTails()
        loadCallbacks()
    }

    fun clearFocus() {
        focusCallId = null
    }

    fun loadTails() {
        tails = Loadable(tails.value, loading = true)
        viewModelScope.launch {
            val r = withContext(Dispatchers.IO) {
                api().tails(status = "all", source = "all", limit = 1000).also { if (it is ApiResult.Ok) TailsWidget.save(ctx, it.value) }
            }
            tails = when (r) {
                is ApiResult.Ok -> Loadable(r.value)
                // Старое ядро без хвостов — 404: говорим прямо, а не «не найдено».
                is ApiResult.Fail -> Loadable(
                    tails.value,
                    error = if (r.reason == FailReason.NOT_FOUND) ctx.getString(R.string.tails_old_core) else r.text(),
                )
            }
        }
    }

    fun tailAction(tail: Tail, action: TailAction) {
        if (tailBusy[tail.id] == true) return
        tailBusy[tail.id] = true
        viewModelScope.launch {
            val r = withContext(Dispatchers.IO) { api().tailAction(tail.id, action) }
            tailBusy.remove(tail.id)
            when (r) {
                is ApiResult.Ok -> {
                    replaceTail(r.value)
                    val text = ctx.getString(
                        when (action) {
                            TailAction.ACCEPT -> R.string.tail_done_accept
                            TailAction.DISMISS -> R.string.tail_done_dismiss
                            TailAction.DELEGATE -> R.string.tail_done_delegate
                            TailAction.DONE -> R.string.tail_done_done
                            TailAction.REOPEN -> R.string.tail_done_reopen
                            TailAction.FLIP -> R.string.tail_done_flip
                        },
                    )
                    // Отменить можно «сделано» и «не задача»: вернуть в работу. Вернуть
                    // в «Новые» контракт не умеет — reopen даёт «open».
                    if (action == TailAction.DONE || action == TailAction.DISMISS) {
                        tailUndo = TailUndo(tail, text)
                    } else {
                        message = text
                    }
                    loadTails()
                }
                // С4: строка остаётся на прежней стороне — список не трогаем, действие можно повторить.
                is ApiResult.Fail -> message = if (action == TailAction.FLIP && r.reason == FailReason.OFFLINE) {
                    ctx.getString(R.string.tail_flip_offline)
                } else {
                    ctx.getString(R.string.tail_action_failed, r.text())
                }
            }
        }
    }

    // ---- «Напомнить сегодня» (Н1) ----

    /** Кнопка в карточке хвоста: нет напоминания — выбрать время, есть — отменить. */
    fun toggleReminder(t: Tail) {
        if (reminders.containsKey(t.id)) {
            TailReminder.cancel(ctx, t.id)
            reminders = Reminders.active(prefs.reminders, System.currentTimeMillis())
            message = ctx.getString(R.string.reminder_cancelled)
        } else {
            remindPickFor = t
        }
    }

    fun closeReminderPick() {
        remindPickFor = null
    }

    fun setReminder(t: Tail, hour: Int, minute: Int) {
        remindPickFor = null
        val now = System.currentTimeMillis()
        val at = Reminders.todayAt(now, hour, minute, ZoneId.systemDefault())
        if (at == null) {
            message = ctx.getString(R.string.reminder_past)
            return
        }
        TailReminder.schedule(ctx, t.id, at)
        reminders = Reminders.active(prefs.reminders, now)
        message = if (Keepalive.canPostNotifications(ctx)) {
            ctx.getString(R.string.reminder_set, hm(at))
        } else {
            ctx.getString(R.string.reminder_no_notifications)
        }
    }

    // ---- звонки с телефона в «Дне» ----

    /**
     * Перечитать найденные звонки за выбранный день и спросить ПК о доставленных.
     * Итог, который уже не изменится (`analysed`, `empty`), повторно не спрашиваем.
     */
    fun refreshPhoneCalls(restart: Boolean = false) {
        if (!callsEnabled) {
            phoneCallsJob?.cancel()
            phoneCalls = emptyList()
            return
        }
        if (restart) phoneCallsJob?.cancel() else if (phoneCallsJob?.isActive == true) return
        val target = date
        if (phoneCallsDate != target) phoneCalls = emptyList()
        phoneCallsJob = viewModelScope.launch {
            val list = withContext(Dispatchers.IO) {
                val journal = CallsSync.journal(ctx)
                CallsSync.ledger(ctx).onDay(target, ZoneId.systemDefault()).mapNotNull {
                    val status = journal.entry(it.callId)?.status
                    if (status == CallJournal.MUTED) null else PhoneCall(it, status == CallJournal.SENT)
                }
            }
            if (target != date) return@launch
            phoneCalls = list
            phoneCallsDate = target
            for (c in list) {
                if (!c.delivered) continue
                val known = (callRemote[c.entry.callId] as? CallRemote.Known)?.state?.status
                if (known == "analysed" || known == "empty") continue
                fetchCallState(c.entry.callId)
            }
        }
    }

    private suspend fun fetchCallState(id: String) {
        val r = withContext(Dispatchers.IO) { api().callState(id) }
        callRemote[id] = when (r) {
            is ApiResult.Ok -> CallRemote.Known(r.value)
            is ApiResult.Fail -> when (r.reason) {
                FailReason.NOT_FOUND -> CallRemote.Missing
                FailReason.OFFLINE -> CallRemote.Offline
                // 401, 5xx, странный ответ — остаёмся при прежнем знании.
                else -> callRemote[id] ?: CallRemote.Unknown
            }
        }
        // Разбор пошёл или закончился — прежний отказ больше не к месту.
        if (r is ApiResult.Ok && r.value.status in setOf("processing", "analysed", "empty")) callNotice.remove(id)
    }

    /** «Разобрать звонок сейчас» / «Повторить разбор». */
    fun processCall(id: String) {
        if (callBusy[id] == true) return
        callBusy[id] = true
        callNotice.remove(id)
        viewModelScope.launch {
            when (val r = withContext(Dispatchers.IO) { api().processCall(id) }) {
                is ApiResult.Ok -> if (r.value.started) {
                    // Ядро могло ещё не перевести звонок в processing — показываем ход сразу, опрос поправит.
                    (callRemote[id] as? CallRemote.Known)?.let {
                        callRemote[id] = CallRemote.Known(it.state.copy(status = "processing", canProcess = false, error = null))
                    }
                } else {
                    // D3: отказ — сам не стартует, кнопка остаётся для повтора.
                    callNotice[id] = callRefusalText(r.value.reason, r.value.message)
                    fetchCallState(id)
                }
                is ApiResult.Fail -> {
                    callNotice[id] = when (r.reason) {
                        FailReason.OFFLINE -> ctx.getString(R.string.pc_link_lost)
                        FailReason.NOT_FOUND -> ctx.getString(R.string.call_old_core)
                        else -> ctx.getString(R.string.call_start_failed, r.text())
                    }
                    fetchCallState(id)
                }
            }
            callBusy.remove(id)
        }
    }

    /** Причина отказа → текст на языке телефона; незнакомая — текст ядра как есть. */
    fun callRefusalText(reason: String?, coreMessage: String?): String = when (reason) {
        "gpu_busy" -> ctx.getString(R.string.call_why_gpu)
        "already_running" -> ctx.getString(R.string.call_why_running)
        "stop_file" -> ctx.getString(R.string.batch_why_paused)
        "not_ready" -> coreMessage ?: ctx.getString(R.string.call_why_not_ready)
        else -> coreMessage ?: ctx.getString(R.string.call_why_other)
    }

    fun undoTail() {
        val u = tailUndo ?: return
        tailUndo = null
        tailAction(u.before, TailAction.REOPEN)
    }

    fun tailUndoShown() {
        tailUndo = null
    }

    private fun replaceTail(t: Tail) {
        val list = tails.value ?: return
        tails = tails.copy(value = list.copy(items = list.items.map { if (it.id == t.id) t else it }))
    }

    /** «Перезвонить» — по журналу вызовов на телефоне. */
    fun loadCallbacks() {
        viewModelScope.launch {
            val allowed = callsEnabled && CallsSync.canReadCallLog(ctx)
            callLogAllowed = allowed
            if (!allowed) {
                callbackList = emptyList()
                return@launch
            }
            val found = withContext(Dispatchers.IO) {
                val now = System.currentTimeMillis()
                callbacks(CallsSync.readCallLog(ctx, now - CALLBACK_WINDOW_MS - 24 * 3_600_000L), now, prefs.hiddenCallbacks)
            }
            if (callsEnabled) callbackList = found
        }
    }

    fun hideCallback(cb: Callback) {
        // Ключи пропущенных старше окна в 7 дней больше не нужны.
        prefs.hiddenCallbacks = pruneHidden(prefs.hiddenCallbacks, System.currentTimeMillis()) + cb.hideKey
        callbackList = callbackList - cb
    }

    // ---- звонки ----

    private fun readCallsStats() =
        CallsStats(prefs.callsSent, prefs.callsWaiting, prefs.callsErrors, prefs.callsCheckedAt)

    /** Счётчики пишет и служба — перечитать, когда открыли настройки. */
    fun refreshCallsStats() {
        callsStats = readCallsStats()
    }

    /** Разрешения получены (или нет) — включить функцию. */
    fun enableCalls(granted: Boolean) {
        if (!granted) return
        prefs.callsEnabledAt = System.currentTimeMillis()
        prefs.callsEnabled = true
        callsEnabled = true
        syncCalls()
        loadCallbacks()
    }

    fun disableCalls() {
        prefs.callsEnabled = false
        callsEnabled = false
        followUpCalls?.cancel()
        phoneCallsJob?.cancel()
        phoneCalls = emptyList()
        callLogAllowed = false
        callbackList = emptyList()
        callsFolder = prefs.callsFolder
    }

    fun chooseCallsRange(range: Int) {
        prefs.callsRange = range
        callsRange = range
        syncCalls()
    }

    fun editCallsFolder(folder: String) {
        // Промежуточный текст не меняет папку работающей службы.
        callsFolder = folder
    }

    fun applyCallsFolder() {
        val path = normalCallFolder(callsFolder) ?: return
        prefs.callsFolder = path
        callsFolder = path
        syncCalls()
    }

    fun syncCalls() {
        if (!configured || !prefs.callsEnabled || callsSyncing) return
        followUpCalls?.cancel()
        callsSyncing = true
        viewModelScope.launch {
            try {
                val recheck = withContext(Dispatchers.IO) { CallsSync.runOnce(ctx) }
                callsStats = readCallsStats()
                if (tab == Tab.DAY && callsEnabled) refreshPhoneCalls(restart = true)
                if (recheck && !bridgeWanted && RecorderService.screenOpen) {
                    followUpCalls = viewModelScope.launch {
                        delay(CallScanSchedule.STABLE_MS)
                        if (!bridgeWanted && RecorderService.screenOpen && callsEnabled) {
                            followUpCalls = null
                            syncCalls()
                        }
                    }
                }
            } finally {
                callsSyncing = false
            }
        }
    }

    // ---- поиск ----

    fun runSearch() {
        val q = query.trim()
        if (q.isEmpty()) return
        search = Loadable(search.value, loading = true)
        viewModelScope.launch {
            val r = withContext(Dispatchers.IO) { api().search(q) }
            search = when (r) {
                is ApiResult.Ok -> Loadable(r.value)
                is ApiResult.Fail -> Loadable(error = r.text())
            }
        }
    }

    // ---- настройки ----

    fun saveConnection(url: String, remoteUrl: String, uid: String, token: String): Boolean {
        if (sendingSaved || !Pairing.validBase(url) || (remoteUrl.isNotBlank() && !Pairing.validBase(remoteUrl))) return false
        val first = !configured
        prefs.saveConnection(url.trim().removeSuffix("/"), remoteUrl.trim().removeSuffix("/"),
            uid.trim().ifEmpty { Prefs.DEFAULT_UID }, token.trim())
        configured = true
        coreJob?.cancel()
        coreOnline = null
        coreStatus = null
        dayCache.clear()
        momentLinks.clear()
        if (first) {
            tab = Tab.HOME
            showSettings = false
            message = ctx.getString(R.string.saved)
            onResume()
        } else {
            refreshCore()
            loadDay()
        }
        // Меняем сетевой клиент без обрыва BLE и паузы в записи.
        if (bridgeWanted) {
            try {
                RecorderService.reload(ctx)
            } catch (e: Exception) {
                message = ctx.getString(R.string.bridge_start_failed, e.message ?: "")
            }
        }
        return true
    }

    fun setTheme(mode: Int) {
        prefs.themeMode = mode
        themeMode = mode
    }

    fun setDynamic(on: Boolean) {
        prefs.dynamicColor = on
        dynamicColor = on
    }

    // ---- прошивка кулона ----

    /** Что сейчас с обновлением прошивки; null — не запускалось. */
    var firmwareState by mutableStateOf<String?>(null)
        private set
    var firmwareBusy by mutableStateOf(false)
        private set

    /**
     * Обновление по воздуху из zip-пакета прошивки УЗЛА. Мост на это время
     * выключается (кулон держит одно соединение) и включается сам по окончании.
     */
    fun updateFirmware(zip: android.net.Uri) {
        val address = prefs.pendantAddress
        if (address == null) {
            message = ctx.getString(R.string.pendant_unknown)
            return
        }
        if (firmwareBusy) return
        firmwareBusy = true
        val bridgeWasOn = prefs.autoStart
        if (bridgeWasOn) {
            prefs.autoStart = false  // иначе сторож поднимет мост посреди заливки
            RecorderService.stop(ctx)
        }
        val update = FirmwareUpdate(ctx) { state -> firmwareState = state }
        update.onFinished = {
            firmwareBusy = false
            if (bridgeWasOn) startBridge()
        }
        viewModelScope.launch {
            delay(1_500)  // мост отпускает соединение не мгновенно
            try {
                update.start(address, zip)
            } catch (e: Exception) {
                firmwareState = ctx.getString(R.string.fw_not_started, e.message ?: "")
                update.onFinished?.invoke()
            }
        }
    }
}
