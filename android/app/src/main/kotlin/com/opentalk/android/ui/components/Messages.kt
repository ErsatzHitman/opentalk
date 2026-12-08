package com.opentalk.android.ui.components

import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import com.opentalk.android.ui.UiMessage
import com.opentalk.android.ui.resolve
import kotlinx.coroutines.flow.Flow

/** A snackbar host that shows every [UiMessage] the view model emits. */
@Composable
fun rememberMessageHost(messages: Flow<UiMessage>): SnackbarHostState {
    val host = remember { SnackbarHostState() }
    val context = LocalContext.current
    LaunchedEffect(messages) {
        messages.collect { message ->
            host.currentSnackbarData?.dismiss()
            host.showSnackbar(message.resolve(context))
        }
    }
    return host
}
