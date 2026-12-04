package works.karma.livenotes.companion.ui

import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.UriHandler
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.mikepenz.markdown.coil3.Coil3ImageTransformerImpl
import com.mikepenz.markdown.m3.Markdown
import com.mikepenz.markdown.m3.markdownTypography
import works.karma.livenotes.companion.R
import works.karma.livenotes.companion.notes.NoteMarkdown

/** One note, read-only: title, date, the Markdown body with its images. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun NoteScreen(ui: NoteUi, vm: MainViewModel, onBack: () -> Unit) {
    val context = LocalContext.current
    Scaffold(
        topBar = {
            TopAppBar(
                title = {},
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = stringResource(R.string.back))
                    }
                },
            )
        },
    ) { padding ->
        val note = ui.note
        when {
            note == null && ui.loading -> Box(Modifier.padding(padding).fillMaxSize(), contentAlignment = Alignment.Center) {
                CircularProgressIndicator()
            }
            note == null -> Column(Modifier.padding(padding).padding(24.dp)) {
                Text(stringResource(R.string.note_load_failed), style = MaterialTheme.typography.bodyLarge)
                TextButton(onClick = { vm.open(ui.summary) }, modifier = Modifier.padding(top = 8.dp)) {
                    Text(stringResource(R.string.try_again))
                }
            }
            else -> {
                val title = note.title.ifBlank { ui.summary.title }
                val markdown = remember(note) { NoteMarkdown.prepare(note.content, note.path, title, vm::fileUrl) }
                val folder = NoteMarkdown.folderOf(note.path)
                val uriHandler = remember(note.path) {
                    object : UriHandler {
                        override fun openUri(uri: String) {
                            val local = NoteMarkdown.resolve(folder, uri)
                            if (local != null && local.endsWith(".md", ignoreCase = true)) {
                                vm.openPath(local)
                                return
                            }
                            try {
                                context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(uri)))
                            } catch (_: ActivityNotFoundException) {
                                // Not openable on the phone (e.g. a file link); ignore.
                            }
                        }
                    }
                }
                Column(
                    Modifier.padding(padding).fillMaxSize().verticalScroll(rememberScrollState())
                        .padding(horizontal = 16.dp).navigationBarsPadding(),
                ) {
                    Text(title, style = MaterialTheme.typography.headlineSmall)
                    val date = formatCreated(context, note.created ?: ui.summary.created)
                    val meta = listOfNotNull(date, ui.cachedAt?.let { stringResource(R.string.offline_copy) }).joinToString(" · ")
                    if (meta.isNotEmpty()) {
                        Text(meta, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(top = 4.dp, bottom = 12.dp))
                    }
                    CompositionLocalProvider(LocalUriHandler provides uriHandler) {
                        Markdown(
                            content = markdown,
                            imageTransformer = Coil3ImageTransformerImpl,
                            // Headings in reading size, not the renderer's display sizes.
                            typography = markdownTypography(
                                h1 = MaterialTheme.typography.headlineSmall,
                                h2 = MaterialTheme.typography.titleLarge,
                                h3 = MaterialTheme.typography.titleMedium,
                                h4 = MaterialTheme.typography.titleSmall,
                                h5 = MaterialTheme.typography.titleSmall,
                                h6 = MaterialTheme.typography.titleSmall,
                            ),
                            modifier = Modifier.fillMaxWidth().padding(bottom = 24.dp),
                        )
                    }
                }
            }
        }
    }
}
