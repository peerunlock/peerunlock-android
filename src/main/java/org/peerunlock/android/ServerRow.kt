package org.peerunlock.android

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
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

internal fun swipeRevealPixels(offset: Float, travel: Float): Int =
    (-offset).coerceIn(0f, travel).roundToInt()

@Composable
internal fun ServerRow(server: SavedServer, status: ServerStatus, timestamp: RowTime?, clock: State<Long>,
                       checking: Boolean, enabled: Boolean, refreshOnly: Boolean,
                       canUnlock: Boolean, revealed: Boolean, reveal: (LayoutCoordinates?) -> Unit,
                       onTap: () -> Unit, details: () -> Unit, remove: () -> Unit,
                       cancelling: Boolean, stopWaiting: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    val scope = rememberCoroutineScope()
    var coordinates by remember { mutableStateOf<LayoutCoordinates?>(null) }
    val interactions = remember { MutableInteractionSource() }
    val onReveal by rememberUpdatedState(reveal)
    val sending = status == ServerStatus.Unlocking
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
        Row(Modifier.fillMaxWidth().padding(end = exposed).background(colors.surfaceContainer)
            .anchoredDraggable(drag, Orientation.Horizontal, enabled = enabled, interactionSource = interactions)
            .then(if (enabled) Modifier.combinedClickable(onClickLabel = when {
                actionsVisible -> "Hide actions"
                canUnlock && status != ServerStatus.Unlocked -> "Unlock"
                else -> "Check status"
            }, onLongClickLabel = "Show server actions", onLongClick = {
                reveal(coordinates)
                scope.launch { drag.animateTo(true) }
            }, onClick = { if (actionsVisible) reveal(null) else onTap() }) else if (refreshOnly) {
                Modifier.clickable(onClickLabel = "Check status", onClick = onTap)
            } else Modifier)
            .semantics {
                if (enabled) customActions = listOf(
                    CustomAccessibilityAction("Details") { details(); true },
                    CustomAccessibilityAction("Remove") { remove(); true })
            }
            .heightIn(min = 80.dp).padding(horizontal = 12.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            val dark = isSystemInDarkTheme()
            val (background, foreground) = when (status) {
                ServerStatus.Awaiting -> if (dark) Color(0xff533d08) to Color(0xffffdf99)
                    else Color(0xffffe9b6) to Color(0xff604500)
                ServerStatus.Unlocked -> if (dark) Color(0xff214d37) to Color(0xffa4edbf)
                    else Color(0xffc8f1d5) to Color(0xff205536)
                ServerStatus.NoRequest, ServerStatus.NotAwaiting -> if (dark) Color(0xff293b49) to Color(0xffabc9df)
                    else Color(0xffe3edf4) to Color(0xff45657e)
                ServerStatus.StillLocked, ServerStatus.Unconfirmed, ServerStatus.BackendUnavailable,
                ServerStatus.UnlockUnavailable, ServerStatus.NotSubmitted, is ServerStatus.Error -> colors.errorContainer to colors.onErrorContainer
                else -> colors.surfaceContainerHighest to colors.onSurfaceVariant
            }
            Surface(shape = MaterialTheme.shapes.medium, color = background, contentColor = foreground) {
                Box(Modifier.size(44.dp), contentAlignment = Alignment.Center) {
                    if (sending || checking) CircularProgressIndicator(Modifier.size(24.dp)
                        .semantics { stateDescription = if (sending) "Unlocking" else "Checking status" },
                        color = foreground, strokeWidth = 2.dp)
                    else if (status is ServerStatus.UnreachableRow)
                        Icon(painterResource(R.drawable.ic_server_disconnected), null, modifier = Modifier.size(26.dp))
                    else Icon(when (status) {
                        ServerStatus.Awaiting, ServerStatus.StillLocked -> Icons.Outlined.Lock
                        ServerStatus.Unlocked -> Icons.Outlined.CheckCircle
                        ServerStatus.NoRequest, ServerStatus.NotAwaiting -> Icons.Outlined.Info
                        ServerStatus.Unchecked, ServerStatus.Checking -> Icons.Outlined.Info
                        else -> Icons.Outlined.Warning
                    }, null, modifier = Modifier.size(26.dp))
                }
            }
            Column(Modifier.weight(1f)) {
                Text(server.name, style = MaterialTheme.typography.titleLarge, maxLines = 2, overflow = TextOverflow.Ellipsis)
                StatusLine(if (sending && cancelling) "Stopping…" else status.label,
                    timestamp.takeUnless { actionsVisible }, clock)
            }
            if (sending) TextButton(onClick = stopWaiting, enabled = !cancelling) { Text("Stop waiting") }
            else if (canUnlock && status != ServerStatus.Unlocked && !actionsVisible) Icon(Icons.AutoMirrored.Outlined.KeyboardArrowRight, "Tap to unlock",
                tint = colors.primary)
        }
    }
}

@Composable
private fun StatusLine(label: String, timestamp: RowTime?, clock: State<Long>) {
    val color = MaterialTheme.colorScheme.onSurfaceVariant
    Layout(modifier = Modifier.fillMaxWidth(), content = {
        Text(label, style = MaterialTheme.typography.bodyMedium, color = color)
        if (timestamp != null) {
            val relative = relativeTime(timestamp.millis, clock.value)
            Text(relative, Modifier.clearAndSetSemantics { contentDescription = "${timestamp.meaning}, $relative" },
                style = MaterialTheme.typography.labelSmall, color = color, softWrap = false)
        }
    }) { children, constraints ->
        val loose = constraints.copy(minWidth = 0)
        val status = children.first().measure(loose)
        val space = constraints.maxWidth - status.width - 8.dp.roundToPx()
        val time = children.getOrNull(1)?.takeIf { it.maxIntrinsicWidth(constraints.maxHeight) <= space }
            ?.measure(loose)
        val height = maxOf(status.height, time?.height ?: 0)
        layout(constraints.maxWidth, height) {
            status.placeRelative(0, (height - status.height) / 2)
            time?.placeRelative(constraints.maxWidth - time.width, (height - time.height) / 2)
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
