package org.peerunlock.android

import androidx.activity.compose.LocalActivity
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material3.*
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.delay

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun PeerUnlockApp(model: PeerModel) {
    val close = { model.showDialog(null) }
    val activity = LocalActivity.current as MainActivity
    val lifecycle = activity.lifecycle
    val clock = produceState(System.currentTimeMillis(), lifecycle) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            while (true) {
                model.expireOutcomes()
                value = System.currentTimeMillis()
                delay(1000)
            }
        }
    }
    var revealed by remember { mutableStateOf<LayoutCoordinates?>(null) }
    var revealedKey by remember { mutableStateOf<String?>(null) }
    var root by remember { mutableStateOf<LayoutCoordinates?>(null) }
    val available = !model.loading && !model.working && model.unlock.step == UnlockStep.Idle
    fun open(dialog: ListDialog) {
        revealed = null
        model.showDialog(dialog)
    }
    Scaffold(modifier = Modifier.onGloballyPositioned { root = it }.pointerInput(Unit) {
        awaitEachGesture {
            val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
            val row = revealed
            val point = root?.localToRoot(down.position)
            if (row != null && (!row.isAttached || point == null || !row.boundsInRoot().contains(point))) revealed = null
        }
    },
        topBar = {
            TopAppBar(title = { Text("PeerUnlock") }, actions = {
                FilledTonalButton(onClick = { open(ListDialog.Identity) }, enabled = available, modifier = Modifier.padding(end = 12.dp)) { Text("Identity") }
            })
        },
        floatingActionButton = {
            if (available && model.storageError == null) {
                ExtendedFloatingActionButton(onClick = { open(ListDialog.Editor(null)) },
                    icon = { Icon(Icons.Outlined.Add, null) }, text = { Text("Add server") })
            }
        },
    ) { padding ->
        PullToRefreshBox(isRefreshing = model.pullRefreshing, onRefresh = { model.refreshAll(pulled = true) },
            modifier = Modifier.padding(padding).consumeWindowInsets(padding).fillMaxSize()) {
            val groups = groupServers(model.servers, model::status, model::awaiting)
            LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(bottom = 80.dp)) {
                if (model.publicId == null && !model.loading) item {
                    TextButton(onClick = { open(ListDialog.Identity) }, modifier = Modifier.padding(horizontal = 8.dp)) {
                        Text(if (model.identityError) "Identity inaccessible" else "Create enrollment identity")
                    }
                }
                if (model.working && model.entry == null) model.activityLabel?.let { label ->
                    item {
                        Row(Modifier.padding(horizontal = 16.dp), verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                            Text(label, Modifier.weight(1f))
                            TextButton(onClick = model::dismiss) { Text("Cancel") }
                        }
                    }
                }
                model.storageError?.let { message ->
                    item {
                        Column(Modifier.padding(horizontal = 16.dp)) {
                            Text(message, color = MaterialTheme.colorScheme.error)
                            TextButton(onClick = { model.reload() }) { Text("Reload") }
                        }
                    }
                }
                if (model.servers.isEmpty() && model.storageError == null && !model.loading) item {
                    Text("Tap Add server to add your first server.", Modifier.padding(16.dp))
                }
                groups.values.forEach { servers ->
                    itemsIndexed(servers, key = { _, server -> server.key }) { index, server ->
                        val top = if (index == 0) 18.dp else 0.dp
                        val bottom = if (index == servers.lastIndex) 18.dp else 0.dp
                        val awaiting = model.awaiting(server)
                        val status = model.status(server)
                        Surface(modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = if (index == 0) 8.dp else 0.dp),
                            shape = RoundedCornerShape(top, top, bottom, bottom),
                            color = MaterialTheme.colorScheme.surfaceContainer) {
                            Column {
                                ServerRow(server, status, model.rowTime(server, status), clock, model.checking(server), available,
                                    refreshOnly = model.working && status == ServerStatus.Unlocked,
                                    awaiting,
                                    revealed?.isAttached == true && revealedKey == server.key,
                                    reveal = { revealed = it; revealedKey = server.key },
                                    onTap = {
                                        revealed = null
                                        if (model.publicId == null) open(ListDialog.Identity)
                                        else model.tap(activity, server, awaiting)
                                    },
                                    details = { open(ListDialog.Editor(server)) },
                                    remove = { open(ListDialog.Remove(server)) },
                                    cancelling = model.cancelling, stopWaiting = model::cancelSubmission)
                                if (index < servers.lastIndex) HorizontalDivider(Modifier.padding(start = 66.dp))
                            }
                        }
                    }
                }
            }
        }
    }

    when (val dialog = model.dialog) {
        null -> Unit
        ListDialog.Identity -> IdentityDialog(model, close)
        is ListDialog.Editor -> key(dialog) {
            ServerEditor(dialog.original, dialog.original?.let(model::diagnostics), close,
                biometricSection = { server, editable ->
                    BiometricSettings(model.credentialStates, server.key, editable, biometricAvailable(activity),
                        save = { model.manage(activity, server, false) },
                        disable = { model.manage(activity, server, true) })
                }) { server, confirmed ->
                model.save(dialog.original, server, confirmed)
            }
        }
        is ListDialog.Notice -> AlertDialog(onDismissRequest = close,
            title = { Text(dialog.title) }, text = { Text(dialog.message) },
            confirmButton = { TextButton(onClick = close) { Text("Close") } })
        is ListDialog.Remove -> AlertDialog(onDismissRequest = close,
            title = { Text("Remove server?") },
            text = { Text("Remove ${dialog.server.name} and its saved public ID from this device?",
                Modifier.verticalScroll(rememberScrollState())) },
            confirmButton = { TextButton(onClick = { model.remove(dialog.server) }) { Text("Remove") } },
            dismissButton = { TextButton(onClick = close) { Text("Cancel") } })
    }
    UnlockDialog(model)
}
