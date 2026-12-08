package com.opentalk.android.ui

import com.opentalk.android.R
import com.opentalk.android.api.ConfigRepository
import com.opentalk.android.api.HistoryStore
import com.opentalk.android.api.SecretStore
import com.opentalk.android.model.HistoryEntry
import com.opentalk.android.model.OtConfig
import com.opentalk.android.testing.FakeConfigRepository
import com.opentalk.android.testing.FakeHistoryStore
import com.opentalk.android.testing.FakeSecretStore
import com.opentalk.android.ui.cleanup.CleanupViewModel
import com.opentalk.android.ui.history.HistoryEntryViewModel
import com.opentalk.android.ui.history.HistoryViewModel
import com.opentalk.android.ui.prefs.PrefsViewModel
import com.opentalk.android.ui.prefs.ResetLogic
import com.opentalk.android.ui.prefs.SettingsChoices
import com.opentalk.android.ui.stt.SttViewModel
import java.io.IOException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

private class FailingSecrets(private val inner: SecretStore = FakeSecretStore()) : SecretStore by inner {
    var failWrites = true
    var removed = 0
    override fun set(name: String, value: String) {
        if (failWrites) throw IOException("disk full")
        inner.set(name, value)
    }

    override fun remove(name: String) {
        removed++
        if (failWrites) throw IOException("unreadable")
        inner.remove(name)
    }
}

private class FailingHistory(private val inner: HistoryStore = FakeHistoryStore()) : HistoryStore by inner {
    var fail = true
    override suspend fun clear() {
        if (fail) throw IOException("could not delete the history file")
        inner.clear()
    }

    override suspend fun delete(id: Long) {
        if (fail) throw IOException("rewrite failed")
        inner.delete(id)
    }

    override suspend fun load(limit: Int): List<HistoryEntry> = if (fail) throw IOException("unreadable") else inner.load(limit)
    override suspend fun recentOk(n: Int): List<HistoryEntry> = if (fail) throw IOException("unreadable") else inner.recentOk(n)
    override suspend fun find(id: Long): HistoryEntry? = if (fail) throw IOException("unreadable") else inner.find(id)
}

@OptIn(ExperimentalCoroutinesApi::class)
class StorageErrorsTest : ViewModelTest() {
    private fun <T> collect(flow: kotlinx.coroutines.flow.Flow<T>): MutableList<T> {
        val got = mutableListOf<T>()
        CoroutineScope(Dispatchers.Unconfined).launch { flow.toList(got) }
        return got
    }

    @Test
    fun guardedStorageReportsAFailureAndRethrowsCancellation() {
        var failed = 0
        assertNull(guardedStorage("t", { failed++ }) { throw IOException("x") })
        assertEquals(1, failed)
        assertEquals(7, guardedStorage("t", { failed++ }) { 7 })
        assertEquals(1, failed)
        try {
            guardedStorage("t", { failed++ }) { throw kotlinx.coroutines.CancellationException("cancelled") }
            fail("cancellation must propagate")
        } catch (_: kotlinx.coroutines.CancellationException) {
        }
        assertEquals(1, failed)
    }

    @Test
    fun aKeyThatCannotBeSavedShowsAMessageInsteadOfCrashing() {
        val h = UiHarness()
        val secrets = FailingSecrets()
        val stt = SttViewModel(h.deps(secrets = secrets))
        val said = collect(stt.messages)
        stt.saveKey("groq_api_key", "gsk_abc123456789")
        stt.removeKey("groq_api_key")
        assertEquals(listOf<UiMessage>(UiMessage.Text(R.string.ui_err_key_save), UiMessage.Text(R.string.ui_err_key_remove)), said)

        val cleanup = CleanupViewModel(h.deps(secrets = secrets))
        val cleanupSaid = collect(cleanup.messages)
        cleanup.saveKey("openrouter_api_key", "sk-or-abcdefghijk")
        assertEquals(listOf<UiMessage>(UiMessage.Text(R.string.ui_err_key_save)), cleanupSaid)

        secrets.failWrites = false
        stt.saveKey("groq_api_key", "gsk_abc123456789")
        assertTrue(secrets.has("groq_api_key"))
    }

    @Test
    fun aHistoryThatCannotBeClearedOrDeletedShowsAMessage() {
        val h = UiHarness()
        val history = FailingHistory()
        val deps = h.deps(history = history)
        val prefs = PrefsViewModel(deps)
        val said = collect(prefs.messages)
        prefs.clearHistory()
        assertEquals(listOf<UiMessage>(UiMessage.Text(R.string.ui_err_history_clear)), said)

        val list = HistoryViewModel(deps)
        val listSaid = collect(list.messages)
        list.clearAll()
        assertEquals(listOf<UiMessage>(UiMessage.Text(R.string.ui_err_history_clear)), listSaid)

        val entry = HistoryEntryViewModel(deps, 1)
        val entrySaid = collect(entry.messages)
        val finished = collect(entry.finished)
        entry.delete()
        assertEquals(listOf<UiMessage>(UiMessage.Text(R.string.ui_err_history_delete)), entrySaid)
        assertTrue("a failed delete does not close the page", finished.isEmpty())

        history.fail = false
        prefs.clearHistory()
        assertEquals(UiMessage.Text(R.string.ui_hist_cleared), said.last())
    }

