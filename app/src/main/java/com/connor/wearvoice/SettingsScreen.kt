package com.connor.wearvoice

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import kotlinx.coroutines.launch
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.TextFieldDefaults
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import java.net.HttpURLConnection
import java.net.URL
import android.os.Handler
import android.os.Looper
import com.connor.wearvoice.data.AdbImport
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.ui.text.font.FontWeight

private val mainHandler = Handler(Looper.getMainLooper())

/**
 * Haptics settings (v8). Entered only by completing the hold-to-confirm
 * circular fill on the recording screen, which discards the recording;
 * Done finishes the activity, so leaving settings never starts a
 * recording. Everything here reads and writes the SharedPreferences
 * patterns in HapticPrefs, and previews play through Haptics.
 *
 * [interactive] is false while the finger that completed the hold is
 * still down (see WearVoiceScreen): rows render but ignore clicks
 * until that press has been released.
 */

private val SettingsBackground = Color(0xFF1C1C1E)
private val SelectedBlue = Color(0xFF7AC7FF)

@Composable
internal fun SettingsHomeScreen(
    serverBaseUrl: String?,
    startPattern: HapticPattern,
    endPattern: HapticPattern,
    triggerMode: TriggerPrefs.Mode,
    interactive: Boolean,
    onCycleTrigger: () -> Unit,
    onOpenServer: () -> Unit,
    onOpenCue: (CueKind) -> Unit,
    onOpenDiagnostics: () -> Unit,
    onReset: () -> Unit,
    onDone: () -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(SettingsBackground)
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 20.dp, vertical = 24.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(
            text = "Settings",
            style = MaterialTheme.typography.titleLarge,
            color = Color.White,
            textAlign = TextAlign.Center,
            modifier = Modifier.padding(bottom = 8.dp),
        )
        SettingsRow(
            label = "Trigger",
            summary = when (triggerMode) {
                TriggerPrefs.Mode.TWIST -> "Twist to start and stop"
                TriggerPrefs.Mode.RAISE -> "Raise wrist to talk"
                TriggerPrefs.Mode.OFF -> "Off"
            },
            interactive = interactive,
            onClick = onCycleTrigger,
        )
        SettingsRow(
            label = "Server",
            summary = serverBaseUrl ?: "Not set",
            interactive = interactive,
            onClick = onOpenServer,
        )
        SettingsRow(
            label = CueKind.START.title,
            summary = "${startPattern.selectionName()} · ${startPattern.describe()}",
            interactive = interactive,
            onClick = { onOpenCue(CueKind.START) },
        )
        SettingsRow(
            label = CueKind.END.title,
            summary = "${endPattern.selectionName()} · ${endPattern.describe()}",
            interactive = interactive,
            onClick = { onOpenCue(CueKind.END) },
        )
        SettingsRow(
            label = "Diagnostics",
            summary = "Raise counters and traces",
            interactive = interactive,
            onClick = onOpenDiagnostics,
        )
        SettingsRow(
            label = "Reset defaults",
            summary = "Both cues to Double",
            interactive = interactive,
            onClick = onReset,
        )
        SettingsRow(
            label = "Done",
            summary = "",
            interactive = interactive,
            onClick = onDone,
        )
    }
}

