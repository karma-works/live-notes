package works.karma.livenotes.companion.ui

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import works.karma.livenotes.companion.R
import works.karma.livenotes.companion.record.Recording
import works.karma.livenotes.companion.record.RecordingService

class MainActivity : ComponentActivity() {
    private val vm: MainViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        if (savedInstanceState == null) handleIntent(intent)
        setContent { LiveNotesTheme { Root(vm) } }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleIntent(intent)
    }

    private fun handleIntent(intent: Intent?) {
        val data = intent?.data ?: return
        if (data.scheme == "livenotes") vm.pairFromLink(data.toString())
    }
}

private enum class Screen { MAIN, SETTINGS }

@Composable
private fun Root(vm: MainViewModel) {
    val context = LocalContext.current
    val pairing by vm.pairing.collectAsStateWithLifecycle()
    val recording by Recording.active.collectAsStateWithLifecycle()
    val openNote by vm.openNote.collectAsStateWithLifecycle()
    val startFailed by Recording.startFailed.collectAsStateWithLifecycle()
    var screen by rememberSaveable { mutableStateOf(Screen.MAIN) }
    var askBattery by remember { mutableStateOf(false) }
    val snackbar = remember { SnackbarHostState() }

    LaunchedEffect(Unit) {
        vm.messages.collect { m ->
            val text = if (m.arg != null) context.getString(m.text, m.arg) else context.getString(m.text)
            if (m.openSettings) {
                val r = snackbar.showSnackbar(text, context.getString(R.string.open_settings), duration = SnackbarDuration.Long)
                if (r == SnackbarResult.ActionPerformed) openAppSettings(context)
            } else {
                snackbar.showSnackbar(text)
            }
        }
    }
    LaunchedEffect(startFailed) {
        if (startFailed) {
            Recording.startFailed.value = false
            snackbar.showSnackbar(context.getString(R.string.record_failed))
        }
    }

    val permissions = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { result ->
        if (result[Manifest.permission.RECORD_AUDIO] == true) {
            RecordingService.start(context)
            askBattery = shouldAskBattery(context)
        } else {
            // Snackbar with a way to the system settings, where a "don't ask again" can be undone.
            vm.showMessage(Message(R.string.mic_denied, openSettings = true))
        }
    }
    val startRecording = {
        val needed = buildList {
            add(Manifest.permission.RECORD_AUDIO)
            if (Build.VERSION.SDK_INT >= 33) add(Manifest.permission.POST_NOTIFICATIONS)
        }
        val missing = needed.filter { ContextCompat.checkSelfPermission(context, it) != PackageManager.PERMISSION_GRANTED }
        if (missing.isEmpty()) {
            RecordingService.start(context)
            askBattery = shouldAskBattery(context)
        } else {
            permissions.launch(missing.toTypedArray())
        }
    }

    when {
        recording != null -> RecordingScreen(
            active = recording!!,
            level = Recording.level,
            snackbar = snackbar,
            onStop = { RecordingService.stop(context) },
        )
        pairing == null -> PairingScreen(vm, snackbar)
        openNote != null -> {
            BackHandler { vm.closeNote() }
            NoteScreen(openNote!!, vm, onBack = { vm.closeNote() })
        }
        screen == Screen.SETTINGS -> {
            BackHandler { screen = Screen.MAIN }
            SettingsScreen(pairing!!, onBack = { screen = Screen.MAIN }, onDisconnect = {
                vm.disconnect()
                screen = Screen.MAIN
            })
        }
        else -> MainScreen(vm, snackbar, onRecord = startRecording, onSettings = { screen = Screen.SETTINGS })
    }

    if (askBattery) {
        BatteryDialog(
            onAllow = {
                askBattery = false
                markBatteryAsked(context)
                requestBatteryExemption(context)
            },
            onDismiss = {
                askBattery = false
                markBatteryAsked(context)
            },
        )
    }
}

@Composable
private fun BatteryDialog(onAllow: () -> Unit, onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        text = { Text(stringResource(R.string.battery_reason)) },
        confirmButton = { TextButton(onClick = onAllow) { Text(stringResource(R.string.battery_allow)) } },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.not_now)) } },
    )
}

private fun prefs(context: Context) = context.getSharedPreferences("ui", Context.MODE_PRIVATE)

/** Asked once, right after the first recording started, and only if not already exempt. */
private fun shouldAskBattery(context: Context): Boolean {
    if (prefs(context).getBoolean("battery_asked", false)) return false
    val pm = context.getSystemService(PowerManager::class.java)
    return !pm.isIgnoringBatteryOptimizations(context.packageName)
}

private fun markBatteryAsked(context: Context) = prefs(context).edit().putBoolean("battery_asked", true).apply()

@SuppressLint("BatteryLife") // Long recordings on aggressive OEMs are exactly the accepted use case.
private fun requestBatteryExemption(context: Context) {
    val intent = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:${context.packageName}"))
    try {
        context.startActivity(intent)
    } catch (_: android.content.ActivityNotFoundException) {
        context.startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
    }
}

fun openAppSettings(context: Context) {
    context.startActivity(
        Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${context.packageName}"))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
    )
}

