package ru.uzel.bridge.ui

import ru.uzel.bridge.core.Pairing
import ru.uzel.bridge.core.normalCallFolder
import android.content.Intent
import android.content.res.Resources
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.BatteryChargingFull
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.History
import androidx.compose.material.icons.rounded.Language
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.NotificationsOff
import androidx.compose.material.icons.rounded.RocketLaunch
import androidx.compose.material.icons.rounded.SystemUpdate
import androidx.compose.material.icons.rounded.Visibility
import androidx.compose.material.icons.rounded.VisibilityOff
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.TextButton
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import ru.uzel.bridge.AppViewModel
import ru.uzel.bridge.BuildConfig
import ru.uzel.bridge.CallsSync
import ru.uzel.bridge.Keepalive
import ru.uzel.bridge.LastExit
import ru.uzel.bridge.R
import ru.uzel.bridge.core.ExitKind
import ru.uzel.bridge.core.healthProbe
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

@OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun SettingsScreen(vm: AppViewModel, openIntent: (Intent) -> Unit, onBack: () -> Unit) {
    val ctx = LocalContext.current
    val res = LocalResources.current
    val scope = rememberCoroutineScope()
    var url by remember { mutableStateOf(vm.prefs.coreUrl) }
    var remoteUrl by remember { mutableStateOf(vm.prefs.coreUrlRemote) }
    var uid by remember { mutableStateOf(vm.prefs.uid) }
    var token by remember { mutableStateOf(vm.prefs.apiToken) }
    var showToken by remember { mutableStateOf(false) }
    var manual by remember { mutableStateOf(false) }
    var background by remember { mutableStateOf(false) }
    var firmware by remember { mutableStateOf(false) }
    val valid = Pairing.validBase(url) && (remoteUrl.isBlank() || Pairing.validBase(remoteUrl))
    var check by remember { mutableStateOf<String?>(null) }
    val launchQr = qrAction(
        res.getString(R.string.qr_scan),
        denied = { check = res.getString(R.string.qr_permission) },
    ) { raw ->
        val invite = Pairing.parse(raw)
        if (invite == null) check = res.getString(R.string.qr_error)
        else android.app.AlertDialog.Builder(ctx)
            .setMessage(res.getString(R.string.qr_confirm, invite.address))
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(android.R.string.ok) { _, _ ->
                scope.launch {
                    check = res.getString(R.string.checking)
                    val key = withContext(Dispatchers.IO) { runCatching { invite.redeem() }.getOrNull() }
                    if (key == null) check = res.getString(R.string.qr_error)
                    else {
                        url = invite.base
                        remoteUrl = ""
                        token = key
                        showToken = false
                        manual = false
                        check = res.getString(if (vm.saveConnection(url, "", uid, key)) R.string.qr_ok else R.string.qr_error)
                    }
                }
            }.show()
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(stringResource(if (vm.configured) R.string.settings else R.string.app_name)) },
                navigationIcon = {
                    if (vm.configured) {
                        IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Rounded.ArrowBack, stringResource(R.string.back)) }
                    } else {
                        Image(painterResource(R.drawable.uzel_mark), null, Modifier.padding(start = 12.dp).size(34.dp))
                    }
                },
            )
        },
    ) { inner ->
        Box(Modifier.fillMaxSize().padding(inner), contentAlignment = Alignment.TopCenter) {
            Column(
                Modifier.widthIn(max = 640.dp).fillMaxWidth().verticalScroll(rememberScrollState())
                    .padding(horizontal = 16.dp).padding(bottom = 32.dp),
            ) {
                if (!vm.configured) {
                    Text(stringResource(R.string.connect_title),
                        modifier = Modifier.padding(vertical = 16.dp), style = MaterialTheme.typography.headlineSmall)
                    Group {
                        listOf(R.string.connect_help, R.string.connect_pc, R.string.connect_scan).forEachIndexed { index, text ->
                            Row(Modifier.fillMaxWidth().padding(vertical = 5.dp),
                                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                                Surface(
                                    shape = CircleShape,
                                    color = MaterialTheme.colorScheme.primaryContainer,
                                    contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
                                    modifier = Modifier.size(32.dp),
                                ) {
                                    Box(contentAlignment = Alignment.Center) {
                                        Text((index + 1).toString(), style = MaterialTheme.typography.titleMedium)
                                    }
                                }
                                Text(stringResource(text), style = MaterialTheme.typography.bodyLarge)
                            }
                        }
                    }
                    Spacer(Modifier.height(16.dp))
                } else {
                    SectionHeader(stringResource(R.string.section_connection))
                    Text(stringResource(when (vm.coreOnline) {
                        true -> R.string.core_answers
                        false -> R.string.core_unavailable
                        null -> R.string.checking
                    }), style = MaterialTheme.typography.bodyMedium)
                }
                Button(enabled = !vm.sendingSaved, onClick = launchQr, modifier = Modifier.fillMaxWidth()) {
                    Text(stringResource(R.string.qr_scan))
                }
                TextButton(onClick = { manual = !manual; showToken = false; check = null }) {
                    Text(stringResource(if (manual) R.string.hide_options else R.string.manual_connection))
                }
                if (manual) Group {
                    OutlinedTextField(
                        url, { url = it; check = null }, label = { Text(stringResource(R.string.core_address)) },
                        singleLine = true, modifier = Modifier.fillMaxWidth(),
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                    )
                    OutlinedTextField(
                        remoteUrl, { remoteUrl = it; check = null }, label = { Text(stringResource(R.string.core_address_remote)) },
                        supportingText = { Text(stringResource(R.string.core_address_remote_hint)) },
                        singleLine = true, modifier = Modifier.fillMaxWidth(),
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                    )
                    OutlinedTextField(uid, { uid = it }, label = { Text(stringResource(R.string.phone_uid)) }, singleLine = true, modifier = Modifier.fillMaxWidth())
                    OutlinedTextField(
                        token, { token = it }, label = { Text(stringResource(R.string.core_token)) },
                        singleLine = true, modifier = Modifier.fillMaxWidth(),
                        visualTransformation = if (showToken) VisualTransformation.None else PasswordVisualTransformation(),
                        trailingIcon = {
                            IconButton(onClick = { showToken = !showToken }) {
                                Icon(if (showToken) Icons.Rounded.VisibilityOff else Icons.Rounded.Visibility, stringResource(R.string.show))
                            }
                        },
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                        Button(enabled = valid && !vm.sendingSaved, onClick = {
                            if (vm.saveConnection(url, remoteUrl, uid, token)) {
                                manual = false
                                showToken = false
                                check = res.getString(R.string.saved)
                            }
                        }, shapes = ButtonDefaults.shapes()) { Text(stringResource(R.string.save)) }
                        FilledTonalButton(enabled = valid, onClick = {
                            check = res.getString(R.string.checking)
                            scope.launch {
                                // Оба адреса проверяются по отдельности: видно, какой именно молчит.
                                val (home, away) = withContext(Dispatchers.IO) {
                                    healthProbe(url.trim(), 5_000) to
                                        (remoteUrl.trim().takeIf { it.isNotEmpty() }?.let { healthProbe(it, 5_000) })
                                }
                                check = res.getString(
                                    when {
                                        away == null -> if (home) R.string.core_answers else R.string.core_unavailable
                                        home && away -> R.string.core_answers_both
                                        home -> R.string.core_answers_home_only
                                        away -> R.string.core_answers_remote_only
                                        else -> R.string.core_unavailable
                                    },
                                )
                            }
                        }, shapes = ButtonDefaults.shapes()) { Text(stringResource(R.string.check)) }
                    }
                    if (!valid) Text(stringResource(R.string.invalid_address), style = MaterialTheme.typography.bodySmall)
                }
                check?.let { Text(it, style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant) }
                if (!vm.configured) {
                    Text(stringResource(R.string.connect_privacy), style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(top = 16.dp))
                    TextButton(onClick = onBack) { Text(stringResource(R.string.offline_notes)) }
                    return@Column
                }

                CallsSection(vm, openIntent)

                SectionHeader(stringResource(R.string.section_background))
                FilledTonalButton(onClick = { background = !background }) {
                    Text(stringResource(if (background) R.string.hide_options else R.string.background_help))
                }
                if (background) Group {
                    vm.lastExit?.let { e ->
                        CheckRow(
                            icon = Icons.Rounded.History,
                            ok = if (e.kind == ExitKind.FORCED || e.kind == ExitKind.CRASH) false else null,
                            title = stringResource(R.string.exit_last, whenText(res, e.atMs)),
                            text = exitText(res, e),
                            action = null,
                        )
                    }
                    // Из модели: она перечитывает это при возврате на экран.
                    val battery = vm.batteryUnrestricted
                    CheckRow(
                        icon = Icons.Rounded.BatteryChargingFull,
                        ok = battery,
                        title = stringResource(if (battery) R.string.battery_ok else R.string.battery_limited),
                        text = stringResource(R.string.battery_text),
                        action = if (battery) null else stringResource(R.string.action_allow) to { openIntent(Keepalive.batteryIntent(ctx)) },
                    )
                    CheckRow(
                        icon = Icons.Rounded.RocketLaunch,
                        // Состояние автозапуска система не сообщает — судим по делу:
                        // мост лежал, хотя должен был подняться, или сторож поднимал его сам.
                        ok = when {
                            vm.wakeBlocked -> false
                            vm.selfRaiseProven -> true
                            else -> null
                        },
                        title = stringResource(
                            when {
                                vm.wakeBlocked -> R.string.autostart_title_blocked
                                vm.selfRaiseProven -> R.string.autostart_title_ok
                                else -> R.string.autostart_title
                            },
                        ),
                        text = stringResource(R.string.autostart_text) + " " + stringResource(Keepalive.autostartHintRes()),
                        action = stringResource(R.string.open) to { openIntent(Keepalive.appDetailsIntent(ctx)) },
                    )
                    CheckRow(
                        icon = Icons.Rounded.RocketLaunch,
                        ok = null,
                        title = stringResource(R.string.coloros_title),
                        text = stringResource(R.string.coloros_text),
                        action = stringResource(R.string.open) to { openIntent(Keepalive.colorOsBatteryIntent(ctx)) },
                    )
                    CheckRow(
                        icon = Icons.Rounded.Lock,
                        ok = true,
                        title = stringResource(R.string.swipe_title),
                        text = stringResource(R.string.swipe_text),
                        action = null,
                    )
                    val notif = Keepalive.canPostNotifications(ctx)
                    CheckRow(
                        icon = Icons.Rounded.NotificationsOff,
                        ok = notif,
                        title = stringResource(if (notif) R.string.notif_allowed else R.string.notif_off),
                        text = stringResource(if (notif) R.string.notif_allowed_text else R.string.notif_off_text),
                        action = stringResource(R.string.notifications) to { openIntent(Keepalive.notificationSettingsIntent(ctx)) },
                    )
                }

                SectionHeader(stringResource(R.string.section_application_update))
                Group { ApplicationUpdate(openIntent, vm.bridgeWanted || vm.sendingSaved || vm.firmwareBusy) }

                TextButton(onClick = { firmware = !firmware }, enabled = !vm.firmwareBusy) {
                    Text(stringResource(if (firmware) R.string.hide_options else R.string.section_firmware))
                }
                if (firmware || vm.firmwareBusy) Group {
                    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
                        if (uri != null) vm.updateFirmware(uri)
                    }
                    CheckRow(
                        icon = Icons.Rounded.SystemUpdate,
                        ok = null,
                        title = stringResource(R.string.ota_title),
                        text = stringResource(
                            R.string.ota_text,
                            vm.prefs.pendantAddress ?: stringResource(R.string.pendant_never),
                        ),
                        action = if (vm.firmwareBusy) null else stringResource(R.string.choose_firmware) to {
                            picker.launch(arrayOf("application/zip", "application/octet-stream", "*/*"))
                        },
                    )
                    vm.firmwareState?.let {
                        Text(it, style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }

                SectionHeader(stringResource(R.string.section_look))
                Group {
                    SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
                        listOf(
                            stringResource(R.string.theme_system),
                            stringResource(R.string.theme_light),
                            stringResource(R.string.theme_dark),
                        ).forEachIndexed { i, label ->
                            SegmentedButton(
                                selected = vm.themeMode == i,
                                onClick = { vm.setTheme(i) },
                                shape = SegmentedButtonDefaults.itemShape(i, 3),
                            ) { Text(label) }
                        }
                    }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text(stringResource(R.string.dynamic_title), style = MaterialTheme.typography.titleSmall)
                            Text(stringResource(R.string.dynamic_text), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        Switch(checked = vm.dynamicColor, onCheckedChange = vm::setDynamic)
                    }
                }

                // Язык: по системе; на Android 13+ — свой язык для УЗЛА в системных настройках.
                SectionHeader(stringResource(R.string.section_language))
                Group {
                    CheckRow(
                        icon = Icons.Rounded.Language,
                        ok = null,
                        title = res.locale().getDisplayLanguage(res.locale()).replaceFirstChar { it.titlecase(res.locale()) },
                        text = stringResource(R.string.language_text),
                        action = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                            stringResource(R.string.language_action) to {
                                openIntent(
                                    Intent(Settings.ACTION_APP_LOCALE_SETTINGS)
                                        .setData(Uri.fromParts("package", ctx.packageName, null)),
                                )
                            }
                        } else {
                            null
                        },
                    )
                }

                Spacer(Modifier.height(24.dp))
                Text(
                    stringResource(R.string.about, BuildConfig.VERSION_NAME) +
                        (vm.coreStatus?.version?.let { "\n" + stringResource(R.string.core_version, it) } ?: ""),
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 4.dp),
                )
            }
        }
    }
}

