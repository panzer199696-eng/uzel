package ru.uzel.bridge.ui

import android.Manifest
import android.content.Intent
import android.content.res.Resources
import android.net.Uri
import android.os.Build
import android.text.format.DateFormat
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.animateColorAsState
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.PhoneMissed
import androidx.compose.material.icons.rounded.Alarm
import androidx.compose.material.icons.rounded.AlarmOn
import androidx.compose.material.icons.rounded.Call
import androidx.compose.material.icons.rounded.Forum
import androidx.compose.material.icons.rounded.RadioButtonUnchecked
import androidx.compose.material.icons.rounded.TaskAlt
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LoadingIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TimePicker
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.material3.rememberTimePickerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay
import ru.uzel.bridge.AppViewModel
import ru.uzel.bridge.Keepalive
import ru.uzel.bridge.R
import ru.uzel.bridge.TailSection
import ru.uzel.bridge.core.Callback
import ru.uzel.bridge.core.Reminders
import ru.uzel.bridge.core.Tail
import ru.uzel.bridge.core.TailAction
import ru.uzel.bridge.core.TailGroup
import ru.uzel.bridge.core.TailView
import ru.uzel.bridge.core.groupByCall
import java.time.LocalDate
import java.time.ZoneId

private class TailsModel(items: List<Tail>, val callbacks: List<Callback>) {
    val fresh: List<TailGroup> = groupByCall(TailView.fresh(items))
    val freshCount = fresh.sumOf { it.items.size }
    val groups = mapOf(
        TailSection.NEW to fresh,
        TailSection.PERSONAL to groupByCall(items.filter { it.status == "personal" }),
        TailSection.REVIEW to groupByCall(items.filter { it.status == "review" }),
        TailSection.FILTERED to groupByCall(items.filter { it.status == "filtered" }),
    )
    val mine = TailView.mine(items)
    val theirs = TailView.theirs(items)

