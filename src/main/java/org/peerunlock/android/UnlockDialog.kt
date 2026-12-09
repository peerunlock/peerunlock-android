package org.peerunlock.android

import android.annotation.SuppressLint
import android.content.Context
import android.os.Build
import android.util.AttributeSet
import android.view.LayoutInflater
import android.view.View
import android.view.WindowManager
import android.widget.EditText
import androidx.activity.compose.LocalActivity
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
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
import androidx.lifecycle.LifecycleOwner
import java.nio.ByteBuffer
import java.nio.CharBuffer
import java.nio.charset.StandardCharsets

class SecretField(context: Context, attrs: AttributeSet) : EditText(context, attrs) {
    init {
        if (Build.VERSION.SDK_INT >= 30) importantForContentCapture = View.IMPORTANT_FOR_CONTENT_CAPTURE_NO_EXCLUDE_DESCENDANTS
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
@SuppressLint("InflateParams")
@Composable
internal fun UnlockDialog(model: PeerModel) {
    val step = model.unlock.step
    val name = step.entryServer?.name ?: return
    val prompt = step as? UnlockStep.Prompt
    var field by remember { mutableStateOf<SecretField?>(null) }
    var invalid by remember(prompt) { mutableStateOf(false) }
    val color = MaterialTheme.colorScheme.onSurface.toArgb()
    val hint = MaterialTheme.colorScheme.onSurfaceVariant.toArgb()
    val activity = LocalActivity.current
    DisposableEffect(activity) {
        val window = activity?.window
        val lifecycle = (activity as? LifecycleOwner)?.lifecycle
        val clearOnPause = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_PAUSE) field?.text?.clear()
        }
        window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        lifecycle?.addObserver(clearOnPause)
        onDispose {
            lifecycle?.removeObserver(clearOnPause)
            field?.text?.clear()
            window?.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
        }
    }
    val dismiss = {
        field?.text?.clear()
        model.dismiss()
    }
    AlertDialog(onDismissRequest = dismiss,
        properties = DialogProperties(securePolicy = SecureFlagPolicy.SecureOn),
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(name, style = MaterialTheme.typography.headlineSmall, color = MaterialTheme.colorScheme.onSurface)
                when (step) {
                    UnlockStep.Idle, is UnlockStep.Sending -> Unit
                    is UnlockStep.Checking -> Text("Checking server…")
                    is UnlockStep.Prompt -> {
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
                }
            }
        },
        confirmButton = {
            when (step) {
                UnlockStep.Idle, is UnlockStep.Sending -> Unit
                is UnlockStep.Checking -> TextButton(onClick = dismiss) { Text("Cancel") }
                is UnlockStep.Prompt -> Button(onClick = {
                    val input = field ?: return@Button
                    val bytes = encodePassphrase(input.text)
                    if (bytes == null) invalid = true else {
                        SoftwareKeyboardControllerCompat(input).hide()
                        input.clearFocus()
                        input.text.clear()
                        model.submit(step, bytes)
                    }
                }) { Text("Unlock") }
            }
        },
        dismissButton = {
            if (prompt != null) TextButton(onClick = dismiss) { Text("Cancel") }
        })
}
