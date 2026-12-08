package com.opentalk.android.ui.dictionary

import com.opentalk.android.api.CoreException
import com.opentalk.android.R
import com.opentalk.android.api.DictBudget
import com.opentalk.android.api.DictImport
import com.opentalk.android.model.OtConfig
import com.opentalk.android.model.Snippet
import com.opentalk.android.ui.UiHarness
import com.opentalk.android.ui.ViewModelTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import kotlinx.coroutines.launch
import org.junit.Test

class DictionaryViewModelTest : ViewModelTest() {
    @Test
    fun addingWordsGoesThroughTextCoreAndPersists() {
        val h = UiHarness()
        val vm = DictionaryViewModel(h.deps())
        assertTrue(vm.submit("Kubernetes, Postgres"))
        assertEquals(listOf("Kubernetes", "Postgres"), h.restarted().dictionary)
        assertTrue("dictAddWords" in h.core.calls)
    }

    @Test
    fun aDuplicateKeepsTheInputAndShowsTheInlineError() {
        val h = UiHarness(OtConfig(dictionary = listOf("Kubernetes")))
        val vm = DictionaryViewModel(h.deps())
        assertFalse(vm.submit("kubernetes"))
        assertEquals(DictionaryError.ALREADY_ONE, vm.state.value.error)
        assertEquals(listOf("Kubernetes"), h.configRepo.snapshot().dictionary)
    }

    @Test
    fun theBudgetWarningIsShownVerbatimFromTheCore() {
        val h = UiHarness(OtConfig(dictionary = listOf("a")))
        h.core.budgetResult = { DictBudget("deepgram", 500, 100, false, "Only 3 of 10 words fit. Edit exactly this.", 3, 10) }
        val vm = DictionaryViewModel(h.deps())
        assertEquals("Only 3 of 10 words fit. Edit exactly this.", vm.state.value.budgetWarning)
    }

    @Test
    fun noWarningWhenTheCoreHasNone() {
        val h = UiHarness(OtConfig(dictionary = listOf("a")))
        assertNull(DictionaryViewModel(h.deps()).state.value.budgetWarning)
    }

    @Test
    fun theFilterAppearsFromEightWordsAndNarrowsTheVisibleIndexes() {
        fun showFilter(n: Int) = DictionaryViewModel(UiHarness(OtConfig(dictionary = (1..n).map { "word$it" })).deps()).state.value.showFilter
        assertFalse(showFilter(1))
        assertFalse(showFilter(7))
        assertTrue(showFilter(8))
        assertTrue(showFilter(9))
        val words = (1..12).map { "word$it" } + "Zebra"
        val h = UiHarness(OtConfig(dictionary = words))
        val vm = DictionaryViewModel(h.deps())
        vm.setFilter("zeb")
        assertEquals(listOf(12), vm.state.value.visible)
    }

    @Test
    fun twoQuickAddsNeverDropTheFirst() {
        // the second add is computed while the first write is still in flight: it must merge into the stored list, not replace it
        val h = UiHarness(OtConfig(dictionary = listOf("seed")))
        val gate = kotlinx.coroutines.CompletableDeferred<Unit>()
        val slow = object : com.opentalk.android.api.ConfigRepository by h.configRepo {
            override suspend fun update(transform: (OtConfig) -> OtConfig) {
                gate.await()
                h.configRepo.update(transform)
            }
        }
        val vm = DictionaryViewModel(h.deps(config = slow))
        assertTrue(vm.submit("foo"))
        assertTrue(vm.submit("bar")) // the snapshot still lacks "foo"
        gate.complete(Unit)
        assertEquals(listOf("seed", "foo", "bar"), h.configRepo.snapshot().dictionary)
    }

    @Test
    fun editingReplacesTheWordAndDeletingRemovesIt() {
        val h = UiHarness(OtConfig(dictionary = listOf("alpha", "beta")))
        val vm = DictionaryViewModel(h.deps())
        vm.startEditing(1)
        assertEquals(1, vm.state.value.editingIndex)
        assertTrue(vm.submit("gamma"))
        assertEquals(listOf("alpha", "gamma"), h.configRepo.snapshot().dictionary)
        vm.deleteWord(0)
        assertEquals(listOf("gamma"), h.configRepo.snapshot().dictionary)
        vm.clearWords()
        assertTrue(h.configRepo.snapshot().dictionary.isEmpty())
    }

    @Test
    fun aCoreFailureIsReportedAndLeavesTheConfigAlone() {
        val h = UiHarness(OtConfig(dictionary = listOf("alpha")))
        h.core.failWith = CoreException("down")
        val vm = DictionaryViewModel(h.deps())
        assertFalse(vm.submit("beta"))
        assertEquals(listOf("alpha"), h.configRepo.snapshot().dictionary)
    }

