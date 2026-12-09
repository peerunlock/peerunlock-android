package org.peerunlock.android

import android.annotation.SuppressLint
import android.content.Context
import android.os.Build
import android.util.AttributeSet
import android.view.LayoutInflater
import android.view.View
import android.widget.EditText
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import java.nio.ByteBuffer
import java.nio.CharBuffer
import java.nio.charset.StandardCharsets

class SecretField(context: Context, attrs: AttributeSet) : EditText(context, attrs) {
    init {
        if (Build.VERSION.SDK_INT >= 30) importantForContentCapture = View.IMPORTANT_FOR_CONTENT_CAPTURE_NO_EXCLUDE_DESCENDANTS
        setTextIsSelectable(false)
        isLongClickable = false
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
@SuppressLint("InflateParams")
@Composable
internal fun UnlockDialog(model: PeerModel) {
    val step = model.unlock.step
    val name = when (step) {
        UnlockStep.Idle -> return
        is UnlockStep.Checking -> step.server.name
        is UnlockStep.Prompt -> step.check.server.name
        is UnlockStep.Sending -> step.prompt.check.server.name
        is UnlockStep.Result -> step.name
    }
    val prompt = step as? UnlockStep.Prompt
    var field by remember(prompt) { mutableStateOf<SecretField?>(null) }
    var invalid by remember(prompt) { mutableStateOf(false) }
    val color = MaterialTheme.colorScheme.onSurface.toArgb()
    val hint = MaterialTheme.colorScheme.onSurfaceVariant.toArgb()
    AlertDialog(onDismissRequest = model::dismiss,
        properties = DialogProperties(securePolicy = SecureFlagPolicy.SecureOn),
        title = { Text("Unlock $name") },
        text = {
            when (step) {
                UnlockStep.Idle -> Unit
                is UnlockStep.Checking -> Text("Checking current request…")
                is UnlockStep.Sending -> Text(if (model.cancelling) "Cancelling…" else "Waiting for the unlock result…")
                is UnlockStep.Result -> Text(step.message)
                is UnlockStep.Prompt -> Column {
                    Text(step.check.target.serverId, style = MaterialTheme.typography.bodySmall)
                    AndroidView(modifier = Modifier.fillMaxWidth(), factory = { context ->
                        (LayoutInflater.from(context).inflate(R.layout.passphrase, null) as SecretField).also {
                            field = it
                            it.setTextColor(color)
                            it.setHintTextColor(hint)
                        }
                    }, onRelease = { it.text.clear(); field = null })
                    if (invalid) Text("Enter a passphrase of 1–255 UTF-8 bytes.", color = MaterialTheme.colorScheme.error)
                }
            }
        },
        confirmButton = {
            when (step) {
                UnlockStep.Idle -> Unit
                is UnlockStep.Checking -> TextButton(onClick = model::dismiss) { Text("Cancel") }
                is UnlockStep.Sending -> TextButton(enabled = !model.cancelling, onClick = model::cancelSubmission) {
                    Text("Stop waiting")
                }
                is UnlockStep.Result -> TextButton(onClick = model::dismiss) { Text("Close") }
                is UnlockStep.Prompt -> Button(onClick = {
                    val input = field ?: return@Button
                    val bytes = encodePassphrase(input.text)
                    if (bytes == null) invalid = true else {
                        input.text.clear()
                        model.submit(step, bytes)
                    }
                }) { Text("Submit once") }
            }
        },
        dismissButton = {
            if (prompt != null) TextButton(onClick = model::dismiss) { Text("Cancel") }
        })
}
