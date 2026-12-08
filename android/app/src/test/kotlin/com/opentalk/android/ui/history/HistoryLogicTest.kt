package com.opentalk.android.ui.history

import com.opentalk.android.model.HistoryEntry
import com.opentalk.android.model.HistoryStatus
import com.opentalk.android.model.RetryInfo
import com.opentalk.android.ui.UiHarness
import com.opentalk.android.ui.ViewModelTest
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import kotlinx.coroutines.launch
import org.junit.Test

class HistoryLogicTest : ViewModelTest() {
    private val failed = HistoryEntry(id = 7, ts = 1_000, status = HistoryStatus.FAILED, error = "network down")
    private val discarded = HistoryEntry(id = 8, ts = 2_000, status = HistoryStatus.DISCARDED)
    private val ok = HistoryEntry(id = 9, ts = 3_000, text = "hello", raw = "hello")

    @Test
    fun retryIsOfferedExactlyWhenTheSlotHoldsThisEntry() {
        assertNull(HistoryLogic.retryAction(failed, null))
        assertNull(HistoryLogic.retryAction(failed, RetryInfo(entryId = 99, discarded = false)))
        assertNull(HistoryLogic.retryAction(failed, RetryInfo(entryId = null, discarded = false)))
        assertEquals(RetryAction.RETRY, HistoryLogic.retryAction(failed, RetryInfo(7, false)))
        assertEquals(RetryAction.RECOVER, HistoryLogic.retryAction(discarded, RetryInfo(8, true)))
    }

    @Test
    fun previewCollapsesWhitespaceAndFallsBackToTheErrorOrRaw() {
        assertEquals("network down", HistoryLogic.preview(failed))
        assertEquals("a b c", HistoryLogic.preview(ok.copy(text = "a \n b\t c")))
        assertEquals("only raw", HistoryLogic.preview(ok.copy(text = "", raw = "only raw")))
        assertNull(HistoryLogic.preview(discarded))
    }

    @Test
    fun loadOlderStopsAtTheCap() {
        assertTrue(HistoryLogic.canLoadOlder(200, 200))
        assertFalse(HistoryLogic.canLoadOlder(150, 200))
        assertFalse(HistoryLogic.canLoadOlder(2000, 2000))
    }

    @Test
    fun theEntryPageShowsRetryOnlyWhileTheControllerHoldsThatEntry() {
        val h = UiHarness(entries = listOf(failed, discarded, ok))
        val vm = HistoryEntryViewModel(h.deps(), 7)
        assertNull(vm.state.value.retry)
        h.controller.retry.value = RetryInfo(7, false)
        assertEquals(RetryAction.RETRY, vm.state.value.retry)
        h.controller.retry.value = RetryInfo(8, true)
        assertNull(vm.state.value.retry)
    }

    @Test
    fun retryCallsRetryEntryWithTheIdOnlyWhenOffered() {
        val h = UiHarness(entries = listOf(failed))
        val vm = HistoryEntryViewModel(h.deps(), 7)
        vm.retry()
        assertTrue("no retry without the slot", h.controller.retriedEntries.isEmpty())
        h.controller.retry.value = RetryInfo(7, false)
        vm.retry()
        assertEquals(listOf(7L), h.controller.retriedEntries)
    }

    @Test
    fun recoverOnADiscardedEntryCallsRetryEntryToo() {
        val h = UiHarness(entries = listOf(discarded))
        val vm = HistoryEntryViewModel(h.deps(), 8)
        h.controller.retry.value = RetryInfo(8, true)
        assertEquals(RetryAction.RECOVER, vm.state.value.retry)
        vm.retry()
        assertEquals(listOf(8L), h.controller.retriedEntries)
    }

    @Test
    fun deletingAnEntryRemovesItFromTheStore() {
        val h = UiHarness(entries = listOf(ok))
        HistoryEntryViewModel(h.deps(), 9).delete()
        assertTrue(runBlocking { h.history.load(10) }.isEmpty())
    }

    @Test
    fun copyingGoesToTheClipboardWriter() {
        val h = UiHarness(entries = listOf(ok))
        val vm = HistoryEntryViewModel(h.deps(), 9)
        vm.copyText()
        assertTrue(h.clipboard.writes.any { it.first == "hello" })
        assertTrue("a dictation is sensitive: no clipboard preview", h.clipboard.writes.all { it.second })
    }

    @Test
    fun deleteAndRetryHandTheirConfirmationToTheScreenThatPops() {
        val h = UiHarness(entries = listOf(ok, failed))
        val got = mutableListOf<com.opentalk.android.ui.UiMessage>()
        val del = HistoryEntryViewModel(h.deps(), 9)
        kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Unconfined).launch { del.finished.collect { got += it } }
        del.delete()
        assertEquals(listOf<com.opentalk.android.ui.UiMessage>(com.opentalk.android.ui.UiMessage.Text(com.opentalk.android.R.string.ui_hist_deleted)), got)
        got.clear()
        val retry = HistoryEntryViewModel(h.deps(), 7)
        kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Unconfined).launch { retry.finished.collect { got += it } }
        h.controller.retry.value = RetryInfo(7, false)
        retry.retry()
        assertEquals(listOf<com.opentalk.android.ui.UiMessage>(com.opentalk.android.ui.UiMessage.Text(com.opentalk.android.R.string.ui_hist_retrying)), got)
    }
}