    @Test
    fun snippetsAreSavedEditedAndDeletedAndATriggerClashIsDetected() {
        val h = UiHarness(OtConfig(snippets = listOf(Snippet("my email", "a@b.c"))))
        val vm = DictionaryViewModel(h.deps())
        assertTrue(vm.triggerClash(null, "My Email"))
        assertFalse(vm.triggerClash(0, "my email"))
        assertTrue(vm.saveSnippet(null, "sig", "Thanks, A"))
        assertEquals(2, h.restarted().snippets.size)
        assertTrue(vm.saveSnippet(0, "my email", "x@y.z"))
        assertEquals("x@y.z", h.configRepo.snapshot().snippets[0].replacement)
        vm.deleteSnippet(1)
        assertEquals(listOf(Snippet("my email", "x@y.z")), h.configRepo.snapshot().snippets)
        vm.clearSnippets()
        assertTrue(h.configRepo.snapshot().snippets.isEmpty())
    }

    // ---- importFromClipboard ----

    private fun collect(vm: DictionaryViewModel): List<com.opentalk.android.ui.UiMessage> {
        val got = mutableListOf<com.opentalk.android.ui.UiMessage>()
        kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Unconfined).launch { vm.messages.collect { got += it } }
        return got
    }

    private fun importing(cfg: OtConfig, clip: String?, parsed: DictImport = DictImport(emptyList(), emptyList())): Triple<UiHarness, DictionaryViewModel, List<com.opentalk.android.ui.UiMessage>> {
        val h = UiHarness(cfg)
        h.clipboardReader.text = clip
        h.core.parseImportResult = { parsed }
        val vm = DictionaryViewModel(h.deps())
        val got = collect(vm)
        vm.importFromClipboard()
        return Triple(h, vm, got)
    }

    private fun text(id: Int) = com.opentalk.android.ui.UiMessage.Text(id)

    @Test
    fun importWithAnEmptyClipboardSaysSo() {
        val (_, _, got) = importing(OtConfig(), clip = "  ")
        assertEquals(listOf(text(R.string.ui_import_empty)), got)
        assertEquals(listOf(text(R.string.ui_import_empty)), importing(OtConfig(), clip = null).third)
    }

    @Test
    fun importOfTextOverTheLimitIsRefused() {
        val (h, _, got) = importing(OtConfig(), clip = "x".repeat(4 * 1024 * 1024 + 1))
        assertEquals(listOf(text(R.string.ui_import_too_big)), got)
        assertFalse("dictParseImport" in h.core.calls)
    }

    @Test
    fun importWithNothingParsedReportsNoneFound() {
        val (h, _, got) = importing(OtConfig(dictionary = listOf("a")), clip = "hello")
        assertEquals(listOf(text(R.string.ui_import_none)), got)
        assertEquals(listOf("a"), h.configRepo.snapshot().dictionary)
    }

    @Test
    fun importOfWordsAlreadyKnownReportsNothingNew() {
        val (h, _, got) = importing(OtConfig(dictionary = listOf("Kubernetes")), clip = "kubernetes", parsed = DictImport(listOf("kubernetes"), emptyList()))
        assertEquals(listOf(text(R.string.ui_import_nothing_new)), got)
        assertEquals(listOf("Kubernetes"), h.configRepo.snapshot().dictionary)
    }

    @Test
    fun importOfWordsOnlyAddsThemAndCountsWords() {
        val (h, _, got) = importing(OtConfig(dictionary = listOf("a")), clip = "b, c", parsed = DictImport(listOf("b", "c"), emptyList()))
        assertEquals(listOf("a", "b", "c"), h.configRepo.snapshot().dictionary)
        assertEquals(listOf<com.opentalk.android.ui.UiMessage>(com.opentalk.android.ui.UiMessage.Quantity(R.plurals.ui_import_words, 2)), got)
    }

    @Test
    fun importOfSnippetsOnlyAddsThemAndCountsSnippets() {
        val s = Snippet("brb", "be right back")
        val (h, _, got) = importing(OtConfig(), clip = "x", parsed = DictImport(emptyList(), listOf(s)))
        assertEquals(listOf(s), h.configRepo.snapshot().snippets)
        assertEquals(listOf<com.opentalk.android.ui.UiMessage>(com.opentalk.android.ui.UiMessage.Quantity(R.plurals.ui_import_snippets, 1)), got)
    }

    @Test
    fun importOfBothJoinsTheTwoCounts() {
        val s = Snippet("brb", "be right back")
        val (h, _, got) = importing(OtConfig(), clip = "x", parsed = DictImport(listOf("w"), listOf(s)))
        assertEquals(listOf("w"), h.configRepo.snapshot().dictionary)
        assertEquals(listOf(s), h.configRepo.snapshot().snippets)
        val joined = got.single() as com.opentalk.android.ui.UiMessage.Joined
        assertEquals(R.string.ui_import_both, joined.id)
        assertEquals(2, joined.parts.size)
    }

    @Test
    fun importWithTheCoreDownReportsItAndLeavesTheConfig() {
        val h = UiHarness(OtConfig(dictionary = listOf("a")))
        h.clipboardReader.text = "b"
        h.core.failWith = CoreException("down")
        val vm = DictionaryViewModel(h.deps())
        val got = collect(vm)
        vm.importFromClipboard()
        assertEquals(listOf(text(R.string.ui_core_unavailable)), got)
        assertEquals(listOf("a"), h.configRepo.snapshot().dictionary)
    }
}
