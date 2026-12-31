@file:OptIn(ExperimentalMaterial3ExpressiveApi::class)

package io.github.cfraz89.slipstream

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import io.github.cfraz89.slipstream.aa.AndroidAuto
import io.github.cfraz89.slipstream.aa.AssistantMicService
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import android.graphics.Bitmap
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.LoadingIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.dp
import io.github.cfraz89.slipstream.aa.AaControls
import io.github.cfraz89.slipstream.aa.AaPicture
import io.github.cfraz89.slipstream.aa.AaResolution
import io.github.cfraz89.slipstream.ui.R as UiR
import androidx.compose.ui.text.style.TextAlign
import kotlin.coroutines.resume
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.withContext

/** Percent. */
private const val MIN = 25
private const val MAX = 300
private const val STEP = 25
private const val SETTLE_MS = SCALE_SETTLE_MS
private const val LIVE_SETTLE_MS = 1_500L
private const val LIVE_INTERVAL_MS = 1_500L
private const val LIVE_TIMEOUT_MS = 2_000L
private const val LIVE_STILL_SCALE = 0.5f
private val PREVIEW_MAX_HEIGHT = 360.dp

/** In a [SegmentedList]: [device]'s scale, previewed at its screen size, and its video insets. */
@Composable
fun DeviceDisplaySettings(context: Context, device: KnownDevice) {
    val address = device.address
    val profileId = (Profiles.profileOf(context, address) ?: Profiles.default(context)).id
    val profile = remember(profileId) { ProfileContext(context, profileId) }
    val live = PhoneRemoteActivity.connected && address.equals(Profiles.activeDeviceAddress(), ignoreCase = true)
    var screen by remember(address) { mutableStateOf(device.screen?.takeIf { (w, h) -> w > 0 && h > 0 }) }
    DisposableEffect(context, address) {
        val stop = Devices.observeScreen(context, address) { screen = it }
        onDispose { stop() }
    }
    var scale by remember(address) { mutableIntStateOf(ScreenStream.scale(context, address)) }
    var saved by remember(address) { mutableIntStateOf(scale) }

    LaunchedEffect(scale) {
        if (scale == saved) return@LaunchedEffect
        // Applied live, each step reconnects Android Auto or reflows every app on the display.
        val active = address.equals(Profiles.activeDeviceAddress(), ignoreCase = true)
        delay(if (active) LIVE_SETTLE_MS else SETTLE_MS)
        DevicePrefs.put(context, address, ScreenStream.KEY_SCALE, scale.toString())
        DevicePrefs.put(context, address, ScreenStream.KEY_DENSITY, null)
        DisplayStills.forget(context, profileId)
        saved = scale
        // Not [live]: applying a step restarts the stream, which drops it a moment.
        if (address.equals(Profiles.activeDeviceAddress(), ignoreCase = true)) Session.current?.layoutChanged()
    }

    ScalePreview(context, profile, profileId, device.copy(screen = screen), scale, live)
    ListItem(
        leadingContent = { GlyphBadge(UiR.drawable.ic_sl_text_size) },
        supportingContent = { ScaleField(scale, MIN..MAX, STEP) { scale = it } },
        shapes = ListItemDefaults.segmentShapes(),
        colors = ListItemDefaults.segmentColors(),
    ) { Text("Scale") }

    var resolution by remember(address) { mutableStateOf(DevicePrefs.aaResolution(context, address)) }
    val picture = screen?.let { (w, h) -> AaPicture.of(w, h, resolution) }
    ResolutionRow(resolution, picture) { choice ->
        if (choice != resolution) {
            resolution = choice
            DevicePrefs.setAaResolution(context, address, choice)
            Session.current?.aaSettingsChanged(address)
        }
    }

    var controls by remember(address) { mutableStateOf(DevicePrefs.aaControls(context, address)) }
    ControlsRow(controls) { choice ->
        if (controls != choice) {
            controls = choice
            DevicePrefs.setAaControls(context, address, choice)
            Session.current?.aaSettingsChanged(address)
        }
    }

    PadSensitivityRow(context, address)
    if (!SlipstreamMode.isOn(profile)) VoiceMicRow(context, address)
    val density = ScreenStream.density(context, address, scale)
    val noKeyboard = !SlipstreamMode.isOn(profile) && picture?.hasKeyboard(density) == false
    if (noKeyboard) {
        ListItem(
            leadingContent = {
                Icon(painterResource(UiR.drawable.ic_sl_warning), "Warning", tint = MaterialTheme.colorScheme.tertiary)
            },
            shapes = ListItemDefaults.segmentShapes(),
            colors = ListItemDefaults.segmentColors(),
        ) { Text("Android Auto will not display keyboard at this scale") }
    }

    VideoInsetsRow(address) {}
}