@Composable
internal fun DiagnosticsScreen(
    interactive: Boolean,
    onBack: () -> Unit,
) {
    val context = LocalContext.current
    var counters by remember { mutableStateOf(Diagnostics.counters(context)) }
    var tuning by remember { mutableStateOf(TuningPrefs.load(context)) }
    var status by remember { mutableStateOf("") }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(SettingsBackground)
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 20.dp, vertical = 24.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(
            text = "Diagnostics",
            style = MaterialTheme.typography.titleLarge,
            color = Color.White,
            textAlign = TextAlign.Center,
            modifier = Modifier.padding(bottom = 8.dp),
        )
        for (row in counters) {
            Text(
                text = row,
                style = MaterialTheme.typography.bodySmall,
                color = Color.White,
                modifier = Modifier.padding(vertical = 1.dp),
            )
        }
        Text(
            text = "Tuning: raise ${tuning.raiseThreshold}, " +
                "window ${tuning.listeningWindowMs} ms, " +
                "speech ${tuning.speechRms}-${tuning.speechCeilingRms}, " +
                "swing x${tuning.speechSwingRatio}, " +
                "silence ${tuning.silenceStopMs} ms, " +
                "dictation ${tuning.dictationStopMs} ms after ${tuning.dictationArmMs} ms speech",
            style = MaterialTheme.typography.bodySmall,
            color = SelectedBlue,
            textAlign = TextAlign.Center,
            modifier = Modifier.padding(top = 8.dp),
        )
        Text(
            text = "Twist: start ${tuning.twistStartGyro} rad/s, " +
                "${tuning.twistAngleDeg} deg in ${tuning.twistWindowMs} ms, " +
                "settle ${tuning.twistSettleGyro} rad/s, " +
                "refractory ${tuning.twistRefractoryMs} ms, " +
                "send after ${tuning.twistMinSpeechMs} ms speech",
            style = MaterialTheme.typography.bodySmall,
            color = SelectedBlue,
            textAlign = TextAlign.Center,
            modifier = Modifier.padding(top = 4.dp),
        )
        if (status.isNotEmpty()) {
            Text(
                text = status,
                style = MaterialTheme.typography.bodySmall,
                color = SelectedBlue,
                textAlign = TextAlign.Center,
                modifier = Modifier.padding(top = 4.dp),
            )
        }
        SettingsRow(
            label = "Mark missed trigger",
            summary = "A raise that did not arm just now",
            interactive = interactive,
            onClick = {
                val tagged = Diagnostics.maybeTagMissed(context, "settings_marker")
                if (!tagged) {
                    Diagnostics.onMissed(context, "settings_marker")
                    Diagnostics.event(context, "missed_marker", mapOf("recent_raise" to false))
                    Diagnostics.persistWindow(context, "missed", "marker_no_recent_raise", emptyMap())
                }
                counters = Diagnostics.counters(context)
                status = "Marked"
            },
        )
        SettingsRow(
            label = "Export traces",
            summary = "Copy to Download (pull over ADB)",
            interactive = interactive,
            onClick = {
                DiagnosticsReceiver.exportViaMediaStore(context)
                status = "Exported to Download"
            },
        )
        SettingsRow(
            label = "Refresh",
            summary = "",
            interactive = interactive,
            onClick = {
                counters = Diagnostics.counters(context)
                tuning = TuningPrefs.load(context)
            },
        )
        SettingsRow(
            label = "Back",
            summary = "",
            interactive = interactive,
            onClick = onBack,
        )
    }
}