    fun count(s: TailSection) = when (s) {
        TailSection.NEW -> freshCount
        TailSection.PERSONAL, TailSection.REVIEW, TailSection.FILTERED -> groups.getValue(s).sumOf { it.items.size }
        TailSection.MINE -> mine.size
        TailSection.THEIRS -> theirs.size
        TailSection.CALLBACKS -> callbacks.size
    }
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun TailsScreen(vm: AppViewModel, openIntent: (Intent) -> Unit) {
    LaunchedEffect(Unit) {
        vm.loadTails()
        vm.loadCallbacks()
    }
    val state = vm.tails
    val model = remember(state.value, vm.callbackList) { TailsModel(state.value?.items.orEmpty(), vm.callbackList) }
    val wide = twoPanels()
    val freshList = rememberLazyListState()
    val lead = 1 + (if (state.error != null) 1 else 0)

    val ctx = LocalContext.current
    val askNotifications = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { }
    val picking = vm.remindPickFor
    LaunchedEffect(picking?.id) {
        if (picking != null && Build.VERSION.SDK_INT >= 33 && !Keepalive.canPostNotifications(ctx)) {
            askNotifications.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }
    if (picking != null) ReminderPicker(vm, picking)

    LaunchedEffect(vm.focusCallId, model) {
        val id = vm.focusCallId ?: return@LaunchedEffect
        val i = model.fresh.indexOfFirst { it.callId == id }
        if (i >= 0) freshList.animateScrollToItem(lead + i)
        if (state.value != null) {
            delay(4_000)
            vm.clearFocus()
        }
    }

    PullToRefreshBox(
        isRefreshing = state.loading && state.value != null,
        onRefresh = {
            vm.loadTails()
            vm.loadCallbacks()
        },
        modifier = Modifier.fillMaxSize(),
    ) {
        if (wide) {
            Row(Modifier.fillMaxSize().padding(horizontal = 16.dp), horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                LazyColumn(Modifier.weight(1f).fillMaxSize(), state = freshList, contentPadding = PaddingValues(bottom = 96.dp)) {
                    item { SectionHeader(stringResource(R.string.tails_new), trailing = model.freshCount.toString()) }
                    statusItems(vm)
                    sectionBody(vm, TailSection.NEW, model, openIntent)
                }
                val right = if (vm.tailSection == TailSection.NEW) TailSection.MINE else vm.tailSection
                LazyColumn(Modifier.weight(1f).fillMaxSize(), contentPadding = PaddingValues(bottom = 96.dp)) {
                    item { Chips(vm, TailSection.entries.filter { it != TailSection.NEW }, right, model) }
                    sectionBody(vm, right, model, openIntent)
                }
            }
        } else {
            LazyColumn(
                Modifier.fillMaxSize(),
                state = freshList,
                contentPadding = PaddingValues(start = 16.dp, end = 16.dp, bottom = 96.dp),
            ) {
                item { Chips(vm, TailSection.entries, vm.tailSection, model) }
                statusItems(vm)
                sectionBody(vm, vm.tailSection, model, openIntent)
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun Chips(vm: AppViewModel, sections: List<TailSection>, selected: TailSection, model: TailsModel) {
    var expanded by rememberSaveable { mutableStateOf(false) }
    val main = listOf(TailSection.MINE, TailSection.THEIRS, TailSection.REVIEW)
    val choices = (main + sections).distinct().filter {
        it in sections && (expanded || it in main || it == selected || (it == TailSection.NEW && model.freshCount > 0))
    }
    FlowRow(
        Modifier.fillMaxWidth().padding(vertical = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        choices.forEach { s ->
            val n = model.count(s)
            FilterChip(
                selected = s == selected,
                onClick = { vm.tailSection = s },
                shape = CircleShape,
                label = {
                    Text(
                        stringResource(sectionTitle(s)) + if (n > 0) " · $n" else "",
                        style = MaterialTheme.typography.labelLarge,
                    )
                },
            )
        }
        if (expanded || choices.size < sections.size) {
            FilterChip(
                selected = false,
                onClick = { expanded = !expanded },
                shape = CircleShape,
                label = { Text(stringResource(if (expanded) R.string.hide_options else R.string.more)) },
            )
        }
    }
}

private fun sectionTitle(s: TailSection) = when (s) {
    TailSection.NEW -> R.string.tails_new
    TailSection.MINE -> R.string.tails_mine
    TailSection.THEIRS -> R.string.tails_theirs
    TailSection.CALLBACKS -> R.string.tails_callbacks
    TailSection.PERSONAL -> R.string.tails_personal
    TailSection.REVIEW -> R.string.tails_review
    TailSection.FILTERED -> R.string.tails_filtered
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
private fun LazyListScope.statusItems(vm: AppViewModel) {
    val state = vm.tails
    state.error?.let { err -> item { ErrorBanner(err, Modifier.padding(vertical = 8.dp)) } }
    if (state.value == null && state.loading) {
        item {
            Column(Modifier.fillMaxWidth().padding(48.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                LoadingIndicator()
            }
        }
    }
}

private fun LazyListScope.sectionBody(vm: AppViewModel, section: TailSection, model: TailsModel, openIntent: (Intent) -> Unit) {
    val loaded = vm.tails.value != null
    when (section) {
        TailSection.NEW, TailSection.PERSONAL, TailSection.REVIEW, TailSection.FILTERED -> {
            val grouped = model.groups.getValue(section)
            if (loaded && grouped.isEmpty() && section != TailSection.NEW) {
                item { EmptyState(Icons.Rounded.TaskAlt, stringResource(R.string.tails_separate_empty), stringResource(R.string.tails_separate_note)) }
            }
            if (loaded && grouped.isEmpty() && section == TailSection.NEW) {
                item { EmptyState(Icons.Rounded.TaskAlt, stringResource(R.string.tails_new_empty), stringResource(R.string.tails_new_empty_text)) }
            }
            items(grouped, key = { "g" + (it.callId ?: it.items.first().id) }) { g ->
                NewGroup(vm, g, focused = g.callId != null && g.callId == vm.focusCallId)
            }
        }
        TailSection.MINE, TailSection.THEIRS -> {
            val list = if (section == TailSection.MINE) model.mine else model.theirs
            if (loaded && list.isEmpty()) {
                item {
                    if (section == TailSection.MINE) {
                        EmptyState(Icons.Rounded.TaskAlt, stringResource(R.string.tails_mine_empty), stringResource(R.string.tails_mine_empty_text))
                    } else {
                        EmptyState(Icons.Rounded.TaskAlt, stringResource(R.string.tails_theirs_empty), stringResource(R.string.tails_theirs_empty_text))
                    }
                }
            }
            items(list, key = { "t" + it.id }) { t -> OpenTailRow(vm, t) }
        }
        TailSection.CALLBACKS -> callbackItems(vm, model.callbacks, openIntent)
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun NewGroup(vm: AppViewModel, g: TailGroup, focused: Boolean) {
    val scheme = MaterialTheme.colorScheme
    val res = LocalResources.current
    val borderColor by animateColorAsState(
        if (focused) scheme.primary else scheme.outlineVariant,
        label = "focusBorder",
    )
    val conversation = g.items.firstNotNullOfOrNull { it.conversationId }
    val pendant = g.items.first().source == "pendant"
    Surface(
        shape = InstrumentLargeRadius,
        color = scheme.surfaceContainer,
        border = BorderStroke(1.dp, borderColor),
        modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
    ) {
        Column(Modifier.padding(15.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Surface(shape = RoundedCornerShape(10.dp), color = scheme.primary.copy(alpha = 0.14f)) {
                    Icon(if (pendant) Icons.Rounded.Forum else Icons.Rounded.Call, null, tint = scheme.primary, modifier = Modifier.padding(8.dp).size(17.dp))
                }
                Spacer(Modifier.size(12.dp))
                Column(Modifier.weight(1f)) {
                    Text(g.person ?: stringResource(if (pendant) R.string.tails_from_pendant else R.string.tails_unknown_person), style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                    g.saidAt?.let {
                        Text(
                            whenText(res, (it * 1000).toLong()),
                            style = MaterialTheme.typography.labelSmall.copy(fontFamily = FontFamily.Monospace),
                            color = scheme.onSurfaceVariant,
                        )
                    }
                }
                if (conversation != null) {
                    IconButton(onClick = { vm.openConversation(conversation) }) {
                        Icon(Icons.Rounded.Forum, stringResource(R.string.tails_open_conversation), tint = scheme.onSurfaceVariant)
                    }
                }
            }
            g.summary?.let {
                Spacer(Modifier.height(8.dp))
                Text(it, style = MaterialTheme.typography.bodyMedium, color = scheme.onSurfaceVariant)
            }
            g.items.forEach { t ->
                Spacer(Modifier.height(10.dp))
                NewTail(vm, t)
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class, ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun NewTail(vm: AppViewModel, t: Tail) {
    val scheme = MaterialTheme.colorScheme
    val res = LocalResources.current
    val busy = vm.tailBusy[t.id] == true
    val who = t.person ?: stringResource(R.string.tails_unknown_person)
    val sideLabel = stringResource(if (t.mine) R.string.tail_side_me else R.string.tail_side_them, who)
    Surface(
        shape = RoundedCornerShape(14.dp),
        color = scheme.surfaceContainerHigh,
        border = instrumentBorder(),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(Modifier.padding(13.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                SidePill(sideLabel, mine = t.mine)
                val extra = tailExtraMeta(res, t)
                if (extra.isNotEmpty()) {
                    Text(extra, style = MaterialTheme.typography.labelSmall.copy(fontFamily = FontFamily.Monospace), color = scheme.onSurfaceVariant)
                }
            }
            Spacer(Modifier.height(6.dp))
            Text(t.text, style = MaterialTheme.typography.bodyLarge, fontWeight = FontWeight.Medium)
            Spacer(Modifier.height(10.dp))
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Button(onClick = { vm.tailAction(t, TailAction.ACCEPT) }, enabled = !busy, shapes = ButtonDefaults.shapes()) {
                    Text(stringResource(R.string.tail_accept))
                }
                FilledTonalButton(onClick = { vm.tailAction(t, TailAction.DELEGATE) }, enabled = !busy, shapes = ButtonDefaults.shapes()) {
                    Text(stringResource(R.string.tail_delegate))
                }
                TextButton(onClick = { vm.tailAction(t, TailAction.FLIP) }, enabled = !busy) {
                    Text(stringResource(R.string.tail_flip))
                }
                TextButton(onClick = { vm.tailAction(t, TailAction.DISMISS) }, enabled = !busy) {
                    Text(stringResource(R.string.tail_dismiss))
                }
                ReminderButton(vm, t)
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun OpenTailRow(vm: AppViewModel, t: Tail) {
    val scheme = MaterialTheme.colorScheme
    val res = LocalResources.current
    val busy = vm.tailBusy[t.id] == true
    val who = t.person ?: stringResource(R.string.tails_unknown_person)
    val sideLabel = stringResource(if (t.mine) R.string.tail_side_me else R.string.tail_side_them, who)
    Surface(
        shape = InstrumentRadius,
        color = scheme.surfaceContainer,
        border = instrumentBorder(),
        modifier = Modifier.fillMaxWidth().padding(vertical = 3.dp)
            .clickable(enabled = t.conversationId != null) { t.conversationId?.let(vm::openConversation) },
    ) {
        Row(Modifier.padding(start = 4.dp, end = 14.dp, top = 6.dp, bottom = 10.dp), verticalAlignment = Alignment.Top) {
            IconButton(onClick = { vm.tailAction(t, TailAction.DONE) }, enabled = !busy) {
                Icon(Icons.Rounded.RadioButtonUnchecked, stringResource(R.string.tail_mark_done), tint = if (t.mine) scheme.primary else scheme.tertiary)
            }
            Column(Modifier.weight(1f).padding(top = 6.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    SidePill(sideLabel, mine = t.mine)
                    val extra = tailExtraMeta(res, t)
                    if (extra.isNotEmpty()) {
                        Text(extra, style = MaterialTheme.typography.labelSmall.copy(fontFamily = FontFamily.Monospace), color = scheme.onSurfaceVariant)
                    }
                }
                Spacer(Modifier.height(5.dp))
                Text(t.text, style = MaterialTheme.typography.bodyLarge, fontWeight = FontWeight.Medium)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    TextButton(onClick = { vm.tailAction(t, TailAction.FLIP) }, enabled = !busy) {
                        Text(stringResource(R.string.tail_flip))
                    }
                    ReminderButton(vm, t)
                }
            }
        }
    }
}

@Composable
private fun ReminderButton(vm: AppViewModel, t: Tail) {
    val at = vm.reminders[t.id]
    TextButton(onClick = { vm.toggleReminder(t) }) {
        Icon(if (at != null) Icons.Rounded.AlarmOn else Icons.Rounded.Alarm, null, Modifier.size(17.dp))
        Spacer(Modifier.size(6.dp))
        Text(if (at != null) stringResource(R.string.tail_remind_set, hm(at)) else stringResource(R.string.tail_remind))
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ReminderPicker(vm: AppViewModel, t: Tail) {
    val ctx = LocalContext.current
    val initial = remember(t.id) { Reminders.suggest(System.currentTimeMillis(), ZoneId.systemDefault()) }
    val state = rememberTimePickerState(
        initialHour = initial.first,
        initialMinute = initial.second,
        is24Hour = DateFormat.is24HourFormat(ctx),
    )
    AlertDialog(
        onDismissRequest = vm::closeReminderPick,
        confirmButton = {
            TextButton(onClick = { vm.setReminder(t, state.hour, state.minute) }) {
                Text(stringResource(R.string.reminder_pick_ok))
            }
        },
        dismissButton = {
            TextButton(onClick = vm::closeReminderPick) { Text(stringResource(R.string.cancel)) }
        },
        title = { Text(stringResource(R.string.reminder_pick_title)) },
        text = { TimePicker(state = state) },
    )
}

private fun tailExtraMeta(res: Resources, t: Tail): String {
    val parts = mutableListOf<String>()
    t.due?.let { parts.add(res.getString(R.string.tail_due, dueText(res, it))) }
    if (t.status == "delegated") parts.add(res.getString(R.string.tail_delegated))
    return parts.joinToString(" · ")
}

private fun dueText(res: Resources, due: String): String = try {
    LocalDate.parse(due).format(java.time.format.DateTimeFormatter.ofPattern(res.getString(R.string.fmt_day), res.locale()))
} catch (e: Exception) {
    due
}

private fun LazyListScope.callbackItems(vm: AppViewModel, list: List<Callback>, openIntent: (Intent) -> Unit) {
    if (!vm.callLogAllowed) {
        item {
            Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
                EmptyState(
                    Icons.AutoMirrored.Rounded.PhoneMissed,
                    stringResource(R.string.callbacks_need_log),
                    stringResource(R.string.callbacks_need_log_text),
                )
                FilledTonalButton(onClick = { vm.showSettings = true }) { Text(stringResource(R.string.settings)) }
            }
        }
        return
    }
    if (list.isEmpty()) {
        item {
            EmptyState(Icons.AutoMirrored.Rounded.PhoneMissed, stringResource(R.string.callbacks_empty), stringResource(R.string.callbacks_empty_text))
        }
    }
    items(list, key = { "cb" + it.hideKey }) { cb -> CallbackRow(vm, cb, openIntent) }
}

@OptIn(ExperimentalLayoutApi::class, ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun CallbackRow(vm: AppViewModel, cb: Callback, openIntent: (Intent) -> Unit) {
    val scheme = MaterialTheme.colorScheme
    val res = LocalResources.current
    Surface(
        shape = InstrumentRadius,
        color = scheme.surfaceContainer,
        border = instrumentBorder(),
        modifier = Modifier.fillMaxWidth().padding(vertical = 3.dp),
    ) {
        Column(Modifier.padding(14.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Surface(shape = RoundedCornerShape(10.dp), color = scheme.error.copy(alpha = 0.14f)) {
                    Icon(Icons.AutoMirrored.Rounded.PhoneMissed, null, tint = scheme.error, modifier = Modifier.padding(7.dp).size(18.dp))
                }
                Spacer(Modifier.size(12.dp))
                Column(Modifier.weight(1f)) {
                    Text(cb.name ?: cb.number, style = MaterialTheme.typography.bodyLarge, fontWeight = FontWeight.SemiBold)
                    val parts = listOfNotNull(
                        cb.number.takeIf { cb.name != null },
                        res.getString(R.string.callback_missed_at, whenText(res, cb.lastMissedAtMs)),
                        if (cb.missed > 1) res.getQuantityString(R.plurals.callback_times, cb.missed, cb.missed) else null,
                    )
                    Text(
                        parts.joinToString(" · "),
                        style = MaterialTheme.typography.labelSmall.copy(fontFamily = FontFamily.Monospace),
                        color = scheme.onSurfaceVariant,
                    )
                }
            }
            Spacer(Modifier.height(8.dp))
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FilledTonalButton(
                    onClick = { openIntent(Intent(Intent.ACTION_DIAL, Uri.fromParts("tel", cb.number, null))) },
                    shapes = ButtonDefaults.shapes(),
                ) {
                    Icon(Icons.Rounded.Call, null, Modifier.size(18.dp))
                    Spacer(Modifier.size(6.dp))
                    Text(stringResource(R.string.callback_call))
                }
                TextButton(onClick = { vm.hideCallback(cb) }) {
                    Text(stringResource(R.string.callback_hide))
                }
            }
        }
    }
}

fun tailsSubtitle(res: Resources, vm: AppViewModel): String {
    val list = vm.tails.value ?: return res.getString(R.string.loading)
    val items = list.items
    return res.getString(
        R.string.sub_tails,
        TailView.fresh(items).size,
        TailView.mine(items).size + TailView.theirs(items).size,
    )
}
