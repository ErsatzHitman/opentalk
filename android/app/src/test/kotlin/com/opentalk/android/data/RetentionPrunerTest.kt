package com.opentalk.android.data

import com.opentalk.android.model.OtConfig
import com.opentalk.android.testing.FakeConfigRepository
import com.opentalk.android.testing.FakeHistoryStore
import com.opentalk.android.testing.FakeLog
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class RetentionPrunerTest {
    private val log = FakeLog()

    @Before
    fun setUp() {
        log.install()
    }

    @After
    fun tearDown() {
        log.uninstall()
    }

    private class Recording : com.opentalk.android.api.HistoryStore by FakeHistoryStore() {
        val pruned = mutableListOf<Int>()
        override suspend fun prune(retentionDays: Int) {
            pruned += retentionDays
        }
    }

    @Test
    fun `prunes at start, on a timer and when the retention changes, never for keep-everything`() = runTest {
        val config = FakeConfigRepository(OtConfig(historyRetentionDays = 30))
        val history = Recording()
        RetentionPruner(backgroundScope, config, history, intervalMs = 1_000).start()
        runCurrent()
        assertEquals("at startup", listOf(30), history.pruned)
        advanceTimeBy(2_500)
        assertEquals("on the repeating timer", listOf(30, 30, 30), history.pruned)
        config.update { it.copy(historyRetentionDays = 7) }
        runCurrent()
        assertEquals("when the retention changes", listOf(30, 30, 30, 7), history.pruned)
        config.update { it.copy(historyRetentionDays = 0) }
        runCurrent()
        advanceTimeBy(5_000)
        assertEquals("0 keeps everything", 4, history.pruned.size)
    }

    @Test
    fun `a failing prune is logged and the timer keeps running`() = runTest {
        val config = FakeConfigRepository(OtConfig(historyRetentionDays = 30))
        var calls = 0
        val history = object : com.opentalk.android.api.HistoryStore by FakeHistoryStore() {
            override suspend fun prune(retentionDays: Int) {
                calls++
                error("disk")
            }
        }
        RetentionPruner(backgroundScope, config, history, intervalMs = 1_000).start()
        runCurrent()
        advanceTimeBy(1_500)
        assertEquals(2, calls)
    }
}