@Composable
internal fun ServerEditorScreen(
    initialBaseUrl: String?,
    initialToken: String?,
    interactive: Boolean,
    onBack: () -> Unit,
) {
    val context = LocalContext.current
    var baseUrl by remember { mutableStateOf(initialBaseUrl.orEmpty()) }
    var token by remember { mutableStateOf(initialToken.orEmpty()) }
    // Settings import: a bundle from the synced folder, one approval
    // tap, then the fields carry the imported values for Save.
    var importError by remember { mutableStateOf<String?>(null) }
    var imported by remember { mutableStateOf(false) }
    // The ADB pairing: when allowed, an adb shell can apply a bundle
    // for this app without the tap (data/AdbImport.kt). Toggled here
    // so it can also be revoked without touching app data.
    var adbAllowed by remember { mutableStateOf(AdbImport.approved(context)) }
    Spacer(Modifier.height(4.dp))
    Row {
        Text(
            "ADB import: " + if (adbAllowed) "always allowed" else "asks every time",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(vertical = 8.dp, horizontal = 4.dp),
        )
        Text(
            if (adbAllowed) "Revoke" else "Allow",
            color = MaterialTheme.colorScheme.primary,
            fontWeight = FontWeight.Medium,
            modifier = Modifier
                .clickable {
                    AdbImport.setApproved(context, !adbAllowed)
                    adbAllowed = !adbAllowed
                }
                .padding(vertical = 8.dp, horizontal = 4.dp),
        )
    }

    val importPicker = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        try {
            val text = context.contentResolver.openInputStream(uri)
                ?.bufferedReader()?.use { it.readText() }
                ?: throw InvalidBundleException("Could not read the selected file.")
            val bundle = SettingsImport.parse(text)
            val applied = SettingsImport.apply(bundle, context)
            if (applied.isEmpty()) throw InvalidBundleException("No fields this app uses.")
            importError = null
            imported = true
            baseUrl = ServerPrefs.savedBaseUrl(context).orEmpty()
            token = ""
        } catch (e: WrongAppException) {
            imported = false
            importError = e.message
        } catch (e: Exception) {
            imported = false
            importError = e.message ?: e.toString()
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(SettingsBackground)
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 20.dp, vertical = 24.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(
            text = "Server",
            style = MaterialTheme.typography.titleLarge,
            color = Color.White,
            textAlign = TextAlign.Center,
            modifier = Modifier.padding(bottom = 4.dp),
        )
        Text(
            text = "Recordings upload to <server>/wear/voice.",
            style = MaterialTheme.typography.bodySmall,
            color = SelectedBlue,
            textAlign = TextAlign.Center,
            modifier = Modifier.padding(bottom = 8.dp),
        )
        ServerField(
            value = baseUrl,
            onValueChange = { baseUrl = it },
            label = "Server URL",
            masked = false,
            interactive = interactive,
        )
        ServerField(
            value = token,
            onValueChange = { token = it },
            label = "Token",
            masked = true,
            interactive = interactive,
        )
        val shownError = importError
        if (shownError != null) {
            Text(
                text = shownError,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error,
                textAlign = TextAlign.Center,
                modifier = Modifier.padding(bottom = 4.dp),
            )
        }
        if (imported) {
            Text(
                text = "Imported. Check the values and Save.",
                style = MaterialTheme.typography.bodySmall,
                color = SelectedBlue,
                textAlign = TextAlign.Center,
                modifier = Modifier.padding(bottom = 4.dp),
            )
        }
        SettingsRow(
            label = if (imported) "Import another settings file" else "Import settings file",
            summary = "From the synced settings folder",
            interactive = interactive,
            onClick = {
                importPicker.launch(
                    arrayOf("application/json", "text/plain", "application/octet-stream")
                )
            },
        )
        val canSave = baseUrl.isNotBlank() && token.isNotBlank()
        // Connection test: a harmless authenticated GET to
        // <base>/wear/voice with the entered token. Any HTTP answer at
        // all proves the server is reachable and shows the raw code;
        // network failures show the raw error. Nothing is saved by a
        // test; no clip is sent.
        var testResult by remember { mutableStateOf("") }
        var testing by remember { mutableStateOf(false) }
        SettingsRow(
            label = if (testing) "Testing..." else "Test connection",
            summary = if (canSave) "" else "URL and token required",
            interactive = interactive && canSave && !testing,
            onClick = {
                testing = true
                testResult = ""
                val url = baseUrl.trim().trimEnd('/')
                val tok = token.trim()
                Thread {
                    val result = try {
                        val conn = (URL("$url/wear/voice").openConnection() as HttpURLConnection).apply {
                            requestMethod = "GET"
                            connectTimeout = 10_000
                            readTimeout = 10_000
                            setRequestProperty("x-wear-token", tok)
                        }
                        val code = conn.responseCode
                        conn.disconnect()
                        "HTTP $code from $url/wear/voice"
                    } catch (e: Exception) {
                        "Failed: ${e.message ?: e.javaClass.simpleName}"
                    }
                    mainHandler.post {
                        testResult = result
                        testing = false
                    }
                }.start()
            },
        )
        if (testResult.isNotEmpty()) {
            Text(
                text = testResult,
                style = MaterialTheme.typography.bodySmall,
                color = Color.White,
                textAlign = TextAlign.Center,
                modifier = Modifier.padding(top = 4.dp),
            )
        }
        SettingsRow(
            label = "Save",
            summary = if (canSave) "" else "URL and token required",
            interactive = interactive && canSave,
            onClick = {
                ServerPrefs.save(context, baseUrl, token)
                onBack()
            },
        )
        SettingsRow(
            label = "Clear",
            summary = "Stop uploading",
            interactive = interactive,
            onClick = {
                ServerPrefs.clear(context)
                baseUrl = ""
                token = ""
            },
        )
        SettingsRow(
            label = "Back",
            summary = "",
            interactive = interactive,
            onClick = onBack,
        )
    }
}

