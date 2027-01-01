package ru.uzel.bridge.ui

import android.content.Intent
import android.content.res.Resources
import android.provider.Settings
import androidx.compose.animation.animateColorAsState
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Battery5Bar
import androidx.compose.material.icons.rounded.BatteryAlert
import androidx.compose.material.icons.rounded.BatteryFull
import androidx.compose.material.icons.automirrored.rounded.BatteryUnknown
import androidx.compose.material.icons.rounded.Bedtime
import androidx.compose.material.icons.automirrored.rounded.BluetoothSearching
import androidx.compose.material.icons.rounded.BookmarkAdd
import androidx.compose.material.icons.rounded.CloudUpload
import androidx.compose.material.icons.rounded.Computer
import androidx.compose.material.icons.rounded.GraphicEq
import androidx.compose.material.icons.rounded.Inventory2
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.LockOpen
import androidx.compose.material.icons.rounded.PowerSettingsNew
import androidx.compose.material.icons.rounded.Shield
import androidx.compose.material.icons.rounded.SignalCellularAlt
import androidx.compose.material.icons.rounded.Stop
import androidx.compose.material.icons.rounded.Timer
import androidx.compose.material.icons.rounded.Transcribe
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import ru.uzel.bridge.AppViewModel
import ru.uzel.bridge.Keepalive
import ru.uzel.bridge.R
import ru.uzel.bridge.core.BatchLast
import ru.uzel.bridge.core.BatchState
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

/** Во что сейчас складывается состояние моста — для приборного блока экрана. */
private enum class Mood(val title: Int, val icon: ImageVector) {
    OFF(R.string.mood_off, Icons.Rounded.PowerSettingsNew),
    RADIO_OFF(R.string.mood_radio_off, Icons.AutoMirrored.Rounded.BluetoothSearching),
    STARTING(R.string.mood_starting, Icons.Rounded.Timer),
    SEARCHING(R.string.mood_searching, Icons.AutoMirrored.Rounded.BluetoothSearching),
    LISTENING(R.string.mood_listening, Icons.Rounded.GraphicEq),
    QUIET(R.string.mood_quiet, Icons.Rounded.SignalCellularAlt),
}

