package org.peerunlock.android

import android.annotation.SuppressLint
import android.content.Context
import android.util.AttributeSet
import android.view.LayoutInflater
import android.view.View
import android.widget.EditText
import androidx.activity.compose.LocalActivity
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Warning
import androidx.compose.ui.Alignment
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import androidx.core.view.SoftwareKeyboardControllerCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import java.nio.ByteBuffer
import java.nio.CharBuffer
import java.nio.charset.StandardCharsets

class SecretField(context: Context, attrs: AttributeSet) : EditText(context, attrs) {
    init {
        importantForContentCapture = View.IMPORTANT_FOR_CONTENT_CAPTURE_NO_EXCLUDE_DESCENDANTS
        setTextIsSelectable(false)
        isLongClickable = false
    }
    override fun onDetachedFromWindow() {
        text.clear()
        super.onDetachedFromWindow()
    }

    override fun onTextContextMenuItem(id: Int) = false
}

internal fun encodePassphrase(text: CharSequence): ByteArray? {
    val buffer = ByteBuffer.allocate(255)
    try {
        val encoder = StandardCharsets.UTF_8.newEncoder()
        val result = encoder.encode(CharBuffer.wrap(text), buffer, true)
        if (!result.isUnderflow || !encoder.flush(buffer).isUnderflow || buffer.position() == 0) return null
        return buffer.array().copyOf(buffer.position())
    } finally {
        buffer.array().fill(0)
    }
}

// AndroidView owns layout measurement and supplies no XML parent.
@OptIn(ExperimentalMaterial3Api::class)
@SuppressLint("InflateParams")
@Composable
internal fun UnlockDialog(model: PeerModel) {
    val request = model.entry ?: return
    val stacked = !request.local && request.canSave
    var field by remember { mutableStateOf<SecretField?>(null) }
    var invalid by remember(request) { mutableStateOf(false) }
    val color = MaterialTheme.colorScheme.onSurface.toArgb()
    val hint = MaterialTheme.colorScheme.onSurfaceVariant.toArgb()
    val activity = LocalActivity.current as MainActivity
    DisposableEffect(activity) {
        val lifecycle = activity.lifecycle
        val clearOnPause = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_PAUSE) field?.text?.clear()
        }
        lifecycle.addObserver(clearOnPause)
        onDispose {
            lifecycle.removeObserver(clearOnPause)
            field?.text?.clear()
        }
    }
    val dismiss = {
        field?.text?.clear()
        model.dismissEntry(request)
    }
    // Both layouts put the secret field in a dedicated dialog window.
    val properties = DialogProperties(securePolicy = SecureFlagPolicy.SecureOn)
    val entryContent: @Composable () -> Unit = {
        Text(request.server.name,
            style = MaterialTheme.typography.headlineSmall)
        request.notice?.let { Text(it) }
        request.warning?.let { FallbackWarning(it) }
        if (request.replaces && request.canSave) Text("Saving discards the previous saved passphrase, even if replacement fails.")
        AndroidView(modifier = Modifier.fillMaxWidth(), factory = { context ->
            (LayoutInflater.from(context).inflate(R.layout.passphrase, null) as SecretField).also {
                field = it
                it.setTextColor(color)
                it.setHintTextColor(hint)
            }
        }, onRelease = {
            it.text.clear()
            field = null
        })
        LaunchedEffect(field) {
            val input = field ?: return@LaunchedEffect
            if (input.requestFocus()) SoftwareKeyboardControllerCompat(input).show()
        }
        if (invalid) Text("Enter a passphrase of 1–255 UTF-8 bytes.", color = MaterialTheme.colorScheme.error)
    }
    fun transfer(save: Boolean) {
        val input = field ?: return
        val bytes = encodePassphrase(input.text)
        if (bytes == null) invalid = true else {
            try {
                input.text.clear()
                SoftwareKeyboardControllerCompat(input).hide()
                input.clearFocus()
                model.enter(activity, request, bytes, save)
            } catch (failure: Exception) {
                bytes.fill(0)
                throw failure
            }
        }
    }

    if (stacked) {
        BasicAlertDialog(onDismissRequest = dismiss, properties = properties) {
            Surface(shape = AlertDialogDefaults.shape, color = AlertDialogDefaults.containerColor) {
                Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(24.dp)) {
                    Column(verticalArrangement = Arrangement.spacedBy(16.dp)) { entryContent() }
                    Spacer(Modifier.height(24.dp))
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(onClick = { transfer(false) }, modifier = Modifier.fillMaxWidth()) { Text("Unlock") }
                        OutlinedButton(onClick = { transfer(true) }, modifier = Modifier.fillMaxWidth()) {
                            Icon(painterResource(R.drawable.ic_fingerprint), contentDescription = null,
                                modifier = Modifier.size(ButtonDefaults.IconSize))
                            Spacer(Modifier.width(ButtonDefaults.IconSpacing))
                            Text("Unlock and save")
                        }
                        TextButton(onClick = dismiss, modifier = Modifier.fillMaxWidth()) { Text("Cancel") }
                    }
                }
            }
        }
    } else {
        AlertDialog(onDismissRequest = dismiss, properties = properties,
            text = {
                Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    entryContent()
                }
            },
            confirmButton = {
                if (request.local) TextButton(onClick = { transfer(true) }) {
                    Text(if (request.replaces) "Replace saved passphrase" else "Save passphrase")
                } else Button(onClick = { transfer(false) }) { Text("Unlock") }
            },
            dismissButton = { TextButton(onClick = dismiss) { Text("Cancel") } })
    }
}

@Composable
private fun FallbackWarning(message: String) {
    val dark = isSystemInDarkTheme()
    Surface(shape = MaterialTheme.shapes.small,
        color = if (dark) Color(0xFF41351C) else Color(0xFFFFF1D5),
        contentColor = if (dark) Color(0xFFFFDEA2) else Color(0xFF604710)) {
        Row(Modifier.fillMaxWidth().padding(12.dp), horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.CenterVertically) {
            Icon(Icons.Outlined.Warning, contentDescription = null, modifier = Modifier.size(20.dp))
            Text(message, style = MaterialTheme.typography.bodyMedium)
        }
    }
}