@Composable
private fun ServerField(
    value: String,
    onValueChange: (String) -> Unit,
    label: String,
    masked: Boolean,
    interactive: Boolean,
) {
    OutlinedTextField(
        value = value,
        onValueChange = onValueChange,
        label = { Text(label, color = SelectedBlue) },
        enabled = interactive,
        singleLine = true,
        visualTransformation = if (masked) PasswordVisualTransformation() else androidx.compose.ui.text.input.VisualTransformation.None,
        keyboardOptions = KeyboardOptions(keyboardType = if (masked) KeyboardType.Password else KeyboardType.Uri),
        colors = TextFieldDefaults.colors(
            focusedTextColor = Color.White,
            unfocusedTextColor = Color.White,
            focusedContainerColor = Color(0xFF2C2C2E),
            unfocusedContainerColor = Color(0xFF2C2C2E),
            cursorColor = SelectedBlue,
            focusedIndicatorColor = SelectedBlue,
            unfocusedIndicatorColor = Color.DarkGray,
        ),
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 4.dp),
    )
}

@Composable
private fun SettingsRow(
    label: String,
    summary: String,
    interactive: Boolean,
    onClick: () -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(enabled = interactive, onClick = onClick)
            .padding(vertical = 10.dp),
    ) {
        Text(text = label, style = MaterialTheme.typography.titleMedium, color = Color.White)
        if (summary.isNotEmpty()) {
            Text(text = summary, style = MaterialTheme.typography.bodySmall, color = SelectedBlue)
        }
    }
}

