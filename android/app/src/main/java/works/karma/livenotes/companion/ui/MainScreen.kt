package works.karma.livenotes.companion.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Clear
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import works.karma.livenotes.companion.R
import works.karma.livenotes.companion.api.NoteSummary
import works.karma.livenotes.companion.notes.Problem

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun MainScreen(vm: MainViewModel, snackbar: SnackbarHostState, onRecord: () -> Unit, onSettings: () -> Unit) {
    val query by vm.query.collectAsStateWithLifecycle()
    val notes by vm.notes.collectAsStateWithLifecycle()
    val queue by vm.queue.collectAsStateWithLifecycle()
    val issue by vm.serverIssue.collectAsStateWithLifecycle()
    val context = LocalContext.current

    Scaffold(
        snackbarHost = { SnackbarHost(snackbar) },
        topBar = {
            Row(
                Modifier.fillMaxWidth().statusBarsPadding().padding(start = 16.dp, end = 4.dp, top = 8.dp, bottom = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                OutlinedTextField(
                    value = query,
                    onValueChange = { vm.query.value = it },
                    modifier = Modifier.weight(1f),
                    placeholder = { Text(stringResource(R.string.search_notes)) },
                    leadingIcon = { Icon(Icons.Default.Search, contentDescription = null) },
                    trailingIcon = {
                        if (query.isNotEmpty()) {
                            IconButton(onClick = { vm.query.value = "" }) {
                                Icon(Icons.Default.Clear, contentDescription = stringResource(R.string.clear_search))
                            }
                        }
                    },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                    shape = MaterialTheme.shapes.extraLarge,
                )
                IconButton(onClick = onSettings) {
                    Icon(Icons.Default.Settings, contentDescription = stringResource(R.string.settings))
                }
            }
        },
        bottomBar = {
            Box(Modifier.fillMaxWidth().navigationBarsPadding().padding(16.dp)) {
                RecordButton(stringResource(R.string.record_start), onRecord)
            }
        },
    ) { padding ->
        Column(Modifier.padding(padding).fillMaxSize()) {
            when (issue) {
                ServerIssue.UNAUTHORIZED -> StatusLine(stringResource(R.string.server_unauthorized), error = true)
                ServerIssue.OUTDATED -> StatusLine(stringResource(R.string.server_outdated), error = true)
                null -> Unit
            }
            QueueSection(queue, onResend = vm::resend, onDiscard = vm::discard)
            notes.cachedAt?.let { StatusLine(stringResource(R.string.offline_as_of, formatMillis(context, it))) }
            PullToRefreshBox(
                isRefreshing = notes.loading && notes.notes != null,
                onRefresh = vm::refresh,
                modifier = Modifier.fillMaxSize(),
            ) {
                val list = notes.notes
                when {
                    list == null && notes.loading -> Unit // first load: nothing to show yet, keeps it calm
                    list == null -> EmptyState(
                        if (notes.problem == Problem.UNREACHABLE) stringResource(R.string.unreachable_no_cache)
                        else stringResource(R.string.notes_load_failed),
                        action = stringResource(R.string.try_again),
                        onAction = vm::refresh,
                    )
                    list.isEmpty() && query.isNotBlank() -> EmptyState(stringResource(R.string.search_empty, query.trim()))
                    list.isEmpty() -> EmptyState(stringResource(R.string.notes_empty))
                    else -> NoteList(list, onOpen = vm::open)
                }
            }
        }
    }
}

@Composable
fun RecordButton(label: String, onClick: () -> Unit) {
    Button(
        onClick = onClick,
        modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp),
        colors = ButtonDefaults.buttonColors(containerColor = RecordRed, contentColor = androidx.compose.ui.graphics.Color.White),
    ) {
        Text(label, fontSize = 17.sp, fontWeight = FontWeight.Medium)
    }
}

@Composable
private fun NoteList(notes: List<NoteSummary>, onOpen: (NoteSummary) -> Unit) {
    val context = LocalContext.current
    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(bottom = 8.dp)) {
        items(notes, key = { it.path }) { note ->
            Column(
                Modifier.fillMaxWidth().clickable { onOpen(note) }.heightIn(min = 56.dp).padding(horizontal = 16.dp, vertical = 10.dp),
                verticalArrangement = Arrangement.Center,
            ) {
                Text(note.title, style = MaterialTheme.typography.bodyLarge, maxLines = 2, overflow = TextOverflow.Ellipsis)
                val secondary = note.snippet?.takeIf { it.isNotBlank() } ?: formatCreated(context, note.created)
                if (secondary != null) {
                    Text(
                        secondary,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            HorizontalDivider(Modifier.padding(start = 16.dp), color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))
        }
    }
}

@Composable
fun StatusLine(text: String, error: Boolean = false) {
    Text(
        text,
        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp),
        style = MaterialTheme.typography.bodySmall,
        color = if (error) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

@Composable
fun EmptyState(text: String, action: String? = null, onAction: () -> Unit = {}) {
    // A LazyColumn so pull-to-refresh also works on an empty screen.
    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(24.dp)) {
        item {
            Text(text, style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
            if (action != null) {
                TextButton(onClick = onAction, modifier = Modifier.padding(top = 8.dp)) { Text(action) }
            }
        }
    }
}
