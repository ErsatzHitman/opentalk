package com.opentalk.android.data

import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/** Crash-safe small-file writes shared by the data layer: write a sibling temp file, fsync it, rename over the target. */
internal object AtomicFiles {
    /** Writes [bytes] to [target] through [tmp] (an interrupted write never leaves a half-written [target]). */
    fun write(target: File, tmp: File, bytes: ByteArray) {
        target.parentFile?.mkdirs()
        try {
            FileOutputStream(tmp).use { out ->
                out.write(bytes)
                out.flush()
                out.fd.sync()
            }
            move(tmp, target)
        } catch (e: IOException) {
            tmp.delete()
            throw e
        }
    }

    fun move(from: File, to: File) {
        try {
            Files.move(from.toPath(), to.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        } catch (_: AtomicMoveNotSupportedException) {
            Files.move(from.toPath(), to.toPath(), StandardCopyOption.REPLACE_EXISTING)
        }
    }
}
