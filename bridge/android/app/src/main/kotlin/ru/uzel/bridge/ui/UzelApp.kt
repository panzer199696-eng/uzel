package ru.uzel.bridge.ui

import android.content.Intent
import androidx.compose.foundation.Image
import androidx.compose.ui.res.painterResource
import android.content.res.Resources
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.EditNote
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material.icons.outlined.Sensors
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material.icons.outlined.TaskAlt
import androidx.compose.material.icons.outlined.ViewDay
import androidx.compose.material.icons.rounded.EditNote
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material.icons.rounded.Sensors
import androidx.compose.material.icons.rounded.TaskAlt
import androidx.compose.material.icons.rounded.ViewDay
import androidx.compose.material3.Badge
import androidx.compose.material3.BadgedBox
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LargeFlexibleTopAppBar
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationRail
import androidx.compose.material3.NavigationRailItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.ShortNavigationBar
import androidx.compose.material3.ShortNavigationBarItem
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.foundation.text.TextAutoSize
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.sp
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import ru.uzel.bridge.AppViewModel
import ru.uzel.bridge.R
import ru.uzel.bridge.Tab

private data class TabSpec(val tab: Tab, val title: Int, val icon: ImageVector, val selectedIcon: ImageVector)

private val TABS = listOf(
    TabSpec(Tab.HOME, R.string.tab_home, Icons.Outlined.Sensors, Icons.Rounded.Sensors),
    TabSpec(Tab.DAY, R.string.tab_day, Icons.Outlined.ViewDay, Icons.Rounded.ViewDay),
    TabSpec(Tab.TAILS, R.string.tab_tails, Icons.Outlined.TaskAlt, Icons.Rounded.TaskAlt),
    TabSpec(Tab.NOTES, R.string.tab_notes, Icons.Outlined.EditNote, Icons.Rounded.EditNote),
    TabSpec(Tab.SEARCH, R.string.tab_search, Icons.Outlined.Search, Icons.Rounded.Search),
)

/** Широкий экран — раскрытый Find N5 и вообще всё от 600 dp. */
@Composable
fun isWide(): Boolean {
    val size = LocalWindowInfo.current.containerSize
    return with(LocalDensity.current) { size.width.toDp() >= 600.dp }
}

@Composable
internal fun twoPanels(): Boolean {
    val size = LocalWindowInfo.current.containerSize
    return with(LocalDensity.current) { size.width.toDp() >= 800.dp && fontScale < 1.3f }
}

