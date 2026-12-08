package org.peerunlock.android

import android.content.ClipData
import android.content.ClipboardManager
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import java.util.UUID

@Composable
internal fun PeerUnlockApp(model: PeerModel) {
    var identityScreen by remember { mutableStateOf(false) }
    var editing by remember { mutableStateOf(false) }
    var original by remember { mutableStateOf<SavedServer?>(null) }
    LaunchedEffect(identityScreen, editing) { model.showList(!identityScreen && !editing) }
    BackHandler(identityScreen) { identityScreen = false }
    Surface(Modifier.fillMaxSize()) {
        Column(Modifier.safeDrawingPadding().padding(horizontal = 20.dp, vertical = 12.dp)) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Text(if (identityScreen) "Identity" else "PeerUnlock", style = MaterialTheme.typography.headlineMedium)
                TextButton(onClick = { identityScreen = !identityScreen }) {
                    Text(if (identityScreen) "Servers" else "Identity")
                }
            }
            if (identityScreen) {
                IdentityScreen(model)
            } else {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(enabled = !model.loading && model.storageError == null, onClick = {
                        original = null
                        editing = true
                    }) { Text("Add server") }
                    OutlinedButton(enabled = !model.loading, onClick = { model.refresh() }) { Text("Refresh") }
                }
                if (model.publicId == null && !model.loading) {
                    TextButton(onClick = { identityScreen = true }) {
                        Text(if (model.identityError) "Identity inaccessible" else "Create enrollment identity")
                    }
                }
                model.storageError?.let {
                    Text(it, color = MaterialTheme.colorScheme.error)
                    TextButton(onClick = { model.reload() }) { Text("Reload") }
                }
                Spacer(Modifier.height(16.dp))
                if (model.servers.isEmpty() && model.storageError == null && !model.loading) {
                    Text("Add a server with its independently verified public ID.")
                }
                LazyColumn(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    items(model.servers, key = { it.key }) { server ->
                        OutlinedCard(Modifier.fillMaxWidth()) {
                            Column(Modifier.padding(16.dp)) {
                                Text(server.name, style = MaterialTheme.typography.titleLarge)
                                Text(server.pin.take(10) + "…" + server.pin.takeLast(10),
                                    style = MaterialTheme.typography.labelMedium, fontFamily = FontFamily.Monospace)
                                Text(model.status(server), style = MaterialTheme.typography.bodyMedium)
                                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    TextButton(enabled = model.publicId != null && !model.loading,
                                        onClick = { model.begin(server) }) { Text("Unlock") }
                                    TextButton(enabled = !model.loading && model.storageError == null,
                                        onClick = { original = server; editing = true }) { Text("Edit") }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
    if (editing) ServerEditor(original, { editing = false }, { next, confirmed ->
        model.save(original, next, confirmed)
        editing = false
    }, {
        original?.let(model::remove)
        editing = false
    })

    when (val step = model.unlock.step) {
        UnlockStep.Idle -> Unit
        is UnlockStep.Checking -> AlertDialog(onDismissRequest = model::dismiss,
            title = { Text(step.server.name) }, text = { Text("Checking current unlock request…") },
            confirmButton = { TextButton(onClick = model::dismiss) { Text("Cancel") } })
        is UnlockStep.Prompt -> PassphraseDialog(step, model::submit, model::dismiss)
        is UnlockStep.Sending -> AlertDialog(onDismissRequest = {},
            title = { Text(step.prompt.check.server.name) },
            text = { Text(if (model.cancelling) "Waiting for the cancellation result…" else "Awaiting unlock result…") },
            confirmButton = { TextButton(enabled = !model.cancelling, onClick = model::cancelSubmission) {
                Text("Stop waiting")
            } })
        is UnlockStep.Result -> AlertDialog(onDismissRequest = model::dismiss, title = { Text(step.name) },
            text = { Text(step.message) }, confirmButton = {
                TextButton(onClick = model::dismiss) { Text("Close") }
            })
    }
}

@Composable
private fun IdentityScreen(model: PeerModel) {
    val context = LocalContext.current
    Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        val id = model.publicId
        when {
            model.loading -> Text("Loading…")
            model.identityError -> {
                Text("The installation identity is incomplete or inaccessible. Restore access to this app’s Keystore and files, or revoke the old ID before a deliberate reinstall.")
                OutlinedButton(onClick = { model.reload() }) { Text("Retry loading") }
            }
            id == null -> {
                Text("Create this installation’s identity, then enroll its public ID on your server.")
                Button(onClick = { model.reload(create = true) }) { Text("Create identity") }
            }
            else -> {
                Text("Enrollment public ID", style = MaterialTheme.typography.titleMedium)
                Text(id, fontFamily = FontFamily.Monospace)
                var copied by remember(id) { mutableStateOf(false) }
                Button(onClick = {
                    context.getSystemService(ClipboardManager::class.java)
                        .setPrimaryClip(ClipData.newPlainText("PeerUnlock public ID", id))
                    copied = true
                }) { Text(if (copied) "Copied public ID" else "Copy public ID") }
            }
        }
    }
}

@Composable
private fun ServerEditor(original: SavedServer?, dismiss: () -> Unit,
                         save: (SavedServer, Boolean) -> Unit, remove: () -> Unit) {
    val key = remember { original?.key ?: UUID.randomUUID().toString() }
    var name by remember { mutableStateOf(original?.name.orEmpty()) }
    var pin by remember { mutableStateOf(original?.pin.orEmpty()) }
    var direct by remember { mutableStateOf(original?.direct.orEmpty()) }
    var error by remember { mutableStateOf<String?>(null) }
    var confirm by remember { mutableStateOf<SavedServer?>(null) }
    var deleting by remember { mutableStateOf(false) }
    val change = confirm
    when {
        change != null && original != null -> AlertDialog(onDismissRequest = { confirm = null },
            title = { Text("Replace server identity?") }, text = {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    Text("Current public ID"); Text(original.pin, fontFamily = FontFamily.Monospace)
                    Text("New public ID"); Text(change.pin, fontFamily = FontFamily.Monospace)
                    Text("Verify the new ID independently before accepting it.")
                }
            }, confirmButton = { TextButton(onClick = { save(change, true) }) { Text("Replace ID") } },
            dismissButton = { TextButton(onClick = { confirm = null }) { Text("Back") } })
        deleting -> AlertDialog(onDismissRequest = { deleting = false }, title = { Text("Remove ${original?.name}?") },
            text = { Text("This removes the saved server and its pin from this device.") },
            confirmButton = { TextButton(onClick = remove) { Text("Remove") } },
            dismissButton = { TextButton(onClick = { deleting = false }) { Text("Back") } })
        else -> AlertDialog(onDismissRequest = dismiss, title = { Text(if (original == null) "Add server" else "Edit server") },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(name, { name = it }, singleLine = true, label = { Text("Friendly name") })
                    OutlinedTextField(pin, { pin = it }, label = { Text("Verified public ID") },
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Ascii))
                    OutlinedTextField(direct, { direct = it }, singleLine = true,
                        label = { Text("Direct IP and port (optional)") })
                    Text("Leave the address empty to use discovery and relays.")
                    if (original != null) TextButton(onClick = { deleting = true }) { Text("Remove server") }
                    error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                }
            }, confirmButton = { Button(onClick = {
                val next = SavedServer(key, name.trim(), pin.trim(), direct.trim().ifEmpty { null })
                try {
                    next.validate()
                    if (original != null && original.pin != next.pin) confirm = next else save(next, false)
                } catch (e: IllegalArgumentException) { error = e.message }
            }) { Text("Save") } }, dismissButton = { TextButton(onClick = dismiss) { Text("Cancel") } })
    }
}
