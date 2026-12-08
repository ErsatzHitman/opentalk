package com.opentalk.android.ui

import com.opentalk.android.util.OtLog
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import com.opentalk.android.api.ConfigRepository
import com.opentalk.android.model.OtConfig

/**
 * Runs a storage call that a UI action started (secret store, history file, config file). These throw `IOException`
 * (full disk, unreadable file) or Keystore / `GeneralSecurityException` errors by design; a view model's scope has no
 * exception handler, so an uncaught one would kill the process, most painfully in "Reset app data". A failure is
 * logged (the class name only: never a message that could carry data) and [onFail] reports it; the result is null.
 */
internal inline fun <T> guardedStorage(tag: String, onFail: () -> Unit, block: () -> T): T? = try {
    block()
} catch (e: CancellationException) {
    throw e
} catch (e: Exception) {
    OtLog.w(tag, "storage call failed: ${e.javaClass.simpleName}")
    onFail()
    null
}

/**
 * Serialises the config writes of one screen. Each keystroke of a text field is a write, and
 * `ConfigRepository.update` suspends on the IO dispatcher, so independent launches could take its lock in any order and
 * leave an older value (the transforms set absolute values) as the last write. One worker applies them in call order.
 */
internal class ConfigEditor(
    scope: CoroutineScope,
    private val repo: ConfigRepository,
    private val tag: String,
    private val onFail: () -> Unit = {},
) {
    private val queue = Channel<(OtConfig) -> OtConfig>(Channel.UNLIMITED)

    init {
        scope.launch {
            for (transform in queue) {
                guardedStorage(tag, onFail) { repo.update(transform) }
            }
        }
    }

    fun edit(transform: (OtConfig) -> OtConfig) {
        queue.trySend(transform)
    }
}
