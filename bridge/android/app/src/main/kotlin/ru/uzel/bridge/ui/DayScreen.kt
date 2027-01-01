package ru.uzel.bridge.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Call
import androidx.compose.material.icons.rounded.ChevronLeft
import androidx.compose.material.icons.rounded.ChevronRight
import androidx.compose.material.icons.rounded.Forum
import androidx.compose.material.icons.rounded.Lightbulb
import androidx.compose.material.icons.rounded.RadioButtonUnchecked
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.LoadingIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.foundation.text.TextAutoSize
import androidx.compose.ui.unit.sp
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import ru.uzel.bridge.AppViewModel
import ru.uzel.bridge.PhoneCall
import ru.uzel.bridge.R
import ru.uzel.bridge.core.CallButton
import ru.uzel.bridge.core.CallCardKind
import ru.uzel.bridge.core.CallRemote
import ru.uzel.bridge.core.ConversationCard
import ru.uzel.bridge.core.FactItem
import ru.uzel.bridge.core.TaskItem
import ru.uzel.bridge.core.callCardView
import ru.uzel.bridge.core.dayLog
import ru.uzel.bridge.Tab
import androidx.compose.runtime.remember
import androidx.compose.runtime.mutableStateOf
import androidx.compose.foundation.lazy.itemsIndexed
import java.time.LocalDate

@OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun DayScreen(vm: AppViewModel) {
    val state = vm.day
    val feed = state.value
    val log = remember(feed) { feed?.dayLog().orEmpty() }
    val showShort = remember(vm.date) { mutableStateOf(false) }
    val showSpeech = remember(vm.date) { mutableStateOf(false) }
    val canRead = feed?.freshText == true && vm.date == LocalDate.now() && vm.configured
    if (showSpeech.value && vm.configured && (canRead || vm.readingSpeech)) RecentSpeechSheet(vm) { showSpeech.value = false }
    PullToRefreshBox(
        isRefreshing = state.loading && feed != null,
        onRefresh = { vm.loadDay(force = true) },
        modifier = Modifier.fillMaxSize(),
    ) {
        LazyColumn(
            Modifier.fillMaxSize(),
            contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 96.dp),
        ) {
            item { DateBar(vm) }
            state.error?.let { err ->
                item {
                    ErrorBanner(err, Modifier.padding(top = 8.dp))
                    TextButton(onClick = { vm.loadDay() }, enabled = !state.loading, modifier = Modifier.fillMaxWidth()) {
                        Text(stringResource(R.string.retry_day))
                    }
                }
            }
            val pendingCalls = vm.phoneCalls.filter {
                val status = (vm.callRemote[it.entry.callId] as? CallRemote.Known)?.state?.status
                status != "empty" && status != "analysed"
            }
            if (vm.bridgeWanted && vm.snapshot.waitingForBluetooth && vm.date == LocalDate.now()) {
                item {
                    FilledTonalButton(onClick = { vm.tab = Tab.HOME }, modifier = Modifier.fillMaxWidth()) {
                        Text(stringResource(R.string.day_radio_off))
                    }
                }
            }
            if (!vm.bridgeWanted && vm.date == LocalDate.now()) {
                item {
                    FilledTonalButton(onClick = { vm.tab = Tab.HOME }, modifier = Modifier.fillMaxWidth()) {
                        val waiting = vm.snapshot.spooled
                        Text(if (waiting == 0) stringResource(R.string.log_paused)
                            else stringResource(R.string.queue_hint, waiting))
                    }
                }
            }
            if (canRead) item {
                TextButton(onClick = { showSpeech.value = true }, modifier = Modifier.fillMaxWidth()) {
                    Text(stringResource(R.string.fresh_button))
                }
            }
            if (feed == null && state.loading) {
                item {
                    Column(Modifier.fillMaxWidth().padding(48.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                        LoadingIndicator()
                    }
                }
            } else if (feed != null && log.isEmpty()) {
                item {
                    EmptyState(Icons.Rounded.Forum, stringResource(R.string.log_none),
                        stringResource(R.string.log_wait))
                    if (feed.latest != feed.date && (feed.latest != null || vm.date == LocalDate.now())) {
                        FilledTonalButton(onClick = vm::goLatest, modifier = Modifier.fillMaxWidth()) {
                            Text(stringResource(if (feed.latest == null) R.string.log_week else R.string.log_latest))
                        }
                    }
                }
            }
            if (log.isNotEmpty()) {
                item { SectionHeader(stringResource(R.string.log_events), trailing = log.size.toString()) }
                itemsIndexed(log, key = { index, card -> "e-$index-${card.id}" }) { _, card ->
                    ConversationRow(card, compact = true) { vm.openConversation(card.id) }
                }
            }
            if (pendingCalls.isNotEmpty()) {
                item { SectionHeader(stringResource(R.string.section_phone_calls), trailing = pendingCalls.size.toString()) }
                items(pendingCalls, key = { "pc" + it.entry.callId }) { PhoneCallCard(vm, it) }
            }
            val rest = feed?.conversations.orEmpty().filter {
                it.status !in listOf("closed", "thin", "empty", "noise") }
            if (rest.isNotEmpty()) {
                item { SectionHeader(stringResource(R.string.log_processing), trailing = rest.size.toString()) }
                items(rest, key = { "pending" + it.id }) { card ->
                    ConversationRow(card) { vm.openConversation(card.id) }
                }
            }
            val short = feed?.conversations.orEmpty().filter {
                it.utterances > 0 && (it.status in listOf("thin", "noise") ||
                    (it.status == "closed" && it.summary.isNullOrBlank()))
            }
            if (short.isNotEmpty()) {
                item {
                    TextButton(onClick = { showShort.value = !showShort.value }) {
                        Text(stringResource(if (showShort.value) R.string.log_hide else R.string.log_short, short.size))
                    }
                }
                if (showShort.value) items(short, key = { "short" + it.id }) { card ->
                    ConversationRow(card) { vm.openConversation(card.id) }
                }
            }
            if (feed?.agent in listOf("codex", "compatible")) {
                item {
                    val agent = if (feed?.agent == "codex") "Codex" else stringResource(R.string.fresh_custom_agent)
                    Text(stringResource(R.string.log_agent, agent),
                    modifier = Modifier.padding(vertical = 10.dp), style = MaterialTheme.typography.bodySmall) }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class, ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun PhoneCallCard(vm: AppViewModel, call: PhoneCall) {
    val scheme = MaterialTheme.colorScheme
    val e = call.entry
    val id = e.callId
    val remote = vm.callRemote[id] ?: CallRemote.Unknown
    val view = callCardView(call.delivered, remote)
    val st = (remote as? CallRemote.Known)?.state
    val busy = vm.callBusy[id] == true
    val borderAccent = when (view.kind) {
        CallCardKind.DONE -> scheme.primary.copy(alpha = 0.42f)
        CallCardKind.FAILED -> scheme.error.copy(alpha = 0.45f)
        else -> scheme.outlineVariant
    }
    Surface(
        shape = InstrumentRadius,
        color = scheme.surfaceContainer,
        border = BorderStroke(1.dp, borderAccent),
        modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
    ) {
        Column(Modifier.padding(14.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Surface(shape = RoundedCornerShape(10.dp), color = scheme.primary.copy(alpha = 0.14f)) {
                    Icon(Icons.Rounded.Call, null, tint = scheme.primary, modifier = Modifier.padding(8.dp).size(17.dp))
                }
                Spacer(Modifier.size(12.dp))
                Column(Modifier.weight(1f)) {
                    Text(
                        e.name ?: e.number ?: stringResource(R.string.tails_unknown_person),
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        listOfNotNull(hm(e.startedAtMs), e.durationS?.let(::clock)).joinToString(" · "),
                        style = MaterialTheme.typography.labelSmall.copy(fontFamily = FontFamily.Monospace),
                        color = scheme.onSurfaceVariant,
                    )
                }
            }
            val line = when (view.kind) {
                CallCardKind.WAIT_UPLOAD -> stringResource(R.string.call_wait_upload)
                CallCardKind.CHECKING -> stringResource(R.string.call_checking)
                CallCardKind.OFFLINE -> stringResource(R.string.pc_link_lost)
                CallCardKind.OLD_CORE -> stringResource(R.string.call_old_core)
                CallCardKind.PROCESSING -> stringResource(R.string.call_processing)
                CallCardKind.FAILED -> stringResource(R.string.call_failed)
                CallCardKind.EMPTY -> stringResource(R.string.call_empty)
                CallCardKind.UNKNOWN -> stringResource(R.string.call_unknown_state, st?.status ?: "")
                CallCardKind.READY, CallCardKind.DONE -> null
            }
            if (line != null) {
                Spacer(Modifier.height(10.dp))
                Text(
                    line,
                    style = MaterialTheme.typography.bodyMedium,
                    color = if (view.kind == CallCardKind.FAILED) scheme.error else scheme.onSurfaceVariant,
                )
            }
            if (view.kind == CallCardKind.PROCESSING) {
                Spacer(Modifier.height(8.dp))
                LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
            }
            if (view.kind == CallCardKind.FAILED) {
                st?.error?.let {
                    Spacer(Modifier.height(4.dp))
                    Text(stringResource(R.string.call_failed_reason, it), style = MaterialTheme.typography.bodySmall, color = scheme.onSurfaceVariant)
                }
            }
            if (view.kind == CallCardKind.DONE) {
                st?.summary?.let {
                    Spacer(Modifier.height(8.dp))
                    Text(it, style = MaterialTheme.typography.bodyMedium, maxLines = 4, overflow = TextOverflow.Ellipsis)
                }
            }
            val refusal = st?.takeIf { !it.canProcess && (it.reason != null || it.message != null) }
                ?.takeIf { view.kind == CallCardKind.READY || view.kind == CallCardKind.FAILED }
            val notice = vm.callNotice[id] ?: refusal?.let { vm.callRefusalText(it.reason, it.message) }
            if (notice != null) {
                Spacer(Modifier.height(8.dp))
                Text(notice, style = MaterialTheme.typography.bodyMedium, color = scheme.tertiary)
            }
            if (view.button != CallButton.NONE) {
                Spacer(Modifier.height(12.dp))
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    when (view.button) {
                        CallButton.PROCESS -> Button(
                            onClick = { vm.processCall(id) },
                            enabled = view.enabled && !busy,
                            shapes = ButtonDefaults.shapes(),
                        ) { Text(stringResource(R.string.call_process)) }
                        CallButton.RETRY -> Button(
                            onClick = { vm.processCall(id) },
                            enabled = view.enabled && !busy,
                            shapes = ButtonDefaults.shapes(),
                        ) { Text(stringResource(R.string.call_retry)) }
                        CallButton.OPEN -> FilledTonalButton(
                            onClick = { st?.conversationId?.let(vm::openConversation) },
                            enabled = view.enabled,
                            shapes = ButtonDefaults.shapes(),
                        ) { Text(stringResource(R.string.call_open_result)) }
                        CallButton.NONE -> Unit
                    }
                }
            }
        }
    }
}

private fun clock(seconds: Long): String = "%d:%02d".format(java.util.Locale.ROOT, seconds / 60, seconds % 60)

@Composable
private fun DateBar(vm: AppViewModel) {
    val today = vm.date == LocalDate.now()
    val scheme = MaterialTheme.colorScheme
    Surface(
        shape = InstrumentRadius,
        color = scheme.surfaceContainer,
        border = instrumentBorder(),
        modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
    ) {
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            FilledTonalIconButton(onClick = { vm.shiftDay(-1) }) {
                Icon(Icons.Rounded.ChevronLeft, stringResource(R.string.prev_day))
            }
            Text(
                if (compactPhone() && !today) vm.date.format(java.time.format.DateTimeFormatter.ofPattern("dd.MM.yyyy"))
                else dayTitle(LocalResources.current, vm.date),
                style = MaterialTheme.typography.titleSmall,
                autoSize = TextAutoSize.StepBased(10.sp, 15.sp),
                fontWeight = FontWeight.Bold,
                modifier = Modifier.weight(1f).padding(horizontal = 6.dp),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (!today) TextButton(onClick = vm::goToday) { Text(stringResource(R.string.today)) }
            FilledTonalIconButton(onClick = { vm.shiftDay(1) }, enabled = !today) {
                Icon(Icons.Rounded.ChevronRight, stringResource(R.string.next_day))
            }
        }
    }
}

@Composable
private fun Totals(conversations: Int, speech: String, tasks: Int, facts: Int) {
    Row(Modifier.fillMaxWidth().padding(top = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        TotalPill("$conversations", stringResource(R.string.total_conversations), Modifier.weight(1f))
        TotalPill(speech, stringResource(R.string.total_speech), Modifier.weight(1f))
        TotalPill("$tasks", stringResource(R.string.total_tasks), Modifier.weight(1f))
        TotalPill("$facts", stringResource(R.string.total_facts), Modifier.weight(1f))
    }
}

@Composable
private fun TotalPill(value: String, label: String, modifier: Modifier) {
    val scheme = MaterialTheme.colorScheme
    Surface(
        modifier,
        shape = RoundedCornerShape(14.dp),
        color = scheme.surfaceContainer,
        border = instrumentBorder(),
    ) {
        Column(Modifier.padding(vertical = 10.dp, horizontal = 6.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            Text(
                value,
                style = MaterialTheme.typography.titleMedium.copy(fontFamily = FontFamily.Monospace, fontFeatureSettings = "tnum"),
                fontWeight = FontWeight.Bold,
                maxLines = 1,
            )
            Text(label, style = MaterialTheme.typography.labelSmall, color = scheme.onSurfaceVariant, maxLines = 1)
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun ConversationRow(card: ConversationCard, compact: Boolean = false, onClick: () -> Unit) {
    val scheme = MaterialTheme.colorScheme
    val res = LocalResources.current
    val analysed = card.status == "closed" && card.summary != null
    Row(Modifier.fillMaxWidth().height(IntrinsicSize.Min).padding(vertical = 5.dp)) {
        // Техническая колонка таймлайна.
        Column(
            Modifier.width(56.dp).fillMaxHeight().padding(top = 6.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Text(
                card.started,
                style = MaterialTheme.typography.labelMedium.copy(fontFamily = FontFamily.Monospace),
                fontWeight = FontWeight.Bold,
                color = if (analysed) scheme.primary else scheme.onSurface,
            )
            if (card.ended.isNotBlank() && card.ended != card.started) Text(
                card.ended,
                style = MaterialTheme.typography.labelSmall.copy(fontFamily = FontFamily.Monospace),
                color = scheme.onSurfaceVariant,
            )
            Spacer(Modifier.height(6.dp))
            Box(Modifier.width(1.5.dp).weight(1f).background(scheme.outlineVariant))
        }
        Surface(
            onClick = onClick,
            shape = InstrumentRadius,
            color = if (analysed) scheme.surfaceContainer else scheme.surfaceContainerLow,
            border = instrumentBorder(),
            modifier = Modifier.weight(1f),
        ) {
            Column(Modifier.padding(14.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        if (compact) stringResource(if (card.source == "call") R.string.log_call else R.string.log_pendant, card.id)
                        else card.duration + " · " + statusLabel(res, card.status),
                        style = MaterialTheme.typography.labelSmall.copy(fontFamily = FontFamily.Monospace),
                        color = if (analysed) scheme.primary else scheme.onSurfaceVariant,
                        modifier = Modifier.weight(1f),
                    )
                }
                if (!compact && (card.tasks > 0 || card.facts > 0)) {
                    Spacer(Modifier.height(6.dp))
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        if (card.tasks > 0) CountBadge(res.count(R.plurals.tasks, card.tasks))
                        if (card.facts > 0) CountBadge(res.count(R.plurals.facts, card.facts))
                    }
                }
                Spacer(Modifier.height(6.dp))
                Text(
                    card.summary ?: stringResource(R.string.no_summary, res.count(R.plurals.utterances, card.utterances)),
                    style = MaterialTheme.typography.bodyMedium,
                    color = if (card.summary != null) scheme.onSurface else scheme.onSurfaceVariant,
                    maxLines = if (compact) 10 else 4,
                    overflow = TextOverflow.Ellipsis,
                )
                if (!compact && (card.tags.isNotEmpty() || card.participants.isNotEmpty())) {
                    Spacer(Modifier.height(8.dp))
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        (card.participants + card.tags).take(6).forEach { Tag(it) }
                    }
                }
            }
        }
    }
}

@Composable
private fun CountBadge(text: String) {
    val scheme = MaterialTheme.colorScheme
    Surface(
        shape = CircleShape,
        color = scheme.primary.copy(alpha = 0.12f),
        border = BorderStroke(1.dp, scheme.primary.copy(alpha = 0.3f)),
    ) {
        Text(
            text,
            style = MaterialTheme.typography.labelSmall.copy(fontFamily = FontFamily.Monospace),
            color = scheme.primary,
            fontWeight = FontWeight.SemiBold,
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp),
        )
    }
}

@Composable
fun Tag(text: String) {
    val scheme = MaterialTheme.colorScheme
    Surface(
        shape = RoundedCornerShape(6.dp),
        color = scheme.surfaceContainerHigh,
        border = BorderStroke(1.dp, scheme.outlineVariant),
    ) {
        Text(
            text,
            style = MaterialTheme.typography.labelSmall,
            color = scheme.onSurfaceVariant,
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
        )
    }
}

@Composable
fun TaskRow(task: TaskItem, onOpen: (Long) -> Unit) {
    val scheme = MaterialTheme.colorScheme
    Surface(
        shape = InstrumentRadius,
        color = scheme.surfaceContainer,
        border = instrumentBorder(),
        modifier = Modifier.fillMaxWidth().padding(vertical = 3.dp)
            .clickable(enabled = task.conversationId != null) { task.conversationId?.let(onOpen) },
    ) {
        Row(Modifier.padding(13.dp), verticalAlignment = Alignment.Top) {
            Icon(Icons.Rounded.RadioButtonUnchecked, null, tint = scheme.primary, modifier = Modifier.size(20.dp))
            Spacer(Modifier.size(10.dp))
            Column(Modifier.weight(1f)) {
                Text(task.text, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium)
                val who = task.assignee?.let { stringResource(R.string.task_who, it) }
                val due = task.due?.let { stringResource(R.string.task_due, it) }
                val meta = listOfNotNull(who, due)
                if (meta.isNotEmpty()) {
                    Spacer(Modifier.height(3.dp))
                    Text(
                        meta.joinToString(" · "),
                        style = MaterialTheme.typography.labelSmall.copy(fontFamily = FontFamily.Monospace),
                        color = scheme.onSurfaceVariant,
                    )
                }
            }
        }
    }
}

@Composable
fun FactRow(fact: FactItem) {
    val scheme = MaterialTheme.colorScheme
    Row(Modifier.fillMaxWidth().padding(vertical = 6.dp, horizontal = 4.dp), verticalAlignment = Alignment.Top) {
        Icon(Icons.Rounded.Lightbulb, null, tint = scheme.tertiary, modifier = Modifier.size(18.dp))
        Spacer(Modifier.size(10.dp))
        Text(fact.text, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
        fact.said?.let {
            Spacer(Modifier.size(8.dp))
            Text(it, style = MaterialTheme.typography.labelSmall.copy(fontFamily = FontFamily.Monospace), color = scheme.primary)
        }
    }
}
