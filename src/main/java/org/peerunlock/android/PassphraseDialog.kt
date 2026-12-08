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
internal fun PassphraseDialog(prompt: UnlockStep.Prompt, submit: (UnlockStep.Prompt, ByteArray) -> Unit,
                             dismiss: () -> Unit) {
    var field by remember(prompt) { mutableStateOf<SecretField?>(null) }
    var invalid by remember(prompt) { mutableStateOf(false) }
    val color = MaterialTheme.colorScheme.onSurface.toArgb()
    val hint = MaterialTheme.colorScheme.onSurfaceVariant.toArgb()
    AlertDialog(onDismissRequest = dismiss,
        properties = DialogProperties(securePolicy = SecureFlagPolicy.SecureOn),
        title = { Text("Unlock ${prompt.check.server.name}") },
        text = {
            Column {
                Text(prompt.check.target.serverId, style = MaterialTheme.typography.bodySmall)
                AndroidView(modifier = Modifier.fillMaxWidth(), factory = { context ->
                    (LayoutInflater.from(context).inflate(R.layout.passphrase, null) as SecretField).also {
                        field = it
                        it.setTextColor(color)
                        it.setHintTextColor(hint)
                    }
                }, onRelease = { it.text.clear(); field = null })
                if (invalid) Text("Enter a passphrase of 1–255 UTF-8 bytes.", color = MaterialTheme.colorScheme.error)
            }
        },
        confirmButton = {
            Button(onClick = {
                val input = field ?: return@Button
                val bytes = encodePassphrase(input.text)
                if (bytes == null) invalid = true else {
                    input.text.clear()
                    submit(prompt, bytes)
                }
            }) { Text("Submit once") }
        },
        dismissButton = { TextButton(onClick = dismiss) { Text("Cancel") } })
}
