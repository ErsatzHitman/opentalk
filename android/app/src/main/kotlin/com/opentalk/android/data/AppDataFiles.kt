package com.opentalk.android.data

import com.opentalk.android.util.OtLog
import java.io.File

/**
 * The files "Reset app data" must remove besides the three live stores (desktop `RESET_FILES` also lists
 * `config.json.bad`): a config or secrets file that could not be parsed is moved aside to `*.bad` (it can hold the
 * dictionary, snippets, prompts and endpoint URLs, or keys still sealed with the live Keystore key), and an
 * interrupted write leaves a `*.tmp`.
 */
object AppDataFiles {
    val leftoverNames: List<String> = listOf(
        "${FileConfigRepository.FILE_NAME}.bad",
        "${FileConfigRepository.FILE_NAME}.tmp",
        "${KeystoreSecretStore.FILE_NAME}.bad",
        "${KeystoreSecretStore.FILE_NAME}.tmp",
        "${JsonlHistoryStore.FILE_NAME}.tmp",
    )

    /** Deletes the leftovers under [dir]; missing files are fine. False when one that exists could not be deleted. */
    fun deleteLeftovers(dir: File): Boolean {
        var ok = true
        for (name in leftoverNames) {
            val f = File(dir, name)
            if (f.exists() && !f.delete()) {
                OtLog.w("AppDataFiles", "could not delete a leftover file")
                ok = false
            }
        }
        return ok
    }
}
