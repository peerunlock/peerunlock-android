package org.peerunlock.android

import androidx.activity.compose.LocalActivity
import androidx.activity.compose.BackHandler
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
import androidx.compose.material3.pulltorefresh.PullToRefreshDefaults
import androidx.compose.material3.pulltorefresh.pullToRefresh
import androidx.compose.material3.pulltorefresh.rememberPullToRefreshState
import androidx.compose.ui.Alignment
import kotlinx.coroutines.launch
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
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
                value = System.currentTimeMillis()
                delay(1000)
            }
        }
    }
    var revealed by remember { mutableStateOf<LayoutCoordinates?>(null) }
    var revealedKey by remember { mutableStateOf<String?>(null) }
    var root by remember { mutableStateOf<LayoutCoordinates?>(null) }
    val available = model.foreground && model.dialog == null && !model.loading && !model.working && model.unlock.step == UnlockStep.Idle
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
        ServerPullRefresh(available, model::refreshAll,
            Modifier.padding(padding).consumeWindowInsets(padding).fillMaxSize()) {
            val groups = model.servers.map(model::row).groupBy { it.status.section }.toSortedMap()
            LazyColumn(Modifier.fillMaxSize(), userScrollEnabled = available,
                contentPadding = PaddingValues(bottom = 80.dp)) {
                if (endpointCleanupFailed) item {
                    Text("Network session cleanup failed. If checks or unlocking stall, force stop PeerUnlock in Android settings and reopen it. Check any uncertain unlock independently.",
                        Modifier.padding(16.dp), color = MaterialTheme.colorScheme.error)
                }
                if (model.publicId == null && !model.loading) item {
                    TextButton(onClick = { open(ListDialog.Identity) }, enabled = available, modifier = Modifier.padding(horizontal = 8.dp)) {
                        Text(if (model.identityError) "Identity inaccessible" else "Create enrollment identity")
                    }
                }
                model.storageError?.let { message ->
                    item {
                        Column(Modifier.padding(horizontal = 16.dp)) {
                            Text(message, color = MaterialTheme.colorScheme.error)
                            TextButton(onClick = { model.reload() }, enabled = available) { Text("Reload") }
                        }
                    }
                }
                if (model.servers.isEmpty() && model.storageError == null && !model.loading) item {
                    Text("Tap Add server to add your first server.", Modifier.padding(16.dp))
                }
                groups.values.forEach { rows ->
                    itemsIndexed(rows, key = { _, row -> row.server.key }) { index, row ->
                        val server = row.server
                        val top = if (index == 0) 18.dp else 0.dp
                        val bottom = if (index == rows.lastIndex) 18.dp else 0.dp
                        Surface(modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = if (index == 0) 8.dp else 0.dp),
                            shape = RoundedCornerShape(top, top, bottom, bottom),
                            color = MaterialTheme.colorScheme.surfaceContainer) {
                            Column {
                                ServerRow(row, clock, available,
                                    revealed?.isAttached == true && revealedKey == server.key,
                                    reveal = { revealed = it; revealedKey = server.key },
                                    onTap = {
                                        revealed = null
                                        model.tap(activity, server, it)
                                    },
                                    details = { open(ListDialog.Editor(server)) },
                                    remove = { open(ListDialog.Remove(server)) })
                                if (index < rows.lastIndex) HorizontalDivider(Modifier.padding(start = 66.dp))
                            }
                        }
                    }
                }
            }
        }
    }

    // During a window handoff Back still belongs to the foreground operation.
    BackHandler(enabled = model.working, onBack = model::cancelHandoff)
    if (model.entry != null) {
        UnlockDialog(model)
        return
    }
    if (model.working) {
        model.progress?.let { progress ->
            OperationProgressDialog(progress, model.cancelling) { model.cancelProgress(progress) }
        }
        return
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
}

@Composable
private fun OperationProgressDialog(progress: OperationProgress, stopping: Boolean, onAction: () -> Unit) {
    AlertDialog(
        onDismissRequest = { if (!progress.waitingForResult) onAction() },
        properties = DialogProperties(dismissOnBackPress = !progress.waitingForResult, dismissOnClickOutside = false),
        title = { Text(if (progress.waitingForResult) "Unlocking ${progress.serverName}" else progress.serverName) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(16.dp)) {
                Text(if (stopping) "Stopping the wait…" else progress.message)
                LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
            }
        },
        confirmButton = {
            TextButton(onClick = onAction, enabled = !stopping) {
                Text(if (progress.waitingForResult) "Stop waiting" else "Cancel")
            }
        },
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ServerPullRefresh(enabled: Boolean, refresh: () -> Unit, modifier: Modifier = Modifier,
                              content: @Composable () -> Unit) {
    val state = rememberPullToRefreshState()
    val scope = rememberCoroutineScope()
    val gesture = if (enabled) Modifier.pullToRefresh(isRefreshing = false, state = state, onRefresh = {
        refresh()
        // Material 3 parks a completed gesture at its threshold until explicitly hidden.
        scope.launch { state.animateToHidden() }
    }) else Modifier
    Box(modifier.then(gesture)) {
        content()
        if (enabled) PullToRefreshDefaults.Indicator(state, false, Modifier.align(Alignment.TopCenter))
    }
}
