@file:OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)

package io.github.shoalapps.common.player.cast

import android.content.pm.PackageManager
import android.os.Build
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
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.VolumeUp
import androidx.compose.material.icons.rounded.Cast
import androidx.compose.material.icons.rounded.CastConnected
import androidx.compose.material.icons.rounded.Tv
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.LoadingIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.shoalapps.common.ui.LocalisedIcon as Icon
import io.github.shoalapps.common.ui.LocalisedText as Text

/** Opens the list of TVs. It looks for them only while the list is open. */
@Composable
fun CastButton(modifier: Modifier = Modifier, tint: Color = Color.White, onOpen: (Boolean) -> Unit = {}) {
    var open by remember { mutableStateOf(false) }
    IconButton(onClick = { open = true; onOpen(true) }, modifier = modifier.testTag("castButton")) {
        Icon(if (Casting.on) Icons.Rounded.CastConnected else Icons.Rounded.Cast, "Play on a TV", tint = tint)
    }
    if (open) CastSheet { open = false; onOpen(false) }
}

/** Android 17 asks before an app may look around the home network, once the app says it's made for it. */
private const val LOCAL_NETWORK = "android.permission.ACCESS_LOCAL_NETWORK"

@Composable
fun CastSheet(onDismiss: () -> Unit) {
    val context = LocalContext.current
    val asks = remember { Build.VERSION.SDK_INT >= 37 && context.applicationInfo.targetSdkVersion >= 37 }
    var allowed by remember { mutableStateOf(!asks || context.checkSelfPermission(LOCAL_NETWORK) == PackageManager.PERMISSION_GRANTED) }
    val ask = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { allowed = it }
    LaunchedEffect(Unit) { if (!allowed) ask.launch(LOCAL_NETWORK) }
    DisposableEffect(allowed) {
        if (allowed) Casting.find(context)
        onDispose { Casting.stopFinding() }
    }
    ModalBottomSheet(onDismissRequest = onDismiss) {
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(bottom = 24.dp).testTag("castSheet")) {
            val tv = Casting.tv
            Text("Play on a TV", style = MaterialTheme.typography.titleLarge, modifier = Modifier.padding(horizontal = 24.dp, vertical = 8.dp))
            Casting.problem?.let { Text(it, color = MaterialTheme.colorScheme.error, modifier = Modifier.padding(horizontal = 24.dp, vertical = 8.dp)) }
            when (Casting.stage) {
                Casting.Stage.ON -> Connected(tv, onDismiss)
                Casting.Stage.CONNECTING -> Waiting("Connecting…", tv?.name)
                Casting.Stage.CODE -> Code()
                Casting.Stage.OFF -> {
                    Casting.tvs.forEach { found ->
                        ListItem(
                            headlineContent = { Text(found.name, localise = false) },
                            supportingContent = { Text(found.kind.label, localise = false) },
                            leadingContent = { Icon(Icons.Rounded.Tv, null) },
                            colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                            modifier = Modifier.clickable { Casting.connect(context, found) },
                        )
                    }
                    if (allowed) Waiting("Looking for TVs on your Wi-Fi…", null) else Column(Modifier.padding(horizontal = 24.dp, vertical = 8.dp)) {
                        Text("Finding your TV needs access to devices on your Wi-Fi.")
                        FilledTonalButton(onClick = { ask.launch(LOCAL_NETWORK) }, modifier = Modifier.padding(top = 8.dp)) { Text("Allow") }
                    }
                    Text(
                        "Works with Google Cast and AirPlay. The phone and the TV must be on the same Wi-Fi.",
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(horizontal = 24.dp, vertical = 8.dp),
                    )
                }
            }
        }
    }
}

@Composable
private fun Waiting(words: String, name: String?) = Row(
    Modifier.padding(horizontal = 24.dp, vertical = 12.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(16.dp),
) {
    LoadingIndicator(Modifier.size(32.dp))
    Column { name?.let { Text(it, localise = false, style = MaterialTheme.typography.titleMedium) }; Text(words) }
}

@Composable
private fun Code() = Column(Modifier.padding(horizontal = 24.dp, vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
    var code by remember { mutableStateOf("") }
    val go = { if (code.length >= 4) Casting.code(code) }
    Text("Type the code shown on the TV. It only asks once.")
    OutlinedTextField(
        code, { code = it.filter(Char::isDigit).take(8) }, singleLine = true, label = { Text("Code") },
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword, imeAction = ImeAction.Go), keyboardActions = KeyboardActions(onGo = { go() }),
        modifier = Modifier.fillMaxWidth().testTag("castCode"),
    )
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Button(onClick = go, enabled = code.length >= 4) { Text("Connect") }
        FilledTonalButton(onClick = Casting::leave) { Text("Cancel") }
    }
}

@Composable
private fun Connected(tv: Tv?, onDismiss: () -> Unit) = Column {
    ListItem(
        headlineContent = { Text(tv?.name.orEmpty(), localise = false) },
        supportingContent = { Text(tv?.kind?.label.orEmpty(), localise = false) },
        leadingContent = { Icon(Icons.Rounded.CastConnected, null, tint = MaterialTheme.colorScheme.primary) },
        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
    )
    Casting.volume?.let { level ->
        Row(Modifier.padding(horizontal = 24.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Icon(Icons.AutoMirrored.Rounded.VolumeUp, "Volume")
            // Sent when you let go, so the TV doesn't get every step.
            var slid by remember(level) { mutableStateOf(level) }
            Slider(slid, { slid = it }, onValueChangeFinished = { Casting.changeVolume(slid) }, modifier = Modifier.weight(1f))
        }
    }
    Button(onClick = { Casting.leave(); onDismiss() }, modifier = Modifier.padding(horizontal = 24.dp, vertical = 12.dp)) { Text("Stop playing on the TV") }
}

/** Covers the video on the phone while it's on a TV, below the controls. */
@Composable
fun OnTvCover(modifier: Modifier = Modifier) = Box(modifier.fillMaxSize().background(Color.Black).testTag("onTv"), contentAlignment = Alignment.TopCenter) {
    Column(Modifier.padding(top = 56.dp, start = 24.dp, end = 24.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Icon(Icons.Rounded.CastConnected, null, tint = Color.White.copy(alpha = .7f), modifier = Modifier.size(20.dp))
            Text(Casting.tv?.name.orEmpty(), localise = false, color = Color.White, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.titleMedium)
        }
        Casting.problem?.let { Text(it, color = Color.White, textAlign = TextAlign.Center, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.padding(top = 4.dp)) }
    }
}