    @Test
    fun anUnreadableHistoryShowsAnEmptyListInsteadOfCrashing() {
        val deps = UiHarness().deps(history = FailingHistory())
        val list = HistoryViewModel(deps)
        assertTrue(list.state.value.rows.isEmpty())
        assertTrue(HistoryEntryViewModel(deps, 5).state.value.loaded)
        com.opentalk.android.ui.home.HomeViewModel(deps)
    }

    @Test
    fun resetRunsEveryStepEvenWhenOneFailsAndSaysSo() = runBlocking {
        val config = FakeConfigRepository(OtConfig(language = "de"))
        val secrets = FailingSecrets()
        val history = FailingHistory()
        val h = UiHarness()
        var leftovers = 0
        val ok = ResetLogic.resetAll(config, history, secrets, h.bubble) { leftovers++; true }
        assertFalse("a failed step is reported", ok)
        assertEquals("the config was still reset", OtConfig(), config.snapshot())
        assertEquals("every secret was attempted", SettingsChoices.allSecretNames.size, secrets.removed)
        assertEquals(1, leftovers)
        assertEquals(1, h.bubble.stops)

        secrets.failWrites = false
        history.fail = false
        assertTrue(ResetLogic.resetAll(config, history, secrets, h.bubble) { true })
        assertFalse("a leftover that cannot be deleted is a partial reset", ResetLogic.resetAll(config, history, secrets, h.bubble) { false })
    }

    @Test
    fun resetAppDataDeletesTheLeftoverFilesAndReportsAPartialReset() {
        val h = UiHarness()
        val vm = PrefsViewModel(h.deps())
        val said = collect(vm.messages)
        vm.resetAppData()
        assertEquals(1, h.leftoversDeleted)
        assertEquals(UiMessage.Text(R.string.ui_about_reset_done), said.last())
        h.leftoversOk = false
        vm.resetAppData()
        assertEquals(UiMessage.Text(R.string.ui_err_reset_partial), said.last())
    }

    @Test
    fun theLeftoverFilesIncludeTheBadAndTmpSiblingsOfEveryStore() {
        val dir = java.nio.file.Files.createTempDirectory("reset").toFile()
        try {
            val names = com.opentalk.android.data.AppDataFiles.leftoverNames
            assertTrue(names.containsAll(listOf("config.json.bad", "secrets.json.bad", "config.json.tmp", "secrets.json.tmp", "history.jsonl.tmp")))
            names.forEach { java.io.File(dir, it).writeText("x") }
            java.io.File(dir, "config.json").writeText("{}")
            assertTrue(com.opentalk.android.data.AppDataFiles.deleteLeftovers(dir))
            assertEquals(listOf("config.json"), dir.list()!!.toList())
            assertTrue("missing files are fine", com.opentalk.android.data.AppDataFiles.deleteLeftovers(dir))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun configWritesOfAScreenAreAppliedInCallOrderWhateverEachOneWaitsFor() = runTest {
        val inner = FakeConfigRepository(OtConfig())
        val order = mutableListOf<String>()
        val repo = object : ConfigRepository by inner {
            override suspend fun update(transform: (OtConfig) -> OtConfig) {
                // the first writes are slower than the later ones: independent launches would finish out of order
                delay(if (order.size == 0) 50 else 5)
                inner.update(transform)
                order += inner.snapshot().language
            }
        }
        val editor = ConfigEditor(this, repo, "t")
        listOf("a", "ab", "abc").forEach { v -> editor.edit { it.copy(language = v) } }
        advanceUntilIdle()
        assertEquals(listOf("a", "ab", "abc"), order)
        assertEquals("abc", inner.snapshot().language)
        coroutineContext[kotlinx.coroutines.Job]!!.children.forEach { it.cancel() }
    }

    @Test
    fun aFailedConfigWriteDoesNotKillTheWorkerOrTheProcess() = runTest {
        val inner = FakeConfigRepository(OtConfig())
        var calls = 0
        val repo = object : ConfigRepository by inner {
            override suspend fun update(transform: (OtConfig) -> OtConfig) {
                if (calls++ == 0) throw IOException("disk full")
                inner.update(transform)
            }
        }
        var failures = 0
        val editor = ConfigEditor(this, repo, "t") { failures++ }
        editor.edit { it.copy(language = "x") }
        editor.edit { it.copy(language = "y") }
        advanceUntilIdle()
        assertEquals(1, failures)
        assertEquals("y", inner.snapshot().language)
        coroutineContext[kotlinx.coroutines.Job]!!.children.forEach { it.cancel() }
    }
}
