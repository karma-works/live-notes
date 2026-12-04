package works.karma.livenotes.companion.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import works.karma.livenotes.companion.R
import works.karma.livenotes.companion.queue.ItemKind
import works.karma.livenotes.companion.queue.ItemState
import works.karma.livenotes.companion.queue.LocalError
import works.karma.livenotes.companion.queue.QueueItem

/**
 * Only there while something is waiting, processing or failed: one line that expands to the
 * items. Failed items show the reason and "Send again" / "Discard". Failed ones start expanded,
 * because they need the user.
 */
@Composable
fun QueueSection(items: List<QueueItem>, onResend: (String) -> Unit, onDiscard: (String) -> Unit) {
    val visible = items.filter { it.state != ItemState.RECORDING }
    if (visible.isEmpty()) return
    val failed = visible.count { it.state == ItemState.FAILED }
    val waiting = visible.count { it.state == ItemState.WAITING }
    val processing = visible.count { it.state == ItemState.PROCESSING }
    var expanded by rememberSaveable { mutableStateOf(false) }
    val open = expanded || failed > 0

    val summary = buildList {
        if (failed > 0) add(pluralStringResource(R.plurals.queue_failed, failed, failed))
        if (waiting > 0) add(pluralStringResource(R.plurals.queue_waiting, waiting, waiting))
        if (processing > 0) add(pluralStringResource(R.plurals.queue_processing, processing, processing))
    }.joinToString(" · ")

    Column(Modifier.fillMaxWidth()) {
        Row(
            Modifier.fillMaxWidth()
                .clickable(role = Role.Button, onClickLabel = stringResource(if (open) R.string.collapse else R.string.expand)) {
                    expanded = !open
                }
                .heightIn(min = 48.dp)
                .padding(horizontal = 16.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                summary,
                modifier = Modifier.weight(1f),
                style = MaterialTheme.typography.bodyMedium,
                color = if (failed > 0) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Icon(if (open) Icons.Default.KeyboardArrowUp else Icons.Default.KeyboardArrowDown, contentDescription = null)
        }
        AnimatedVisibility(open, enter = expandVertically(tween(150)), exit = shrinkVertically(tween(150))) {
            Column {
                visible.forEach { QueueRow(it, onResend, onDiscard) }
            }
        }
        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
    }
}

@Composable
private fun QueueRow(item: QueueItem, onResend: (String) -> Unit, onDiscard: (String) -> Unit) {
    val context = LocalContext.current
    val label = when (item.kind) {
        ItemKind.AUDIO -> stringResource(R.string.item_recording, formatMillis(context, item.createdAt))
        ItemKind.SHARE -> item.title ?: item.url ?: item.text?.lineSequence()?.firstOrNull() ?: stringResource(R.string.item_share)
    }
    Column(Modifier.fillMaxWidth().padding(start = 16.dp, end = 8.dp, top = 6.dp, bottom = 6.dp)) {
        Text(label, style = MaterialTheme.typography.bodyMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
        val status = when (item.state) {
            ItemState.WAITING -> stringResource(R.string.status_waiting)
            ItemState.PROCESSING -> stageLabel(item.stage)
            ItemState.FAILED -> item.error ?: when (item.localError) {
                LocalError.MISSING_AUDIO -> stringResource(R.string.error_missing_audio)
                else -> stringResource(R.string.error_rejected)
            }
            ItemState.RECORDING -> ""
        }
        Text(
            status,
            style = MaterialTheme.typography.bodySmall,
            color = if (item.state == ItemState.FAILED) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
        )
        if (item.state == ItemState.FAILED) {
            Row {
                if (item.localError != LocalError.MISSING_AUDIO) {
                    TextButton(onClick = { onResend(item.id) }) { Text(stringResource(R.string.resend)) }
                }
                TextButton(onClick = { onDiscard(item.id) }) { Text(stringResource(R.string.discard)) }
            }
        }
    }
}

@Composable
private fun stageLabel(stage: String?): String = stringResource(
    when (stage) {
        "queued" -> R.string.stage_queued
        "converting" -> R.string.stage_converting
        "transcribing" -> R.string.stage_transcribing
        "summarizing" -> R.string.stage_summarizing
        "fetching" -> R.string.stage_fetching
        "writing" -> R.string.stage_writing
        else -> R.string.stage_processing
    },
)
