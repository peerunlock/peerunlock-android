package org.peerunlock.android

import android.content.ClipData
import android.content.ClipboardManager
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.CheckCircle
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material.icons.outlined.Lock
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.KeyboardArrowDown
import androidx.compose.material.icons.outlined.KeyboardArrowUp
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import java.util.UUID

@Composable
private fun PublicId(id: String) {
    CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), maxItemsInEachRow = 4,
            modifier = Modifier.clearAndSetSemantics { contentDescription = id }) {
            id.chunked(4).forEach { group ->
                Text(group, softWrap = false, fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodyLarge)
            }
        }
    }
}

@Composable
internal fun IdentityDialog(model: PeerModel, close: () -> Unit) {
    val context = LocalContext.current
    val id = model.publicId
    var copied by remember(id) { mutableStateOf(false) }
    AlertDialog(onDismissRequest = close, title = { Text("Client identity") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                when {
                    model.loading -> Text("Loading…")
                    model.identityError -> Text("Identity inaccessible. Retry loading it, or revoke the old ID before reinstalling.")
                    id == null -> Text("Create an identity to enroll this installation on your servers.")
                    else -> {
                        Text("Authorize this public ID on each server you want to unlock.")
                        Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) { PublicId(id) }
                    }
                }
            }
        },
        confirmButton = {
            if (!model.loading) when {
                model.identityError -> Button(onClick = { model.reload() }) { Text("Retry") }
                id == null -> Button(onClick = { model.reload(create = true) }) { Text("Create identity") }
                else -> Button(onClick = {
                    context.getSystemService(ClipboardManager::class.java)
                        .setPrimaryClip(ClipData.newPlainText("PeerUnlock public ID", id))
                    copied = true
                }) { Text(if (copied) "Copied" else "Copy public ID") }
            }
        },
        dismissButton = { TextButton(onClick = close) { Text("Close") } })
}

@Composable
internal fun ServerEditor(original: SavedServer?, diagnostics: String?, dismiss: () -> Unit,
    biometricSection: @Composable (SavedServer, Boolean) -> Unit, save: (SavedServer, Boolean) -> Unit) {
    val key = rememberSaveable { original?.key ?: UUID.randomUUID().toString() }
    var name by rememberSaveable { mutableStateOf(original?.name.orEmpty()) }
    var pin by rememberSaveable { mutableStateOf(original?.pin.orEmpty()) }
    var direct by rememberSaveable { mutableStateOf(original?.direct.orEmpty()) }
    var showDiagnostics by rememberSaveable { mutableStateOf(false) }
    var advanced by rememberSaveable { mutableStateOf(original?.direct != null) }
    var error by remember { mutableStateOf<String?>(null) }
    var confirm by remember { mutableStateOf<SavedServer?>(null) }
    val change = confirm
    val close = { if (change != null) confirm = null else dismiss() }
    AlertDialog(onDismissRequest = close,
        title = { Text(if (change != null) "Replace server identity?" else if (original == null) "Add server" else "Server details") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (change != null && original != null) {
                    Text("Current public ID")
                    PublicId(original.pin)
                    Text("New public ID")
                    PublicId(change.pin)
                    Text("Verify the new ID against the intended server. Replacing it removes any saved passphrase.")
                } else {
                    OutlinedTextField(name, { name = it }, Modifier.fillMaxWidth(), singleLine = true,
                        label = { Text("Server name") }, keyboardOptions = KeyboardOptions(imeAction = ImeAction.Next))
                    OutlinedTextField(pin, { pin = it }, Modifier.fillMaxWidth(), label = { Text("Server public ID") },
                        supportingText = { Text("Verify this public ID against the intended server.") },
                        textStyle = MaterialTheme.typography.bodyMedium.copy(fontFamily = FontFamily.Monospace),
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Ascii, autoCorrectEnabled = false,
                            imeAction = if (advanced) ImeAction.Next else ImeAction.Done))
                    TextButton(onClick = { advanced = !advanced }, modifier = Modifier.semantics {
                        stateDescription = if (advanced) "Expanded" else "Collapsed"
                    }) {
                        Text("Advanced settings")
                        Icon(if (advanced) Icons.Outlined.KeyboardArrowUp else Icons.Outlined.KeyboardArrowDown, null)
                    }
                    if (advanced) {
                        OutlinedTextField(direct, { direct = it }, Modifier.fillMaxWidth(), singleLine = true,
                            label = { Text("Direct address (optional)") },
                            supportingText = { Text("Use IP:port or [IPv6]:port for a direct-only connection. Leave blank for discovery and relays.") },
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri))
                    }
                    if (original != null) biometricSection(original,
                        name == original.name && pin == original.pin && direct == original.direct.orEmpty())
                    if (diagnostics != null) {
                        TextButton(onClick = { showDiagnostics = !showDiagnostics }, modifier = Modifier.semantics {
                            stateDescription = if (showDiagnostics) "Expanded" else "Collapsed"
                        }) {
                            Text("Diagnostics")
                            Icon(if (showDiagnostics) Icons.Outlined.KeyboardArrowUp else Icons.Outlined.KeyboardArrowDown, null)
                        }
                        if (showDiagnostics) Text(diagnostics, style = MaterialTheme.typography.bodyMedium)
                    }
                    error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                }
            }
        }, confirmButton = {
            Button(onClick = {
                if (change != null) save(change, true) else {
                    val next = SavedServer(key, name.trim(), pin.trim(), direct.trim().ifEmpty { null })
                    try {
                        next.validate()
                        if (original != null && original.pin != next.pin) confirm = next else save(next, false)
                    } catch (e: IllegalArgumentException) { error = e.message }
                }
            }) { Text(if (change == null) "Save" else "Replace ID") }
        }, dismissButton = { TextButton(onClick = close) { Text(if (change == null) "Cancel" else "Back") } })
}