@Composable
private fun VoiceMicRow(context: Context, address: String) {
    val enabled = AssistantMicService.enabled && address.equals(Profiles.activeDeviceAddress(), ignoreCase = true)
    val intent = Intent(context, AssistantMicService::class.java).putExtra("device", address)
    fun notifyUser(message: String) = Toast.makeText(context, message, Toast.LENGTH_LONG).show()
    fun enable() {
        runCatching { context.startService(intent) }
            .onFailure { notifyUser("Could not enable voice input. Reopen settings while connected.") }
    }
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) enable() else notifyUser("Microphone access declined. Voice input remains off.")
    }
    ListItem(
        onClick = {
            when {
                enabled -> context.stopService(intent)
                !AndroidAuto.streaming || !address.equals(Profiles.activeDeviceAddress(), ignoreCase = true) ->
                    notifyUser("Connect this device to Android Auto first")
                context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED -> enable()
                else -> permission.launch(Manifest.permission.RECORD_AUDIO)
            }
        },
        leadingContent = { GlyphBadge(R.drawable.ic_sl_dial) },
        supportingContent = { Text("This connection only. After Voice, share up to 20 seconds with Android Auto per press.") },
        trailingContent = { Text(if (enabled) "On" else "Off") },
        shapes = ListItemDefaults.segmentShapes(),
        colors = ListItemDefaults.segmentColors(),
    ) { Text("Phone mic for Android Auto") }
}

@Composable
private fun PadSensitivityRow(context: Context, address: String) {
    val title = "Touchpad sensitivity"
    var selected by remember(address) { mutableStateOf(DevicePrefs.sensitivity(context, address)) }
    var choosing by remember { mutableStateOf(false) }
    ListItem(
        onClick = { choosing = true },
        leadingContent = { GlyphBadge(R.drawable.ic_sl_dial) },
        supportingContent = { Text("One step per swipe. Higher sensitivity needs less movement.") },
        trailingContent = { Text(selected.label, style = MaterialTheme.typography.bodyMedium) },
        shapes = ListItemDefaults.segmentShapes(),
        colors = ListItemDefaults.segmentColors(),
    ) { Text(title) }
    if (choosing) {
        val choices = PadSensitivity.entries
        ChoiceDialog(title, choices.map { it.label }, choices.indexOf(selected), { choosing = false }) {
            choosing = false
            selected = choices[it]
            DevicePrefs.setSensitivity(context, address, selected)
        }
    }
}

@Composable
private fun ControlsRow(selected: AaControls, onSelect: (AaControls) -> Unit) {
    val title = "Android Auto controls"
    var choosing by remember { mutableStateOf(false) }
    ListItem(
        onClick = { choosing = true },
        leadingContent = { GlyphBadge(R.drawable.ic_sl_dial) },
        supportingContent = { Text(selected.detail + " Reconnects Android Auto when the input mode changes.") },
        trailingContent = { Text(selected.label, style = MaterialTheme.typography.bodyMedium) },
        shapes = ListItemDefaults.segmentShapes(),
        colors = ListItemDefaults.segmentColors(),
    ) { Text(title) }
    if (choosing) {
        val choices = AaControls.entries
        ChoiceDialog(title, choices.map { it.label + " · " + it.detail }, choices.indexOf(selected), { choosing = false }) {
            choosing = false
            onSelect(choices[it])
        }
    }
}

