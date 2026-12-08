package com.opentalk.android.ui.components

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp

/**
 * A text field bound to a stored setting. The field owns its text while the user types: [onValueChange] reports every
 * edit, and a stored [value] that is the [normalize]d form of anything the field itself sent is an echo of its own
 * write (possibly an older one, the config round trip is asynchronous) and is ignored, so the caret and the IME
 * composition never jump and typed text is never overwritten by a stale echo. Only a value the field did not send (a
 * reset, an import) replaces the text. Never use it for secrets.
 */
@Composable
fun ConfigTextField(
    label: String,
    value: String,
    onValueChange: (String) -> Unit,
    modifier: Modifier = Modifier,
    placeholder: String? = null,
    supportingText: String? = null,
    isError: Boolean = false,
    singleLine: Boolean = true,
    minLines: Int = 1,
    keyboardType: KeyboardType = KeyboardType.Text,
    normalize: (String) -> String = { it },
) {
    var text by remember { mutableStateOf(value) }
    val sent = remember { SentValues() }
    LaunchedEffect(value) {
        if (value != normalize(text)) {
            if (!sent.consumeEcho(value)) {
                text = value
                sent.clear()
            }
        } else {
            sent.consumeEcho(value)
        }
    }
    OutlinedTextField(
        value = text,
        onValueChange = {
            text = it
            sent.add(normalize(it))
            onValueChange(it)
        },
        modifier = modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp),
        label = { Text(label) },
        placeholder = placeholder?.let { { Text(it) } },
        supportingText = supportingText?.let { { Text(it) } },
        isError = isError,
        singleLine = singleLine,
        minLines = minLines,
        keyboardOptions = KeyboardOptions(keyboardType = keyboardType),
    )
}

/**
 * The normalised values a field sent whose echo from the config has not been seen yet. The config applies the writes of a
 * field in order, so an echo of a pending value also settles every older one; a value that is not pending (a reset, an
 * import) is an outside change. Entries expire after [ttlMs]: a write that changed nothing is never echoed, and a stale
 * entry must not hide a later outside change to the same value.
 */
internal class SentValues(
    private val ttlMs: Long = 3_000,
    private val now: () -> Long = { System.nanoTime() / 1_000_000 },
) {
    private class Sent(val value: String, val at: Long)

    private val pending = ArrayList<Sent>()

    fun add(value: String) {
        expire()
        pending += Sent(value, now())
    }

    /** True (and the echo is consumed, with everything older) when [value] is the echo of something this field sent. */
    fun consumeEcho(value: String): Boolean {
        expire()
        val i = pending.indexOfFirst { it.value == value }
        if (i < 0) return false
        repeat(i + 1) { pending.removeAt(0) }
        return true
    }

    fun clear() = pending.clear()

    private fun expire() {
        val limit = now() - ttlMs
        pending.removeAll { it.at < limit }
    }
}
