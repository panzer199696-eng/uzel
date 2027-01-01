package ru.uzel.bridge.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import ru.uzel.bridge.AppViewModel
import ru.uzel.bridge.Loadable
import ru.uzel.bridge.R
import ru.uzel.bridge.core.RecentSpeech

/** Опрос идёт только по явной просьбе и только пока окно перед глазами. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun RecentSpeechSheet(vm: AppViewModel, close: () -> Unit) {
    val owner = LocalLifecycleOwner.current
    var state by remember { mutableStateOf(Loadable<RecentSpeech>(loading = true)) }
    LaunchedEffect(owner, vm) {
        owner.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            vm.readingSpeech = true
            try {
                while (isActive) {
                    state = vm.recentSpeech()
                    delay(if (state.error == null) 8_000 else 20_000)
                }
            } finally {
                vm.readingSpeech = false
                state = Loadable(loading = true)
            }
        }
    }
    val data = state.value
    val error = state.error
    ModalBottomSheet(
        onDismissRequest = close,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
    ) {
        Column(Modifier.fillMaxWidth().fillMaxHeight(.84f).padding(horizontal = 20.dp)) {
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(stringResource(R.string.fresh_heading), modifier = Modifier.weight(1f),
                    style = MaterialTheme.typography.titleLarge)
                TextButton(onClick = close) { Text(stringResource(R.string.fresh_close)) }
            }
            if (state.loading) LinearProgressIndicator(Modifier.fillMaxWidth())
            if (error != null) ErrorBanner(error, Modifier.padding(top = 8.dp))
            if (data != null) {
                val note = when {
                    data.pending > 0 -> R.string.fresh_waiting
                    data.lines.isEmpty() -> R.string.fresh_silence
                    else -> R.string.fresh_explain
                }
                Text(stringResource(note), modifier = Modifier.padding(vertical = 12.dp),
                    color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodyMedium)
                LazyColumn(Modifier.fillMaxWidth().weight(1f)) {
                    items(data.lines, key = { it.id }) { row ->
                        HorizontalDivider()
                        val source = stringResource(if (row.call) R.string.fresh_call else R.string.tab_home)
                        Text("${row.started}  ·  $source", modifier = Modifier.padding(top = 12.dp, bottom = 4.dp),
                            color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.labelLarge)
                        Text(row.text, modifier = Modifier.fillMaxWidth().padding(bottom = 14.dp),
                            style = MaterialTheme.typography.bodyLarge)
                    }
                    if (data.truncated) item {
                        Text(stringResource(R.string.fresh_limit), modifier = Modifier.padding(vertical = 14.dp),
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }
        }
    }
}
