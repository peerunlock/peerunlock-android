package org.peerunlock.android

import android.os.SystemClock
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.AnchoredDraggableState
import androidx.compose.foundation.gestures.DraggableAnchors
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.anchoredDraggable
import androidx.compose.foundation.gestures.animateTo
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.DragInteraction
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material.icons.automirrored.outlined.KeyboardArrowRight
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

internal fun swipeRevealPixels(offset: Float, travel: Float): Int =
    (-offset).coerceIn(0f, travel).roundToInt()

@Composable
internal fun ServerRow(row: ServerRowState, clock: State<Long>, enabled: Boolean,
                       revealed: Boolean, reveal: (LayoutCoordinates?) -> Unit,
                       onTap: (AwaitingPresentation?) -> Unit, details: () -> Unit, remove: () -> Unit) {
    val status = row.status
    val colors = MaterialTheme.colorScheme
    val scope = rememberCoroutineScope()
    var coordinates by remember { mutableStateOf<LayoutCoordinates?>(null) }
    val interactions = remember { MutableInteractionSource() }
    val onReveal by rememberUpdatedState(reveal)
    BoxWithConstraints(Modifier.fillMaxWidth().clipToBounds().onGloballyPositioned { coordinates = it }) {
        val width = minOf(144.dp, maxWidth / 2)
        val density = LocalDensity.current
        val travel = with(density) { width.toPx() }
        val drag = remember(travel) {
            AnchoredDraggableState(false, DraggableAnchors { false at 0f; true at -travel })
        }
        LaunchedEffect(interactions) {
            interactions.interactions.collect { if (it is DragInteraction.Start) onReveal(coordinates) }
        }
        LaunchedEffect(revealed) { if (!revealed) drag.animateTo(false) }
        val exposedPixels = swipeRevealPixels(drag.requireOffset(), travel)
        val exposed = with(density) { exposedPixels.toDp() }
        val actionsVisible = exposedPixels > 0
        if (actionsVisible) {
            Row(Modifier.matchParentSize(), horizontalArrangement = Arrangement.End) {
                SwipeAction("Details", Icons.Outlined.Info, colors.secondaryContainer, colors.onSecondaryContainer,
                    Modifier.width(width / 2), enabled, details)
                SwipeAction("Remove", Icons.Outlined.Delete, colors.errorContainer, colors.onErrorContainer,
                    Modifier.width(width / 2), enabled, remove)
            }
        }
        var labelVisible by remember { mutableStateOf(false) }
        val intent = presentedAction(row.awaitingPeriod.takeIf { enabled && labelVisible })
        // A press begun as Check status cannot acquire Unlock on pointer-up.
        key(intent) {
            Row(Modifier.fillMaxWidth().padding(end = exposed).background(colors.surfaceContainer)
                .anchoredDraggable(drag, Orientation.Horizontal, enabled = enabled, interactionSource = interactions)
                .then(if (enabled) Modifier.combinedClickable(onClickLabel = when {
                    actionsVisible -> "Hide actions"
                    intent != null -> "Unlock"
                    else -> "Check status"
                }, onLongClickLabel = "Show server actions", onLongClick = {
                    reveal(coordinates)
                    scope.launch { drag.animateTo(true) }
                }, onClick = { if (actionsVisible) reveal(null) else onTap(intent) }) else Modifier)
                .semantics {
                    if (enabled) customActions = listOf(
                        CustomAccessibilityAction("Details") { details(); true },
                        CustomAccessibilityAction("Remove") { remove(); true })
                }
                .heightIn(min = 80.dp).padding(horizontal = 12.dp, vertical = 8.dp),
                verticalAlignment = Alignment.Top, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                val dark = isSystemInDarkTheme()
                val (background, foreground) = when (status) {
                    ServerStatus.Awaiting -> if (dark) Color(0xff533d08) to Color(0xffffdf99)
                        else Color(0xffffe9b6) to Color(0xff604500)
                    ServerStatus.NotAwaiting -> if (dark) Color(0xff293b49) to Color(0xffabc9df)
                        else Color(0xffe3edf4) to Color(0xff45657e)
                    ServerStatus.BackendUnavailable, is ServerStatus.Error -> colors.errorContainer to colors.onErrorContainer
                    else -> colors.surfaceContainerHighest to colors.onSurfaceVariant
                }
                Surface(modifier = Modifier.padding(top = 4.dp), shape = MaterialTheme.shapes.medium, color = background, contentColor = foreground) {
                    Box(Modifier.size(44.dp), contentAlignment = Alignment.Center) {
                        if (status is ServerStatus.UnreachableRow)
                            Icon(painterResource(R.drawable.ic_server_disconnected), null, modifier = Modifier.size(26.dp))
                        else Icon(when (status) {
                            ServerStatus.Awaiting -> Icons.Outlined.Lock
                            ServerStatus.NotAwaiting, ServerStatus.Unchecked -> Icons.Outlined.Info
                            else -> Icons.Outlined.Warning
                        }, null, modifier = Modifier.size(26.dp))
                    }
                }
                Column(Modifier.weight(1f)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(row.server.name, Modifier.weight(1f), style = MaterialTheme.typography.titleLarge,
                            maxLines = 2, overflow = TextOverflow.Ellipsis)
                        if (row.checking) CircularProgressIndicator(Modifier.padding(start = 4.dp).size(16.dp)
                            .semantics { stateDescription = "Checking status" }, strokeWidth = 2.dp)
                    }
                    FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                        Text(status.label, Modifier.padding(end = 8.dp).onGloballyPositioned { label ->
                            val bounds = label.boundsInWindow()
                            labelVisible = bounds.width > 0f && bounds.height >= label.size.height - 0.5f
                        }, style = MaterialTheme.typography.bodyMedium)
                        row.inlineCheckedAt?.let {
                            val relative = relativeTime(it, clock.value)
                            Text(relative, Modifier.clearAndSetSemantics { contentDescription = "Last status check, $relative" },
                                style = MaterialTheme.typography.labelSmall)
                        }
                    }
                    val previous = row.history?.let { "${it.result.label} · ${relativeTime(it.at, clock.value)}" } ?: "None"
                    Text("Last unlock: $previous", style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
                }
                if (enabled && intent != null && !actionsVisible) Icon(Icons.AutoMirrored.Outlined.KeyboardArrowRight, null,
                    modifier = Modifier.align(Alignment.CenterVertically), tint = colors.primary)
            }
        }
    }
}

@Composable
private fun SwipeAction(label: String, icon: ImageVector, background: Color, foreground: Color,
                        modifier: Modifier, enabled: Boolean, onClick: () -> Unit) {
    Column(modifier.fillMaxHeight().background(background).clickable(enabled = enabled, onClick = onClick),
        horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center) {
        Icon(icon, null, tint = foreground)
        Text(label, color = foreground, style = MaterialTheme.typography.labelMedium)
    }
}

@Composable
private fun presentedAction(period: Any?): AwaitingPresentation? {
    if (period == null) return null
    var action by remember(period) { mutableStateOf<AwaitingPresentation?>(null) }
    LaunchedEffect(period) {
        withFrameNanos { } // The Awaiting label must reach the visible row first.
        val presentation = AwaitingPresentation(period, SystemClock.elapsedRealtime())
        try {
            delay(AWAITING_STABILIZATION_MS)
            action = presentation
            awaitCancellation()
        } finally {
            presentation.visible = false
        }
    }
    return action
}