@Composable
internal fun CueEditorScreen(
    cue: CueKind,
    initialPattern: HapticPattern,
    interactive: Boolean,
    onBack: () -> Unit,
) {
    val context = LocalContext.current
    var pattern by remember(cue) { mutableStateOf(initialPattern) }

    fun apply(newPattern: HapticPattern, playPreview: Boolean) {
        pattern = newPattern
        HapticPrefs.save(context, cue, newPattern)
        if (playPreview) Haptics.preview(context, newPattern)
    }

    // Values the custom steppers show and edit. For an Off pattern the
    // steppers start from a neutral 1 x 45 ms base: touching any
    // stepper turns the cue on with the shown values.
    val customBase = if (pattern.isOff) HapticPattern(1, 45, 60) else pattern

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(SettingsBackground)
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 20.dp, vertical = 24.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(
            text = cue.title,
            style = MaterialTheme.typography.titleLarge,
            color = Color.White,
            textAlign = TextAlign.Center,
            modifier = Modifier.padding(bottom = 4.dp),
        )
        Text(
            text = "Now: ${pattern.selectionName()} · ${pattern.describe()}",
            style = MaterialTheme.typography.bodySmall,
            color = SelectedBlue,
            textAlign = TextAlign.Center,
            modifier = Modifier.padding(bottom = 8.dp),
        )

        // Presets: tapping one selects it, saves it, and plays it.
        for (preset in HapticPreset.ALL) {
            val selected = pattern == preset.pattern
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable(enabled = interactive) { apply(preset.pattern, playPreview = true) }
                    .padding(vertical = 8.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(
                    text = preset.name,
                    style = MaterialTheme.typography.titleMedium,
                    color = Color.White,
                )
                Text(
                    text = if (selected) "●" else preset.pattern.describe(),
                    style = MaterialTheme.typography.bodySmall,
                    color = if (selected) SelectedBlue else Color.Gray,
                )
            }
        }

        Text(
            text = "Custom",
            style = MaterialTheme.typography.titleMedium,
            color = Color.White,
            modifier = Modifier.padding(top = 12.dp, bottom = 4.dp),
        )
        StepperRow(
            label = "Pulses",
            value = "${customBase.pulses}",
            canDecrement = customBase.pulses > 1,
            canIncrement = customBase.pulses < HapticPattern.MAX_PULSES,
            interactive = interactive,
            onStep = { dir ->
                apply(customBase.copy(pulses = customBase.pulses + dir).clamped(), playPreview = false)
            },
        )
        StepperRow(
            label = "Length",
            value = "${customBase.lengthMs} ms",
            canDecrement = customBase.lengthMs > HapticPattern.LENGTH_MIN_MS,
            canIncrement = customBase.lengthMs < HapticPattern.LENGTH_MAX_MS,
            interactive = interactive,
            onStep = { dir ->
                apply(
                    customBase.copy(lengthMs = customBase.lengthMs + dir * HapticPattern.LENGTH_STEP_MS)
                        .clamped(),
                    playPreview = false,
                )
            },
        )
        StepperRow(
            label = "Gap",
            value = if (customBase.pulses <= 1) "-" else "${customBase.gapMs} ms",
            canDecrement = customBase.pulses > 1 && customBase.gapMs > HapticPattern.GAP_MIN_MS,
            canIncrement = customBase.pulses > 1 && customBase.gapMs < HapticPattern.GAP_MAX_MS,
            interactive = interactive,
            onStep = { dir ->
                apply(
                    customBase.copy(gapMs = customBase.gapMs + dir * HapticPattern.GAP_STEP_MS)
                        .clamped(),
                    playPreview = false,
                )
            },
        )
        // Adjusting a stepper saves the custom values at once but does
        // not vibrate on every step; Preview plays exactly what is set.
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .clickable(enabled = interactive) { Haptics.preview(context, pattern) }
                .padding(vertical = 10.dp),
            contentAlignment = Alignment.Center,
        ) {
            Text(text = "Preview", style = MaterialTheme.typography.titleMedium, color = SelectedBlue)
        }
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .clickable(enabled = interactive, onClick = onBack)
                .padding(vertical = 10.dp),
            contentAlignment = Alignment.Center,
        ) {
            Text(text = "Back", style = MaterialTheme.typography.titleMedium, color = Color.White)
        }
    }
}

@Composable
private fun StepperRow(
    label: String,
    value: String,
    canDecrement: Boolean,
    canIncrement: Boolean,
    interactive: Boolean,
    onStep: (Int) -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 6.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(text = label, style = MaterialTheme.typography.bodyMedium, color = Color.White)
        Row(verticalAlignment = Alignment.CenterVertically) {
            StepperButton(text = "−", enabled = interactive && canDecrement) { onStep(-1) }
            Text(
                text = value,
                style = MaterialTheme.typography.bodyMedium,
                color = Color.White,
                textAlign = TextAlign.Center,
                modifier = Modifier.padding(horizontal = 6.dp),
            )
            StepperButton(text = "+", enabled = interactive && canIncrement) { onStep(1) }
        }
    }
}

@Composable
private fun StepperButton(text: String, enabled: Boolean, onClick: () -> Unit) {
    Box(
        modifier = Modifier
            .clickable(enabled = enabled, onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 6.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = text,
            style = MaterialTheme.typography.titleLarge,
            color = if (enabled) SelectedBlue else Color.DarkGray,
        )
    }
}