private fun moodOf(vm: AppViewModel, now: Long): Mood {
    val s = vm.snapshot
    return when {
        !vm.bridgeWanted -> Mood.OFF
        !s.isFresh(now) -> Mood.STARTING
        s.waitingForBluetooth -> Mood.RADIO_OFF
        !s.connected -> Mood.SEARCHING
        now - s.lastFrameAt < 4_000 -> Mood.LISTENING
        else -> Mood.QUIET
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun HomeScreen(vm: AppViewModel, onStart: () -> Unit, openIntent: (Intent) -> Unit) {
    val now = vm.nowMs
    val mood = moodOf(vm, now)
    val wide = twoPanels()
    val scroll = rememberScrollState()

    Column(
        Modifier.fillMaxWidth().verticalScroll(scroll).padding(horizontal = 16.dp, vertical = 12.dp).padding(bottom = 96.dp),
    ) {
        if (wide) {
            Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                Column(Modifier.weight(1f)) { Hero(vm, mood, onStart, openIntent) }
                Column(Modifier.weight(1f)) {
                    ExitAlert(vm, openIntent)
                    Stats(vm, now)
                    CoreCard(vm)
                    BatchCard(vm)
                    KeepaliveHint(vm, openIntent)
                }
            }
        } else {
            Hero(vm, mood, onStart, openIntent)
            ExitAlert(vm, openIntent)
            Stats(vm, now)
            CoreCard(vm)
            BatchCard(vm)
            KeepaliveHint(vm, openIntent)
        }
    }
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class, ExperimentalLayoutApi::class)
@Composable
private fun Hero(vm: AppViewModel, mood: Mood, onStart: () -> Unit, openIntent: (Intent) -> Unit) {
    val scheme = MaterialTheme.colorScheme
    val signalColor by animateColorAsState(
        when (mood) {
            Mood.OFF -> scheme.outline
            Mood.STARTING, Mood.SEARCHING, Mood.RADIO_OFF -> scheme.tertiary
            Mood.LISTENING, Mood.QUIET -> scheme.primary
        },
        label = "signal",
    )
    val borderColor by animateColorAsState(
        when (mood) {
            Mood.LISTENING -> scheme.primary.copy(alpha = 0.45f)
            Mood.SEARCHING, Mood.STARTING, Mood.RADIO_OFF -> scheme.tertiary.copy(alpha = 0.4f)
            else -> scheme.outlineVariant
        },
        label = "border",
    )
    val res = LocalResources.current

    Surface(
        shape = InstrumentLargeRadius,
        color = scheme.surfaceContainer,
        border = BorderStroke(1.dp, borderColor),
        modifier = Modifier.fillMaxWidth(),
    ) {
        val compact = compactPhone()
        Column(
            Modifier.padding(horizontal = if (compact) 12.dp else 22.dp, vertical = if (compact) 14.dp else 24.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            if (!compact) {
                SignalDial(mood = mood, accent = signalColor, ringDim = scheme.outlineVariant)
                Spacer(Modifier.height(18.dp))
            }
            Text(
                stringResource(if (mood == Mood.LISTENING && vm.privacy?.recording == false) R.string.private_listening else mood.title),
                style = MaterialTheme.typography.headlineSmall,
                textAlign = TextAlign.Center,
                fontWeight = FontWeight.Bold,
            )
            Spacer(Modifier.height(6.dp))
            Surface(
                shape = RoundedCornerShape(10.dp),
                color = scheme.surfaceContainerHigh,
                border = BorderStroke(1.dp, scheme.outlineVariant),
            ) {
                Text(
                    heroSubtitle(res, vm, mood),
                    style = MaterialTheme.typography.bodyMedium,
                    color = scheme.onSurfaceVariant,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                )
            }
            val p = vm.privacy
            if (p != null && !p.recording) {
                Spacer(Modifier.height(12.dp))
                Surface(
                    shape = CircleShape,
                    color = scheme.tertiary.copy(alpha = 0.15f),
                    border = BorderStroke(1.dp, scheme.tertiary.copy(alpha = 0.35f)),
                ) {
                    Row(
                        Modifier.padding(horizontal = 14.dp, vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Icon(Icons.Rounded.Lock, null, Modifier.size(15.dp), tint = scheme.tertiary)
                        Spacer(Modifier.size(6.dp))
                        Text(
                            privacyText(res, p.until),
                            style = MaterialTheme.typography.labelMedium.copy(fontFamily = FontFamily.Monospace),
                            fontWeight = FontWeight.SemiBold,
                            color = scheme.tertiary,
                        )
                    }
                }
            }
            Spacer(Modifier.height(if (compact) 12.dp else 22.dp))
            FlowRow(horizontalArrangement = Arrangement.spacedBy(10.dp, Alignment.CenterHorizontally),
                verticalArrangement = Arrangement.spacedBy(6.dp)) {
                if (vm.bridgeWanted) {
                    OutlinedButton(
                        onClick = vm::stopBridge,
                        modifier = Modifier.heightIn(min = 50.dp),
                        shapes = ButtonDefaults.shapes(),
                    ) {
                        Icon(Icons.Rounded.PowerSettingsNew, null, Modifier.size(18.dp))
                        Spacer(Modifier.size(8.dp))
                        Text(stringResource(R.string.action_turn_off))
                    }
                    if (mood == Mood.RADIO_OFF) {
                        Button(
                            onClick = { openIntent(Intent(Settings.ACTION_BLUETOOTH_SETTINGS)) },
                            modifier = Modifier.heightIn(min = 50.dp),
                            shapes = ButtonDefaults.shapes(),
                        ) {
                            Text(stringResource(R.string.action_radio), textAlign = TextAlign.Center)
                        }
                    } else Button(
                        onClick = { vm.addMoment() },
                        modifier = Modifier.heightIn(min = 50.dp),
                        shapes = ButtonDefaults.shapes(),
                    ) {
                        Icon(Icons.Rounded.BookmarkAdd, null, Modifier.size(18.dp))
                        Spacer(Modifier.size(8.dp))
                        Text(stringResource(R.string.action_mark))
                    }
                } else {
                    Button(
                        onClick = onStart,
                        modifier = Modifier.heightIn(min = 54.dp).fillMaxWidth(if (compact) 1f else 0.92f),
                        shapes = ButtonDefaults.shapes(),
                    ) {
                        Icon(Icons.Rounded.PowerSettingsNew, null)
                        Spacer(Modifier.size(10.dp))
                        Text(stringResource(R.string.action_turn_on_bridge), style = MaterialTheme.typography.titleMedium, textAlign = TextAlign.Center)
                    }
                }
            }
        }
    }
}

/**
 * Цвет и форма индикатора меняются при смене состояния. Пока оно неизменно,
 * графике не нужен отдельный цикл обновления.
 */
@Composable
private fun SignalDial(mood: Mood, accent: Color, ringDim: Color) {
    val scheme = MaterialTheme.colorScheme
    // В ожидании нет повода будить графический процессор на каждом кадре.
    if (mood == Mood.OFF || mood == Mood.RADIO_OFF) {
        Surface(
            shape = CircleShape,
            color = scheme.surfaceContainerHigh,
            border = BorderStroke(1.dp, ringDim),
            modifier = Modifier.size(82.dp),
        ) {
            Box(contentAlignment = Alignment.Center) {
                Icon(mood.icon, null, tint = accent, modifier = Modifier.size(36.dp))
            }
        }
        return
    }
    Box(Modifier.size(146.dp), contentAlignment = Alignment.Center) {
        Canvas(Modifier.fillMaxSize()) {
            val c = Offset(size.width / 2f, size.height / 2f)
            val maxR = size.minDimension / 2f

            // Внешняя шкала из 36 технических засечек.
            val ticks = 36
            for (i in 0 until ticks) {
                val deg = i * (360f / ticks)
                val rad = deg * (PI / 180.0)
                val major = i % 3 == 0
                val rOuter = maxR - 4.dp.toPx()
                val rInner = rOuter - (if (major) 8.dp else 4.dp).toPx()
                val lit = i < (if (mood == Mood.LISTENING) 15 else 7)
                drawLine(
                    color = if (lit) accent.copy(alpha = 0.85f) else ringDim,
                    start = Offset(c.x + (rInner * cos(rad)).toFloat(), c.y + (rInner * sin(rad)).toFloat()),
                    end = Offset(c.x + (rOuter * cos(rad)).toFloat(), c.y + (rOuter * sin(rad)).toFloat()),
                    strokeWidth = (if (major) 2.dp else 1.2.dp).toPx(),
                    cap = StrokeCap.Round,
                )
            }

            // Кольца сигнала при приёме или поиске кулона.
            if (mood == Mood.LISTENING || mood == Mood.SEARCHING) {
                for (p in listOf(0.15f, 0.65f)) {
                    drawCircle(
                        color = accent.copy(alpha = 0.30f * (1f - p)),
                        radius = maxR * (0.44f + 0.42f * p),
                        center = c,
                        style = Stroke(width = 2.dp.toPx()),
                    )
                }
            }

            // Трёхлепестковый контур узла (фирменная геометрия УЗЛА).
            val baseR = maxR * 0.58f
            val amp = maxR * (if (mood == Mood.LISTENING) 0.10f else 0.065f)
            rotate(degrees = if (mood == Mood.LISTENING) -30f else 30f, pivot = c) {
                val knot = Path()
                val steps = 120
                for (i in 0..steps) {
                    val a = 2.0 * PI * i / steps
                    val r = baseR + amp * cos(3.0 * a).toFloat()
                    val x = c.x + r * cos(a).toFloat()
                    val y = c.y + r * sin(a).toFloat()
                    if (i == 0) knot.moveTo(x, y) else knot.lineTo(x, y)
                }
                knot.close()
                drawPath(
                    path = knot,
                    color = accent.copy(alpha = 0.9f),
                    style = Stroke(width = 2.6.dp.toPx(), cap = StrokeCap.Round),
                )
            }
        }

        // Центральное ядро с пиктограммой режима.
        Surface(
            shape = CircleShape,
            color = accent.copy(alpha = 0.16f),
            border = BorderStroke(1.5.dp, accent.copy(alpha = 0.65f)),
            modifier = Modifier.size(82.dp),
        ) {
            Box(contentAlignment = Alignment.Center) {
                Icon(mood.icon, null, tint = accent, modifier = Modifier.size(34.dp))
            }
        }
    }
}

private fun heroSubtitle(res: Resources, vm: AppViewModel, mood: Mood): String {
    val s = vm.snapshot
    return when (mood) {
        Mood.OFF -> res.getString(R.string.hero_off)
        Mood.RADIO_OFF -> res.getString(R.string.hero_radio_off)
        Mood.STARTING -> res.getString(R.string.hero_starting)
        Mood.SEARCHING -> res.getString(R.string.hero_searching)
        Mood.LISTENING, Mood.QUIET -> buildString {
            append(res.getString(if (mood == Mood.LISTENING) R.string.hero_sound else R.string.hero_silence))
            if (mood == Mood.LISTENING && s.startedAt > 0) append(res.getString(R.string.hero_since, hm(s.startedAt)))
            if (s.lastSentAt > 0) append(res.getString(R.string.hero_sent, agoText(res, s.lastSentAt)))
        }
    }
}

private fun privacyText(res: Resources, until: String?): String {
    if (until == null) return res.getString(R.string.privacy_on)
    val time = until.substringAfter('T').take(5)
    return res.getString(R.string.privacy_until, time)
}

@Composable
private fun Stats(vm: AppViewModel, now: Long) {
    val s = vm.snapshot
    if (!vm.bridgeWanted || !s.connected) {
        if (s.spooled > 0) {
            Text(
                stringResource(R.string.pending_audio, s.spooled),
                modifier = Modifier.padding(vertical = 8.dp),
                color = MaterialTheme.colorScheme.onSurface,
            )
            if (!vm.bridgeWanted) {
                FilledTonalButton(onClick = vm::sendSavedAudio, enabled = !vm.sendingSaved) {
                    Text(stringResource(if (vm.sendingSaved) R.string.pending_sending else R.string.pending_send))
                }
            }
        }
        return
    }
    val fresh = s.isFresh(now)
    val battery = s.batteryPercent.takeIf { fresh && s.connected }
    val scheme = MaterialTheme.colorScheme
    val locale = LocalResources.current.locale()
    SectionHeader(stringResource(R.string.section_pendant))
    if (s.interruptedAt > 0) {
        Text(
            text = stringResource(R.string.link_was_lost, hm(s.interruptedAt)) +
                if (s.lost > 0) " " + stringResource(R.string.link_skipped, s.lost) else "",
            color = scheme.onSurface,
            style = MaterialTheme.typography.bodyMedium,
            modifier = Modifier.padding(bottom = 10.dp),
        )
    }
    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        StatTile(
            icon = when {
                battery == null -> Icons.AutoMirrored.Rounded.BatteryUnknown
                battery <= 15 -> Icons.Rounded.BatteryAlert
                battery >= 90 -> Icons.Rounded.BatteryFull
                else -> Icons.Rounded.Battery5Bar
            },
            value = battery?.let { "$it%" } ?: "—",
            label = stringResource(R.string.stat_battery),
            accent = if (battery != null && battery <= 15) scheme.error else scheme.primary,
            progress = battery?.let { it / 100f },
            modifier = Modifier.weight(1f),
        )
        StatTile(
            icon = Icons.Rounded.SignalCellularAlt,
            value = when {
                !fresh -> "—"
                s.interruptions > 0 -> s.interruptions.toString()
                s.showLossPercent -> String.format(locale, "%.1f%%", s.lossRatio * 100)
                else -> "—"
            },
            label = stringResource(if (s.interruptions > 0) R.string.stat_interruptions else R.string.stat_loss),
            accent = if (s.interruptions > 0) scheme.tertiary else if (s.lossRatio > 0.05) scheme.error else scheme.primary,
            modifier = Modifier.weight(1f),
        )
    }
    Spacer(Modifier.height(10.dp))
    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        StatTile(
            icon = Icons.Rounded.CloudUpload,
            value = if (fresh) s.sent.toString() else "—",
            label = stringResource(R.string.stat_sent),
            modifier = Modifier.weight(1f),
        )
        StatTile(
            icon = Icons.Rounded.Inventory2,
            value = if (fresh) s.spooled.toString() else "—",
            label = stringResource(R.string.stat_spooled),
            accent = if (s.spooled > 20) scheme.tertiary else scheme.primary,
            modifier = Modifier.weight(1f),
        )
    }
    if (vm.bridgeWanted) {
        Spacer(Modifier.height(10.dp))
        PcAudioRow(vm)
    }
}

@Composable
private fun PcAudioRow(vm: AppViewModel) {
    val line = vm.pcAudio
    val scheme = MaterialTheme.colorScheme
    val res = LocalResources.current
    Surface(
        shape = InstrumentRadius,
        color = scheme.surfaceContainer,
        border = instrumentBorder(if (line.linkLost) scheme.error.copy(alpha = 0.4f) else scheme.outlineVariant),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Row(Modifier.padding(14.dp), verticalAlignment = Alignment.CenterVertically) {
            Surface(
                shape = RoundedCornerShape(10.dp),
                color = (if (line.linkLost) scheme.error else scheme.primary).copy(alpha = 0.14f),
            ) {
                Icon(
                    Icons.Rounded.Computer,
                    null,
                    tint = if (line.linkLost) scheme.error else scheme.primary,
                    modifier = Modifier.padding(7.dp).size(18.dp),
                )
            }
            Spacer(Modifier.size(12.dp))
            Column(Modifier.weight(1f)) {
                Text(stringResource(R.string.pc_audio_label), style = MaterialTheme.typography.labelSmall, color = scheme.onSurfaceVariant)
                Text(
                    line.audioAtMs?.let { whenText(res, it) } ?: stringResource(R.string.pc_audio_unknown),
                    style = MaterialTheme.typography.titleSmall.copy(fontFamily = FontFamily.Monospace),
                    fontWeight = FontWeight.Bold,
                )
                if (line.linkLost) {
                    Text(stringResource(R.string.pc_link_lost), style = MaterialTheme.typography.labelSmall, color = scheme.error)
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class, ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun CoreCard(vm: AppViewModel) {
    val scheme = MaterialTheme.colorScheme
    val online = vm.coreOnline
    val st = vm.coreStatus
    SectionHeader(stringResource(R.string.section_core))
    Surface(
        shape = InstrumentLargeRadius,
        color = scheme.surfaceContainer,
        border = instrumentBorder(),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(Modifier.padding(18.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(
                    Modifier.size(10.dp).clip(CircleShape).background(
                        when (online) {
                            true -> scheme.primary
                            false -> scheme.error
                            null -> scheme.outline
                        }
                    )
                )
                Spacer(Modifier.size(10.dp))
                Text(
                    when (online) {
                        true -> stringResource(R.string.core_online) +
                            (if (vm.coreViaRemote) stringResource(R.string.core_via_remote) else "")
                        false -> stringResource(R.string.core_offline)
                        null -> stringResource(R.string.core_checking)
                    },
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                )
            }
            if (online == true && st != null && st.pending > 0) {
                Spacer(Modifier.height(6.dp))
                Text(
                    stringResource(R.string.audio_waiting, st.pending),
                    style = MaterialTheme.typography.bodyMedium,
                    color = scheme.onSurfaceVariant,
                )
            }
            if (online == true) {
                Spacer(Modifier.height(14.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Rounded.Shield, null, tint = scheme.primary, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.size(6.dp))
                    Text(stringResource(R.string.privacy_title), style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.SemiBold)
                }
                Spacer(Modifier.height(8.dp))
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    val busy = vm.privacyBusy
                    FilledTonalButton(onClick = { vm.mute(10) }, enabled = !busy, shapes = ButtonDefaults.shapes()) { Text(stringResource(R.string.privacy_mute10)) }
                    FilledTonalButton(onClick = { vm.mute(60) }, enabled = !busy, shapes = ButtonDefaults.shapes()) { Text(stringResource(R.string.privacy_mute60)) }
                    FilledTonalButton(onClick = vm::pausePrivacy, enabled = !busy, shapes = ButtonDefaults.shapes()) {
                        Icon(Icons.Rounded.Lock, null, Modifier.size(16.dp))
                        Spacer(Modifier.size(6.dp))
                        Text(stringResource(R.string.privacy_private))
                    }
                    if (vm.privacy?.recording == false) {
                        Button(onClick = vm::unmute, enabled = !busy, shapes = ButtonDefaults.shapes()) {
                            Icon(Icons.Rounded.LockOpen, null, Modifier.size(16.dp))
                            Spacer(Modifier.size(6.dp))
                            Text(stringResource(R.string.privacy_lift))
                        }
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class, ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun BatchCard(vm: AppViewModel) {
    val b = vm.coreStatus?.batch ?: return
    val scheme = MaterialTheme.colorScheme
    val res = LocalResources.current
    val online = vm.coreOnline == true
    if (!online) return
    SectionHeader(stringResource(R.string.section_batch))
    Surface(
        shape = InstrumentLargeRadius,
        color = scheme.surfaceContainer,
        border = instrumentBorder(if (b.running) scheme.primary.copy(alpha = 0.45f) else scheme.outlineVariant),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(Modifier.padding(18.dp)) {
            if (b.running) {
                Text(stageLabel(res, b.stage), style = MaterialTheme.typography.titleMedium, color = scheme.primary, fontWeight = FontWeight.SemiBold)
                Spacer(Modifier.height(10.dp))
                val p = b.progress
                if (p != null) {
                    LinearProgressIndicator(progress = { p }, modifier = Modifier.fillMaxWidth())
                } else {
                    LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                }
                val details = runningDetails(res, b)
                if (details.isNotEmpty()) {
                    Spacer(Modifier.height(8.dp))
                    Text(details, style = MaterialTheme.typography.labelMedium.copy(fontFamily = FontFamily.Monospace), color = scheme.onSurfaceVariant)
                }
            } else {
                val last = b.last
                Text(
                    if (last == null) stringResource(R.string.batch_never) else lastText(res, last),
                    style = MaterialTheme.typography.bodyMedium,
                    color = if (last != null && !last.ok) scheme.error else scheme.onSurfaceVariant,
                )
                val nightly = b.nightlyAt
                if (nightly != null) {
                    Spacer(Modifier.height(6.dp))
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(Icons.Rounded.Bedtime, null, tint = scheme.onSurfaceVariant, modifier = Modifier.size(15.dp))
                        Spacer(Modifier.size(6.dp))
                        Text(
                            stringResource(R.string.batch_nightly, nightly),
                            style = MaterialTheme.typography.labelMedium.copy(fontFamily = FontFamily.Monospace),
                            color = scheme.onSurfaceVariant,
                        )
                    }
                }
            }
            Spacer(Modifier.height(14.dp))
            val busy = vm.batchBusy
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = vm::startBatch, enabled = online && b.canStart && !busy, shapes = ButtonDefaults.shapes()) {
                    Icon(Icons.Rounded.Transcribe, null, Modifier.size(18.dp))
                    Spacer(Modifier.size(6.dp))
                    Text(stringResource(R.string.batch_start))
                }
                if (b.running && b.origin == "manual") {
                    OutlinedButton(onClick = vm::stopBatch, enabled = online && !busy, shapes = ButtonDefaults.shapes()) {
                        Icon(Icons.Rounded.Stop, null, Modifier.size(18.dp))
                        Spacer(Modifier.size(6.dp))
                        Text(stringResource(R.string.batch_stop))
                    }
                }
            }
            val why = when {
                !online -> R.string.core_unavailable
                b.canStart -> null
                b.blocked == "stop_file" -> R.string.batch_why_paused
                b.running -> R.string.batch_why_running
                else -> R.string.batch_why_other
            }
            if (why != null) {
                Spacer(Modifier.height(8.dp))
                Text(stringResource(why), style = MaterialTheme.typography.labelMedium, color = scheme.onSurfaceVariant)
            }
        }
    }
}

private fun stageLabel(res: Resources, stage: String?): String = res.getString(
    when (stage) {
        "starting" -> R.string.batch_stage_starting
        "ingest" -> R.string.batch_stage_ingest
        "recover" -> R.string.batch_stage_recover
        "stitch" -> R.string.batch_stage_stitch
        "transcribe" -> R.string.batch_stage_transcribe
        "group" -> R.string.batch_stage_group
        "analyse" -> R.string.batch_stage_analyse
        "export" -> R.string.batch_stage_export
        "purge" -> R.string.batch_stage_purge
        else -> R.string.batch_stage_other
    },
)

private fun runningDetails(res: Resources, b: BatchState): String {
    val parts = mutableListOf<String>()
    val done = b.done
    val total = b.total
    if (done != null && total != null && total > 0) parts.add(res.getString(R.string.batch_progress, done, total))
    val min = b.elapsedMinutes
    if (min != null) {
        parts.add(if (min == 0) res.getString(R.string.batch_elapsed_short) else res.getString(R.string.batch_elapsed, min))
    }
    when (b.origin) {
        "nightly" -> parts.add(res.getString(R.string.batch_origin_nightly))
        "cli" -> parts.add(res.getString(R.string.batch_origin_cli))
    }
    return parts.joinToString(" · ")
}

private fun lastText(res: Resources, last: BatchLast): String {
    val summary = last.summary ?: res.getString(if (last.ok) R.string.batch_last_ok else R.string.batch_last_failed)
    val ms = last.finishedAtMs ?: return summary
    return res.getString(R.string.batch_last, whenText(res, ms), summary)
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class, ExperimentalLayoutApi::class)
@Composable
private fun ExitAlert(vm: AppViewModel, openIntent: (Intent) -> Unit) {
    if (!vm.exitAlert) return
    val e = vm.lastExit ?: return
    val ctx = LocalContext.current
    val scheme = MaterialTheme.colorScheme
    Spacer(Modifier.height(14.dp))
    Surface(
        shape = InstrumentLargeRadius,
        color = scheme.errorContainer,
        border = BorderStroke(1.dp, scheme.error.copy(alpha = 0.45f)),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(Modifier.padding(18.dp)) {
            Text(stringResource(R.string.exit_alert_title), style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold, color = scheme.onErrorContainer)
            Spacer(Modifier.height(4.dp))
            Text(
                stringResource(R.string.exit_alert_text, whenText(LocalResources.current, e.atMs)),
                style = MaterialTheme.typography.bodyMedium,
                color = scheme.onErrorContainer,
            )
            e.description?.takeIf { it.isNotBlank() }?.let {
                Spacer(Modifier.height(6.dp))
                Text(
                    stringResource(R.string.exit_alert_reason, it),
                    style = MaterialTheme.typography.bodySmall,
                    fontFamily = FontFamily.Monospace,
                    color = scheme.onErrorContainer,
                )
            }
            Spacer(Modifier.height(12.dp))
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = { openIntent(Keepalive.batterySettingsIntent(ctx)) }, shapes = ButtonDefaults.shapes()) {
                    Text(stringResource(R.string.exit_alert_battery))
                }
                OutlinedButton(onClick = vm::ackExit, shapes = ButtonDefaults.shapes()) {
                    Text(stringResource(R.string.exit_alert_ok))
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class, ExperimentalLayoutApi::class)
@Composable
private fun AutostartHint(vm: AppViewModel, openIntent: (Intent) -> Unit) {
    if (!vm.bridgeWanted || !vm.wakeBlocked) return
    val ctx = LocalContext.current
    val scheme = MaterialTheme.colorScheme
    Spacer(Modifier.height(14.dp))
    Surface(
        shape = InstrumentLargeRadius,
        color = scheme.errorContainer,
        border = BorderStroke(1.dp, scheme.error.copy(alpha = 0.45f)),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(Modifier.padding(18.dp)) {
            Text(stringResource(R.string.autostart_blocked_title), style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold, color = scheme.onErrorContainer)
            Spacer(Modifier.height(4.dp))
            Text(
                (if (vm.wakeSilenceMin > 0) stringResource(R.string.autostart_blocked_silence, vm.wakeSilenceMin.toInt()) + " " else "") +
                    stringResource(R.string.autostart_blocked_text) + " " + stringResource(Keepalive.autostartHintRes()),
                style = MaterialTheme.typography.bodyMedium,
                color = scheme.onErrorContainer,
            )
            Spacer(Modifier.height(12.dp))
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = { openIntent(Keepalive.appDetailsIntent(ctx)) }, shapes = ButtonDefaults.shapes()) {
                    Text(stringResource(R.string.autostart_open_settings))
                }
                OutlinedButton(onClick = vm::confirmAutostartFixed, shapes = ButtonDefaults.shapes()) {
                    Text(stringResource(R.string.autostart_done))
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun KeepaliveHint(vm: AppViewModel, openIntent: (Intent) -> Unit) {
    AutostartHint(vm, openIntent)
    if (!vm.bridgeWanted || vm.batteryUnrestricted) return
    val ctx = LocalContext.current
    val scheme = MaterialTheme.colorScheme
    Spacer(Modifier.height(14.dp))
    Surface(
        shape = InstrumentLargeRadius,
        color = scheme.tertiaryContainer,
        border = BorderStroke(1.dp, scheme.tertiary.copy(alpha = 0.4f)),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(Modifier.padding(18.dp)) {
            Text(stringResource(R.string.keepalive_title), style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold, color = scheme.onTertiaryContainer)
            Spacer(Modifier.height(4.dp))
            Text(
                stringResource(R.string.keepalive_text),
                style = MaterialTheme.typography.bodyMedium,
                color = scheme.onTertiaryContainer,
            )
            Spacer(Modifier.height(12.dp))
            Button(onClick = { openIntent(Keepalive.batteryIntent(ctx)) }, shapes = ButtonDefaults.shapes()) {
                Text(stringResource(R.string.action_allow))
            }
        }
    }
}