@Composable
internal fun compactPhone(): Boolean {
    val size = LocalWindowInfo.current.containerSize
    return with(LocalDensity.current) {
        size.height.toDp() < 710.dp || size.width.toDp() < 360.dp || fontScale >= 1.2f
    }
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun UzelApp(vm: AppViewModel, onStart: () -> Unit, openIntent: (Intent) -> Unit) {
    val snackbar = remember { SnackbarHostState() }
    val wide = isWide()
    val res = LocalResources.current
    val deleted = stringResource(R.string.note_deleted)
    val undo = stringResource(R.string.action_undo)
    val scheme = MaterialTheme.colorScheme

    LaunchedEffect(vm.message) {
        val text = vm.message ?: return@LaunchedEffect
        snackbar.showSnackbar(text, duration = SnackbarDuration.Short)
        if (vm.message == text) vm.message = null
    }
    LaunchedEffect(vm.tailUndo) {
        val u = vm.tailUndo ?: return@LaunchedEffect
        val r = snackbar.showSnackbar(u.text, actionLabel = undo, duration = SnackbarDuration.Short)
        if (r == SnackbarResult.ActionPerformed) vm.undoTail() else vm.tailUndoShown()
    }
    LaunchedEffect(vm.lastDeleted) {
        if (vm.lastDeleted == null) return@LaunchedEffect
        val r = snackbar.showSnackbar(deleted, actionLabel = undo, duration = SnackbarDuration.Short)
        if (r == SnackbarResult.ActionPerformed) vm.undoDelete()
    }

    if (vm.showSettings) {
        BackHandler { vm.showSettings = false }
        SettingsScreen(vm, openIntent, onBack = { vm.showSettings = false })
        return
    }
    BackHandler(enabled = vm.tab != vm.startTab) { vm.tab = vm.startTab }

    Row(Modifier.fillMaxSize().background(scheme.background)) {
        if (wide && vm.configured) {
            NavigationRail(
                modifier = Modifier.windowInsetsPadding(WindowInsets.safeDrawing),
                containerColor = scheme.surfaceContainer,
            ) {
                Box(Modifier.padding(vertical = 12.dp)) {}
                TABS.forEach { spec ->
                    NavigationRailItem(
                        selected = vm.tab == spec.tab,
                        onClick = { vm.tab = spec.tab },
                        icon = { TabIcon(vm, spec) },
                        label = { Text(stringResource(spec.title)) },
                    )
                }
            }
            Box(Modifier.width(1.dp).fillMaxHeight().background(scheme.outlineVariant))
        }

        val scroll = TopAppBarDefaults.exitUntilCollapsedScrollBehavior()
        Scaffold(
            modifier = Modifier.weight(1f).nestedScroll(scroll.nestedScrollConnection),
            containerColor = scheme.background,
            snackbarHost = { SnackbarHost(snackbar) },
            topBar = {
                Column {
                    val title: @Composable () -> Unit = {
                        Text(
                            stringResource(TABS.first { it.tab == vm.tab }.title),
                            fontWeight = FontWeight.Bold,
                            maxLines = 1,
                        )
                    }
                    val subtitle: @Composable () -> Unit = {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            val dotColor = when {
                                !vm.bridgeWanted -> scheme.outline
                                vm.snapshot.connected -> scheme.primary
                                else -> scheme.tertiary
                            }
                            Box(Modifier.size(7.dp).clip(CircleShape).background(dotColor))
                            Spacer(Modifier.width(7.dp))
                            Text(
                                subtitleFor(res, vm),
                                style = MaterialTheme.typography.labelMedium,
                                color = scheme.onSurfaceVariant,
                                maxLines = 1, overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                    val brand: @Composable () -> Unit = {
                        Image(painterResource(R.drawable.uzel_mark), null,
                            Modifier.padding(start = 12.dp, end = 4.dp).size(34.dp))
                    }
                    val settings: @Composable () -> Unit = {
                        IconButton(onClick = { vm.showSettings = true }) {
                            Icon(Icons.Outlined.Settings, contentDescription = stringResource(R.string.settings))
                        }
                    }
                    val colors = TopAppBarDefaults.topAppBarColors(
                        containerColor = scheme.background, scrolledContainerColor = scheme.surfaceContainer,
                    )
                    if (compactPhone()) {
                        TopAppBar(
                            navigationIcon = brand,
                            title = { Column { title(); subtitle() } },
                            actions = { settings() },
                            colors = colors,
                        )
                    } else {
                        LargeFlexibleTopAppBar(
                            navigationIcon = brand,
                            title = title,
                            subtitle = subtitle,
                            actions = { settings() },
                            scrollBehavior = scroll,
                            colors = colors,
                        )
                    }
                    HorizontalDivider(color = scheme.outlineVariant.copy(alpha = 0.65f))
                }
            },
            bottomBar = {
                if (!wide && vm.configured) {
                    Column {
                        HorizontalDivider(color = scheme.outlineVariant.copy(alpha = 0.65f))
                        ShortNavigationBar(containerColor = scheme.surfaceContainer) {
                            TABS.forEach { spec ->
                                ShortNavigationBarItem(
                                    selected = vm.tab == spec.tab,
                                    onClick = { vm.tab = spec.tab },
                                    icon = { TabIcon(vm, spec) },
                                    label = {
                                        Text(stringResource(spec.title), maxLines = 1,
                                            autoSize = TextAutoSize.StepBased(8.sp, 12.sp, 0.5.sp))
                                    },
                                )
                            }
                        }
                    }
                }
            },
        ) { inner ->
            Box(
                Modifier.fillMaxSize().padding(inner),
                contentAlignment = Alignment.TopCenter,
            ) {
                AnimatedContent(
                    targetState = vm.tab,
                    transitionSpec = { fadeIn() togetherWith fadeOut() },
                    modifier = Modifier.widthIn(max = if (wide) 980.dp else 640.dp),
                    label = "tab",
                ) { tab ->
                    when (tab) {
                        Tab.HOME -> HomeScreen(vm, onStart, openIntent)
                        Tab.DAY -> DayScreen(vm)
                        Tab.TAILS -> TailsScreen(vm, openIntent)
                        Tab.NOTES -> NotesScreen(vm)
                        Tab.SEARCH -> SearchScreen(vm)
                    }
                }
            }
        }
    }

    if (vm.openedId != null) ConversationSheet(vm)
}

private fun subtitleFor(res: Resources, vm: AppViewModel): String = when (vm.tab) {
    Tab.HOME -> when {
        !vm.bridgeWanted -> res.getString(R.string.sub_bridge_off)
        vm.snapshot.waitingForBluetooth -> res.getString(R.string.state_radio_off)
        vm.snapshot.connected -> res.getString(R.string.state_connected)
        else -> res.getString(R.string.state_disconnected)
    }
    Tab.DAY -> vm.day.value?.let {
        res.getString(R.string.sub_day, res.count(R.plurals.conversations, it.conversations.count { c -> c.status == "closed" }), it.speech)
    } ?: res.getString(if (vm.day.error != null) R.string.not_loaded else R.string.loading)
    Tab.TAILS -> tailsSubtitle(res, vm)
    Tab.NOTES -> notesCount(res, vm.notes.size)
    Tab.SEARCH -> res.getString(R.string.sub_search)
}

/** Значок вкладки; у «Хвостов» — число новых янтарным бейджем. */
@Composable
private fun TabIcon(vm: AppViewModel, spec: TabSpec) {
    val scheme = MaterialTheme.colorScheme
    val icon = if (vm.tab == spec.tab) spec.selectedIcon else spec.icon
    val n = if (spec.tab == Tab.TAILS) vm.tailsNew else 0
    if (n > 0) {
        BadgedBox(
            badge = {
                Badge(
                    containerColor = scheme.tertiary,
                    contentColor = scheme.onTertiary,
                ) {
                    Text(
                        if (n > 99) "99+" else n.toString(),
                        fontFamily = FontFamily.Monospace,
                        fontWeight = FontWeight.Bold,
                    )
                }
            },
        ) { Icon(icon, null) }
    } else {
        Icon(icon, null)
    }
}

private fun notesCount(res: Resources, n: Int): String =
    if (n == 0) res.getString(R.string.notes_empty_sub) else res.count(R.plurals.notes, n)