/**
 * «Звонки»: записи системного диктофона уходят в ядро вместе с именем, номером и
 * направлением. Разрешения на аудио и журнал вызовов — только при включении.
 */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun CallsSection(vm: AppViewModel, openIntent: (Intent) -> Unit) {
    val ctx = LocalContext.current
    val res = LocalResources.current
    LaunchedEffect(Unit) { vm.refreshCallsStats() }
    var denied by remember { mutableStateOf(false) }
    val ask = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        // Уведомления для карточек — по желанию; без аудио и журнала функция не работает.
        val ok = CallsSync.missing(ctx).isEmpty()
        denied = !ok
        vm.enableCalls(ok)
    }
    SectionHeader(stringResource(R.string.section_calls))
    Group {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(stringResource(R.string.calls_title), style = MaterialTheme.typography.titleSmall)
                Text(stringResource(R.string.calls_text), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            Switch(
                checked = vm.callsEnabled,
                onCheckedChange = { on ->
                    if (!on) {
                        vm.disableCalls()
                    } else {
                        val need = CallsSync.missing(ctx)
                        if (need.isEmpty()) vm.enableCalls(true) else ask.launch(need.toTypedArray())
                    }
                },
            )
        }
        if (denied && !vm.callsEnabled) {
            // Снэкбара в настройках нет; повторно система может и не спросить — ведём в карточку приложения.
            Text(stringResource(R.string.calls_no_permission), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
            FilledTonalButton(onClick = { openIntent(Keepalive.appDetailsIntent(ctx)) }, shapes = ButtonDefaults.shapes()) {
                Text(stringResource(R.string.calls_open_permissions))
            }
        }
        if (!vm.callsEnabled) return@Group

        // «С какого дня»: конкретные даты понятнее, чем «со дня включения».
        Text(stringResource(R.string.calls_since), style = MaterialTheme.typography.labelLarge)
        val zone = ZoneId.systemDefault()
        val enabledDay = Instant.ofEpochMilli(vm.prefs.callsEnabledAt.takeIf { it > 0 } ?: System.currentTimeMillis())
            .atZone(zone).toLocalDate()
        val fmt = DateTimeFormatter.ofPattern(res.getString(R.string.fmt_day), res.locale())
        SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
            listOf(enabledDay, enabledDay.minusDays(7)).forEachIndexed { i, d ->
                SegmentedButton(
                    selected = vm.callsRange == i,
                    onClick = { vm.chooseCallsRange(i) },
                    shape = SegmentedButtonDefaults.itemShape(i, 2),
                ) { Text(stringResource(R.string.calls_since_day, d.format(fmt)), maxLines = 1) }
            }
        }

        val st = vm.callsStats
        FlowRow(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(16.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            for ((label, count) in listOf(
                R.string.calls_sent to st.sent, R.string.calls_waiting to st.waiting, R.string.calls_errors to st.errors,
            )) {
                val error = label == R.string.calls_errors && count > 0
                Text(
                    stringResource(label) + " " + count,
                    style = MaterialTheme.typography.labelLarge,
                    color = if (error) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface,
                )
            }
        }

        val valid = normalCallFolder(vm.callsFolder) != null
        val edited = vm.callsFolder != vm.prefs.callsFolder
        OutlinedTextField(
            vm.callsFolder, vm::editCallsFolder, isError = !valid,
            label = { Text(stringResource(R.string.calls_folder)) },
            supportingText = {
                Text(stringResource(if (valid) R.string.calls_folder_hint else R.string.calls_folder_invalid))
            },
            singleLine = true, modifier = Modifier.fillMaxWidth(),
        )
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            FilledTonalButton(
                onClick = vm::applyCallsFolder, enabled = valid && !vm.callsSyncing, shapes = ButtonDefaults.shapes(),
            ) {
                Text(stringResource(if (edited) R.string.calls_folder_apply else R.string.calls_sync_now))
            }
            if (edited) {
                TextButton(onClick = { vm.editCallsFolder(vm.prefs.callsFolder) }) {
                    Text(stringResource(R.string.calls_folder_reset))
                }
            } else {
                val checked = st.checkedAt
                Text(
                    if (vm.callsSyncing) stringResource(R.string.checking)
                    else if (checked > 0) stringResource(R.string.calls_checked, agoText(res, checked))
                    else "",
                    modifier = Modifier.padding(vertical = 14.dp),
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

/** «Принудительная остановка системой: «…»» — вид остановки и текст системы, если он есть. */
private fun exitText(res: Resources, e: LastExit): String {
    val kind = res.getString(
        when (e.kind) {
            ExitKind.FORCED -> R.string.exit_forced
            ExitKind.CRASH -> R.string.exit_crash
            ExitKind.LOW_MEMORY -> R.string.exit_low_memory
            ExitKind.UPDATE -> R.string.exit_update
            ExitKind.NORMAL -> R.string.exit_normal
            ExitKind.OTHER -> R.string.exit_other
        },
    )
    val why = e.description?.takeIf { it.isNotBlank() } ?: res.getString(R.string.exit_code, e.reason)
    return "$kind: $why"
}

@Composable
private fun Group(content: @Composable () -> Unit) {
    Surface(
        shape = InstrumentLargeRadius,
        color = MaterialTheme.colorScheme.surfaceContainer,
        border = instrumentBorder(),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) { content() }
    }
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun CheckRow(icon: ImageVector, ok: Boolean?, title: String, text: String, action: Pair<String, () -> Unit>?) {
    val scheme = MaterialTheme.colorScheme
    Row(verticalAlignment = Alignment.Top) {
        Icon(
            when (ok) {
                true -> Icons.Rounded.CheckCircle
                false -> Icons.Rounded.ErrorOutline
                null -> icon
            },
            null,
            tint = when (ok) {
                true -> scheme.primary
                false -> scheme.error
                null -> scheme.onSurfaceVariant
            },
            modifier = Modifier.padding(top = 2.dp).size(24.dp),
        )
        Spacer(Modifier.size(14.dp))
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.titleSmall)
            Text(text, style = MaterialTheme.typography.bodySmall, color = scheme.onSurfaceVariant)
            if (action != null) {
                Spacer(Modifier.height(6.dp))
                FilledTonalButton(onClick = action.second, shapes = ButtonDefaults.shapes()) { Text(action.first) }
            }
        }
    }
}
