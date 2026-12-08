package com.opentalk.android.testing

import android.graphics.Bitmap
import com.opentalk.android.api.AppIconProvider
import com.opentalk.android.api.ClipboardWriter
import com.opentalk.android.api.TargetTracker
import com.opentalk.android.api.TextInserter
import com.opentalk.android.model.CopyReason
import com.opentalk.android.model.InsertOptions
import com.opentalk.android.model.InsertResult
import com.opentalk.android.model.TargetApp
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/** Scriptable [TextInserter]; records every (text, options). The text is test data, never dictated text. */
class FakeTextInserter(var result: InsertResult = InsertResult.CopiedOnly(CopyReason.NO_TEXT_FIELD)) : TextInserter {
    val inserts = mutableListOf<Pair<String, InsertOptions>>()

    override suspend fun insert(text: String, opts: InsertOptions): InsertResult {
        inserts += text to opts
        return result
    }
}

class FakeTargetTracker(initial: TargetApp? = null) : TargetTracker {
    private val flow = MutableStateFlow(initial)
    override val target: StateFlow<TargetApp?> = flow
    override fun snapshot(): TargetApp? = flow.value

    fun set(app: TargetApp?) { flow.value = app }
}

class FakeClipboardWriter(var succeed: Boolean = true) : ClipboardWriter {
    val writes = mutableListOf<Pair<String, Boolean>>()
    var clears = 0
        private set

    override fun setText(text: String, sensitive: Boolean): Boolean {
        writes += text to sensitive
        return succeed
    }

    override fun clearOwn() {
        clears++
    }
}

class FakeAppIconProvider(private val labels: Map<String, String> = emptyMap()) : AppIconProvider {
    override suspend fun icon(packageName: String, sizePx: Int): Bitmap? = null
    override fun label(packageName: String): String? = labels[packageName]
}
