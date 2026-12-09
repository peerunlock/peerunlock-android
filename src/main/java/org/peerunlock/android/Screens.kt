package org.peerunlock.android

import android.content.ClipData
import android.content.ClipboardManager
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
    var identityOpen by remember { mutableStateOf(false) }
    var editing by remember { mutableStateOf(false) }
    var original by remember { mutableStateOf<SavedServer?>(null) }
    LaunchedEffect(identityOpen, editing) { model.showList(!identityOpen && !editing) }
    Surface(Modifier.fillMaxSize()) {
        Column(Modifier.safeDrawingPadding().padding(horizontal = 20.dp, vertical = 12.dp)) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Text("PeerUnlock", style = MaterialTheme.typography.headlineMedium)
                TextButton(onClick = { identityOpen = true }) {
                    Text("Identity")
                }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(enabled = !model.loading && model.storageError == null, onClick = {
                    original = null
                    editing = true
                }) { Text("Add server") }
                OutlinedButton(enabled = !model.loading, onClick = { model.refresh() }) { Text("Refresh all") }
            }
            if (model.publicId == null && !model.loading) {
                TextButton(onClick = { identityOpen = true }) {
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
                            Text(model.status(server), style = MaterialTheme.typography.bodyMedium)
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                TextButton(enabled = model.publicId != null && !model.loading,
                                    onClick = { model.refresh(server) }) { Text("Refresh") }
                                TextButton(enabled = model.publicId != null && !model.loading,
                                    onClick = { model.begin(server) }) { Text("Unlock") }
                                TextButton(enabled = !model.loading && model.storageError == null,
                                    onClick = { original = server; editing = true }) { Text("Details") }
                            }
                        }
                    }
                }
            }
        }
    }
    if (identityOpen) IdentityDialog(model) { identityOpen = false }
    if (editing) ServerEditor(original, { editing = false }, { next, confirmed ->
        model.save(original, next, confirmed)
        editing = false
    }, {
        original?.let(model::remove)
        editing = false
    })

    UnlockDialog(model)
}

@Composable
private fun IdentityDialog(model: PeerModel, close: () -> Unit) {
    val context = LocalContext.current
    val id = model.publicId
    var copied by remember(id) { mutableStateOf(false) }
    AlertDialog(onDismissRequest = close, title = { Text("Client identity") },
        text = {
            when {
                model.loading -> Text("Loading…")
                model.identityError -> Text("Identity inaccessible. Retry loading it, or revoke the old ID before reinstalling.")
                id == null -> Text("Create an identity to enroll this installation on your servers.")
                else -> Text(id, fontFamily = FontFamily.Monospace)
            }
        },
        confirmButton = { TextButton(onClick = close) { Text("Close") } },
        dismissButton = {
            if (!model.loading) {
                when {
                    model.identityError -> TextButton(onClick = { model.reload() }) { Text("Retry") }
                    id == null -> TextButton(onClick = { model.reload(create = true) }) { Text("Create identity") }
                    else -> TextButton(onClick = {
                        context.getSystemService(ClipboardManager::class.java)
                            .setPrimaryClip(ClipData.newPlainText("PeerUnlock public ID", id))
                        copied = true
                    }) { Text(if (copied) "Copied" else "Copy") }
                }
            }
        })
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
        else -> AlertDialog(onDismissRequest = dismiss, title = { Text(if (original == null) "Add server" else "Server details") },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (original != null) {
                        Text(original.pin.take(10) + "…" + original.pin.takeLast(10), fontFamily = FontFamily.Monospace)
                    }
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
