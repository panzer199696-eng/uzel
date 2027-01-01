package ru.uzel.bridge.ui

import android.content.Intent
import androidx.compose.animation.animateColorAsState
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.Send
import androidx.compose.material.icons.rounded.Bookmark
import androidx.compose.material.icons.rounded.BookmarkAdd
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Delete
import androidx.compose.material.icons.rounded.EditNote
import androidx.compose.material.icons.rounded.Forum
import androidx.compose.material.icons.rounded.MoreVert
import androidx.compose.material.icons.rounded.PushPin
import androidx.compose.material.icons.rounded.RadioButtonUnchecked
import androidx.compose.material.icons.rounded.Share
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.SwipeToDismissBox
import androidx.compose.material3.SwipeToDismissBoxValue
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberSwipeToDismissBoxState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.dp
import ru.uzel.bridge.AppViewModel
import ru.uzel.bridge.R
import ru.uzel.bridge.core.ConversationCard
import ru.uzel.bridge.core.Note

@Composable
fun NotesScreen(vm: AppViewModel) {
    var draft by rememberSaveable { mutableStateOf("") }
    var editing by remember { mutableStateOf<Note?>(null) }

    LazyColumn(
        Modifier.fillMaxSize(),
        contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 96.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        item {
            Row(verticalAlignment = Alignment.CenterVertically) {
                OutlinedTextField(
                    value = draft,
                    onValueChange = { draft = it },
                    placeholder = { Text(stringResource(R.string.note_hint)) },
                    modifier = Modifier.weight(1f),
                    shape = InstrumentRadius,
                    maxLines = 5,
                    keyboardOptions = KeyboardOptions(
                        capitalization = KeyboardCapitalization.Sentences,
                        imeAction = ImeAction.Done,
                    ),
                    keyboardActions = KeyboardActions(onDone = {
                        vm.addNote(draft)
                        draft = ""
                    }),
                )
                Spacer(Modifier.size(8.dp))
                FilledIconButton(
                    onClick = {
                        if (draft.isBlank()) vm.addMoment() else vm.addNote(draft)
                        draft = ""
                    },
                    shape = InstrumentRadius,
                    modifier = Modifier.size(54.dp),
                ) {
                    Icon(
                        if (draft.isBlank()) Icons.Rounded.BookmarkAdd else Icons.AutoMirrored.Rounded.Send,
                        contentDescription = stringResource(if (draft.isBlank()) R.string.shortcut_moment else R.string.save),
                    )
                }
            }
            Text(
                stringResource(R.string.notes_help),
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(start = 4.dp, top = 6.dp, end = 64.dp),
            )
        }
        if (!vm.configured) {
            item {
                FilledTonalButton(onClick = { vm.showSettings = true }) {
                    Text(stringResource(R.string.connect_offline))
                }
            }
        }
        if (vm.notes.isEmpty()) {
            item {
                EmptyState(
                    Icons.Rounded.EditNote,
                    stringResource(R.string.notes_empty_title),
                    stringResource(R.string.notes_empty_text),
                )
            }
        }
        items(vm.notes, key = { it.id }) { note ->
            SwipeNote(
                note = note,
                link = vm.momentLinks[note.id],
                onDelete = { vm.deleteNote(note) },
                onToggleDone = { vm.toggleDone(note) },
                onTogglePin = { vm.togglePin(note) },
                onEdit = { editing = note },
                onOpenConversation = { vm.openConversation(it) },
            )
        }
    }

    editing?.let { note ->
        EditDialog(
            note = note,
            onDismiss = { editing = null },
            onSave = { text ->
                vm.editNote(note.id, text)
                editing = null
            },
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun SwipeNote(
    note: Note,
    link: ConversationCard?,
    onDelete: () -> Unit,
    onToggleDone: () -> Unit,
    onTogglePin: () -> Unit,
    onEdit: () -> Unit,
    onOpenConversation: (Long) -> Unit,
) {
    val state = rememberSwipeToDismissBoxState()
    SwipeToDismissBox(
        state = state,
        enableDismissFromStartToEnd = false,
        onDismiss = { if (it == SwipeToDismissBoxValue.EndToStart) onDelete() },
        backgroundContent = {
            if (state.dismissDirection != SwipeToDismissBoxValue.EndToStart) return@SwipeToDismissBox
            val color by animateColorAsState(
                if (state.targetValue == SwipeToDismissBoxValue.EndToStart) MaterialTheme.colorScheme.errorContainer
                else Color.Transparent,
                label = "swipe",
            )
            Surface(shape = InstrumentRadius, color = color, modifier = Modifier.fillMaxSize()) {
                Box(Modifier.fillMaxSize().padding(horizontal = 24.dp), contentAlignment = Alignment.CenterEnd) {
                    Icon(Icons.Rounded.Delete, stringResource(R.string.delete), tint = MaterialTheme.colorScheme.onErrorContainer)
                }
            }
        },
    ) {
        NoteCard(note, link, onDelete, onToggleDone, onTogglePin, onEdit, onOpenConversation)
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun NoteCard(
    note: Note,
    link: ConversationCard?,
    onDelete: () -> Unit,
    onToggleDone: () -> Unit,
    onTogglePin: () -> Unit,
    onEdit: () -> Unit,
    onOpenConversation: (Long) -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    val ctx = LocalContext.current
    val res = LocalResources.current
    var menu by remember { mutableStateOf(false) }
    val momentInk = if (note.pinned) scheme.primary else scheme.tertiary
    val borderColor = when {
        note.pinned -> scheme.primary.copy(alpha = 0.4f)
        note.moment -> scheme.tertiary.copy(alpha = 0.4f)
        else -> scheme.outlineVariant
    }
    Surface(
        shape = InstrumentRadius,
        color = when {
            note.pinned -> scheme.primaryContainer.copy(alpha = 0.35f)
            note.moment -> scheme.tertiaryContainer.copy(alpha = 0.35f)
            else -> scheme.surfaceContainer
        },
        border = BorderStroke(1.dp, borderColor),
        modifier = Modifier.fillMaxWidth().combinedClickable(onClick = onEdit, onLongClick = { menu = true }),
    ) {
        Column(Modifier.padding(start = 6.dp, end = 4.dp, top = 6.dp, bottom = 12.dp)) {
            Row(verticalAlignment = Alignment.Top) {
                IconButton(onClick = onToggleDone) {
                    Icon(
                        if (note.done) Icons.Rounded.CheckCircle else Icons.Rounded.RadioButtonUnchecked,
                        contentDescription = stringResource(R.string.done),
                        tint = if (note.done) scheme.primary else scheme.outline,
                    )
                }
                Column(Modifier.weight(1f).padding(top = 10.dp)) {
                    if (note.moment) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Icon(Icons.Rounded.Bookmark, null, tint = momentInk, modifier = Modifier.size(15.dp))
                            Spacer(Modifier.size(5.dp))
                            Text(
                                stringResource(R.string.moment_label, whenText(res, note.createdAt)),
                                style = MaterialTheme.typography.labelMedium.copy(fontFamily = FontFamily.Monospace),
                                color = momentInk,
                                fontWeight = FontWeight.Bold,
                            )
                        }
                        if (note.text.isNotBlank()) Spacer(Modifier.height(4.dp))
                    }
                    if (note.text.isNotBlank()) {
                        Text(
                            note.text,
                            style = MaterialTheme.typography.bodyLarge,
                            textDecoration = if (note.done) TextDecoration.LineThrough else null,
                            color = if (note.done) scheme.onSurfaceVariant else scheme.onSurface,
                        )
                    }
                    if (!note.moment) {
                        Spacer(Modifier.height(4.dp))
                        Text(
                            whenText(res, note.createdAt),
                            style = MaterialTheme.typography.labelSmall.copy(fontFamily = FontFamily.Monospace),
                            color = scheme.onSurfaceVariant,
                        )
                    }
                }
                if (note.pinned) {
                    Icon(Icons.Rounded.PushPin, stringResource(R.string.pinned), tint = scheme.primary, modifier = Modifier.padding(top = 12.dp).size(18.dp))
                }
                Box {
                    IconButton(onClick = { menu = true }) { Icon(Icons.Rounded.MoreVert, stringResource(R.string.more)) }
                    DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                        DropdownMenuItem(
                            text = { Text(stringResource(if (note.pinned) R.string.unpin else R.string.pin)) },
                            leadingIcon = { Icon(Icons.Rounded.PushPin, null) },
                            onClick = { menu = false; onTogglePin() },
                        )
                        DropdownMenuItem(
                            text = { Text(stringResource(R.string.share)) },
                            leadingIcon = { Icon(Icons.Rounded.Share, null) },
                            onClick = {
                                menu = false
                                val text = buildString {
                                    if (note.moment) append(res.getString(R.string.share_moment, whenText(res, note.createdAt))).append('\n')
                                    append(note.text)
                                    link?.summary?.let { append("\n\n").append(res.getString(R.string.share_conversation, link.started, it)) }
                                }.trim()
                                val send = Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, text)
                                ctx.startActivity(Intent.createChooser(send, res.getString(R.string.share_title)))
                            },
                        )
                        DropdownMenuItem(
                            text = { Text(stringResource(R.string.delete)) },
                            leadingIcon = { Icon(Icons.Rounded.Delete, null) },
                            onClick = { menu = false; onDelete() },
                        )
                    }
                }
            }
            if (note.moment && link != null) {
                Surface(
                    onClick = { onOpenConversation(link.id) },
                    shape = RoundedCornerShape(12.dp),
                    color = scheme.surfaceContainerHigh,
                    border = instrumentBorder(),
                    modifier = Modifier.fillMaxWidth().padding(start = 12.dp, end = 12.dp, top = 8.dp),
                ) {
                    Row(Modifier.padding(11.dp), verticalAlignment = Alignment.CenterVertically) {
                        Surface(shape = RoundedCornerShape(8.dp), color = scheme.primary.copy(alpha = 0.14f)) {
                            Icon(
                                Icons.Rounded.Forum, null,
                                tint = scheme.primary,
                                modifier = Modifier.padding(7.dp).size(16.dp),
                            )
                        }
                        Spacer(Modifier.size(10.dp))
                        Column(Modifier.weight(1f)) {
                            Text(
                                stringResource(R.string.link_conversation, link.started, link.ended, link.duration),
                                style = MaterialTheme.typography.labelMedium.copy(fontFamily = FontFamily.Monospace),
                                fontWeight = FontWeight.SemiBold,
                            )
                            Text(
                                link.summary ?: statusLabel(res, link.status),
                                style = MaterialTheme.typography.bodySmall,
                                color = scheme.onSurfaceVariant,
                                maxLines = 2,
                            )
                        }
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun EditDialog(note: Note, onDismiss: () -> Unit, onSave: (String) -> Unit) {
    var text by remember { mutableStateOf(note.text) }
    val res = LocalResources.current
    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Text(
                if (note.moment) {
                    stringResource(R.string.moment_label, whenText(res, note.createdAt))
                } else {
                    stringResource(R.string.note_title)
                },
            )
        },
        text = {
            OutlinedTextField(
                value = text,
                onValueChange = { text = it },
                placeholder = { Text(stringResource(R.string.note_placeholder)) },
                modifier = Modifier.fillMaxWidth(),
                minLines = 3,
                keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Sentences),
            )
        },
        confirmButton = { TextButton(onClick = { onSave(text) }) { Text(stringResource(R.string.save)) } },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.cancel)) } },
    )
}