@Composable
private fun ResolutionRow(selected: AaResolution, picture: AaPicture?, onSelect: (AaResolution) -> Unit) {
    var choosing by remember { mutableStateOf(false) }
    val title = "Android Auto resolution"
    ListItem(
        onClick = { choosing = true },
        leadingContent = { GlyphBadge(UiR.drawable.ic_sl_screen) },
        supportingContent = {
            Text(
                if (picture == null) "Visible size available after the first connection"
                else "${picture.frameWidth} × ${picture.frameHeight} frame · ${picture.width} × ${picture.height} visible",
            )
        },
        trailingContent = { Text(selected.label, style = MaterialTheme.typography.bodyMedium) },
        shapes = ListItemDefaults.segmentShapes(),
        colors = ListItemDefaults.segmentColors(),
    ) { Text(title) }
    if (choosing) {
        val choices = AaResolution.entries
        ChoiceDialog(title, choices.map { it.label }, choices.indexOf(selected), { choosing = false }) {
            choosing = false
            onSelect(choices[it])
        }
    }
}

/** Taken at [scale] off the device; from its stream while it's [live]. */
@Composable
private fun ScalePreview(context: Context, profile: Context, profileId: String, device: KnownDevice, scale: Int, live: Boolean) {
    val slipstream = SlipstreamMode.isOn(profile)
    val panel = device.screen
    val note = when {
        live -> null
        !slipstream -> "Android Auto applies it from the next connection"
        panel == null -> "Previews once ${device.title} has connected"
        PhoneRemoteActivity.connected -> "Previews once the session ends"
        else -> null
    }
    var still by remember { mutableStateOf<Bitmap?>(null) }
    var taking by remember { mutableStateOf(false) }
    if (live) {
        LaunchedEffect(Unit) {
            while (true) {
                streamStill()?.let { still = it }
                delay(LIVE_INTERVAL_MS)
            }
        }
    } else if (panel != null && note == null) {
        LaunchedEffect(scale, panel) {
            delay(SETTLE_MS)
            taking = true
            withContext(DisplayStills.dispatcher) { DisplayStills.atScale(profile, profileId, panel, scale) }?.let { still = it }
            taking = false
        }
    }
    val shape = still?.takeIf { live }?.let { it.width to it.height } ?: panel
    if (shape != null && (live || note == null)) {
        Box(Modifier.segment().padding(16.dp), contentAlignment = Alignment.Center) {
            Box(
                Modifier
                    .heightIn(max = PREVIEW_MAX_HEIGHT)
                    .aspectRatio(shape.first / shape.second.toFloat(), matchHeightConstraintsFirst = shape.second > shape.first)
                    .clip(RoundedCornerShape(12.dp))
                    .background(Color.Black),
                contentAlignment = Alignment.Center,
            ) {
                still?.let { Image(it.asImageBitmap(), null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop) }
                if (taking) LoadingIndicator(color = MaterialTheme.colorScheme.primary)
            }
        }
    }
    note?.let {
        Text(
            it,
            Modifier.segment().padding(16.dp),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
        )
    }
}

/** The device's screen as streamed; null if the stream doesn't answer. */
private suspend fun streamStill(): Bitmap? = withTimeoutOrNull(LIVE_TIMEOUT_MS) {
    suspendCancellableCoroutine { done ->
        val stream = ScreenStream.current
        if (stream == null) done.resume(null) else stream.captureScreen(LIVE_STILL_SCALE) { if (done.isActive) done.resume(it) }
    }
}
