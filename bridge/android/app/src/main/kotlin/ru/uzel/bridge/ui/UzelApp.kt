package ru.uzel.bridge.ui

import android.content.Intent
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
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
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
fun isWide(): Boolean = LocalConfiguration.current.screenWidthDp >= 600

@OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun UzelApp(vm: AppViewModel, onStart: () -> Unit, openIntent: (Intent) -> Unit) {
    val snackbar = remember { SnackbarHostState() }
    val wide = isWide()
    val res = LocalContext.current.resources
    val deleted = stringResource(R.string.note_deleted)
    val undo = stringResource(R.string.action_undo)
    val scheme = MaterialTheme.colorScheme

    LaunchedEffect(vm.message) {
        val text = vm.message ?: return@LaunchedEffect
        vm.message = null
        snackbar.showSnackbar(text, duration = SnackbarDuration.Short)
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
    BackHandler(enabled = vm.tab != Tab.HOME) { vm.tab = Tab.HOME }

    Row(Modifier.fillMaxSize().background(scheme.background)) {
        if (wide) {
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
                    LargeFlexibleTopAppBar(
                        title = {
                            Text(
                                stringResource(TABS.first { it.tab == vm.tab }.title),
                                fontWeight = FontWeight.Bold,
                            )
                        },
                        subtitle = {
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
                                    style = MaterialTheme.typography.labelMedium.copy(fontFamily = FontFamily.Monospace),
                                    color = scheme.onSurfaceVariant,
                                )
                            }
                        },
                        actions = {
                            IconButton(onClick = { vm.showSettings = true }) {
                                Icon(Icons.Outlined.Settings, contentDescription = stringResource(R.string.settings))
                            }
                        },
                        scrollBehavior = scroll,
                        colors = TopAppBarDefaults.topAppBarColors(
                            containerColor = scheme.background,
                            scrolledContainerColor = scheme.surfaceContainer,
                        ),
                    )
                    HorizontalDivider(color = scheme.outlineVariant.copy(alpha = 0.65f))
                }
            },
            bottomBar = {
                if (!wide) {
                    Column {
                        HorizontalDivider(color = scheme.outlineVariant.copy(alpha = 0.65f))
                        ShortNavigationBar(containerColor = scheme.surfaceContainer) {
                            TABS.forEach { spec ->
                                ShortNavigationBarItem(
                                    selected = vm.tab == spec.tab,
                                    onClick = { vm.tab = spec.tab },
                                    icon = { TabIcon(vm, spec) },
                                    label = { Text(stringResource(spec.title)) },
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
        vm.snapshot.connected -> res.getString(R.string.state_connected)
        else -> res.getString(R.string.state_disconnected)
    }
    Tab.DAY -> vm.day.value?.let {
        res.getString(R.string.sub_day, res.count(R.plurals.conversations, it.conversations.size), it.speech)
    } ?: res.getString(R.string.loading)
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