@Composable
internal fun BiometricSettings(states: Map<String, Boolean>?, key: String, editable: Boolean, supported: Boolean,
                              save: () -> Unit, disable: () -> Unit) {
    val verified = states?.get(key)
    val colors = MaterialTheme.colorScheme
    Surface(modifier = Modifier.fillMaxWidth(), shape = MaterialTheme.shapes.medium, color = colors.surfaceContainerHigh) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("Biometric unlocking", style = MaterialTheme.typography.titleMedium)
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Icon(when (verified) {
                    true -> Icons.Outlined.CheckCircle
                    false -> Icons.Outlined.Info
                    null -> Icons.Outlined.Lock
                }, contentDescription = null, modifier = Modifier.size(20.dp), tint = colors.onSurfaceVariant)
                Text(when {
                    states == null -> "Biometric storage unavailable"
                    verified == null -> "Off"
                    verified -> "Verified"
                    else -> "Unverified"
                })
            }
            if (states != null && (supported || verified != null)) {
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    val padding = PaddingValues(horizontal = 12.dp)
                    if (supported) FilledTonalButton(onClick = save, enabled = editable, contentPadding = padding) {
                        Icon(if (verified == null) Icons.Outlined.Lock else Icons.Outlined.Refresh, null, Modifier.size(ButtonDefaults.IconSize))
                        Spacer(Modifier.width(ButtonDefaults.IconSpacing))
                        Text(if (verified == null) "Enable" else "Replace")
                    }
                    if (verified != null) FilledTonalButton(onClick = disable, enabled = editable, contentPadding = padding,
                        colors = ButtonDefaults.filledTonalButtonColors(containerColor = colors.errorContainer, contentColor = colors.onErrorContainer)) {
                        Icon(Icons.Outlined.Delete, null, Modifier.size(ButtonDefaults.IconSize))
                        Spacer(Modifier.width(ButtonDefaults.IconSpacing))
                        Text("Disable")
                    }
                }
            }
        }
    }
}
