package com.opentalk.android.engine

import com.opentalk.android.model.Input
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MachineTest {
    private fun recording(): Machine = Machine().also { assertEquals(Action.START_RECORDING, it.step(Input.BubbleTap)) }
    private fun thinking(): Machine = recording().also { assertEquals(Action.STOP_RECORDING, it.step(Input.BubbleTap)) }

    private val allInputs = listOf(
        Input.BubbleTap, Input.CancelTap, Input.Toggle, Input.Start, Input.Stop, Input.Cancel, Input.CapTimer,
        Input.JobDone, Input.StartFailed, Input.RetryStart, Input.CaptureSilenced, Input.EngineFinished,
    )

    @Test
    fun `idle starts on tap toggle and start`() {
        for (input in listOf(Input.BubbleTap, Input.Toggle, Input.Start)) {
            val m = Machine()
            assertEquals(input.toString(), Action.START_RECORDING, m.step(input))
            assertEquals(Phase.RECORDING, m.phase)
        }
    }

    @Test
    fun `idle ignores everything else except retry start`() {
        val ignored = allInputs - listOf(Input.BubbleTap, Input.Toggle, Input.Start, Input.RetryStart).toSet()
        for (input in ignored) {
            val m = Machine()
            assertEquals(input.toString(), Action.NONE, m.step(input))
            assertEquals(input.toString(), Phase.IDLE, m.phase)
        }
    }

    @Test
    fun `retry start goes straight to thinking`() {
        val m = Machine()
        assertEquals(Action.NONE, m.step(Input.RetryStart))
        assertEquals(Phase.THINKING, m.phase)
    }

    @Test
    fun `recording stops on tap toggle stop cap timer and engine finished`() {
        for (input in listOf(Input.BubbleTap, Input.Toggle, Input.Stop, Input.CapTimer, Input.EngineFinished)) {
            val m = recording()
            assertEquals(input.toString(), Action.STOP_RECORDING, m.step(input))
            assertEquals(input.toString(), Phase.THINKING, m.phase)
        }
    }

    @Test
    fun `recording cancels on cancel tap cancel and silenced capture`() {
        for (input in listOf(Input.CancelTap, Input.Cancel, Input.CaptureSilenced)) {
            val m = recording()
            assertEquals(input.toString(), Action.CANCEL_RECORDING, m.step(input))
            assertEquals(input.toString(), Phase.IDLE, m.phase)
        }
    }

    @Test
    fun `recording goes idle without action on start failed and job done`() {
        for (input in listOf(Input.StartFailed, Input.JobDone)) {
            val m = recording()
            assertEquals(input.toString(), Action.NONE, m.step(input))
            assertEquals(input.toString(), Phase.IDLE, m.phase)
        }
    }

    @Test
    fun `recording ignores start and retry start`() {
        for (input in listOf(Input.Start, Input.RetryStart)) {
            val m = recording()
            assertEquals(input.toString(), Action.NONE, m.step(input))
            assertEquals(input.toString(), Phase.RECORDING, m.phase)
        }
    }

    @Test
    fun `thinking cancels the job on cancel tap and cancel`() {
        for (input in listOf(Input.CancelTap, Input.Cancel)) {
            val m = thinking()
            assertEquals(input.toString(), Action.CANCEL_JOB, m.step(input))
            assertEquals(input.toString(), Phase.IDLE, m.phase)
        }
    }

    @Test
    fun `thinking finishes on job done`() {
        val m = thinking()
        assertEquals(Action.NONE, m.step(Input.JobDone))
        assertEquals(Phase.IDLE, m.phase)
    }

    @Test
    fun `taps while thinking are ignored without queueing`() {
        val m = thinking()
        for (input in listOf(Input.BubbleTap, Input.Toggle, Input.Start, Input.Stop, Input.CapTimer, Input.StartFailed, Input.RetryStart)) {
            assertEquals(input.toString(), Action.NONE, m.step(input))
            assertEquals(input.toString(), Phase.THINKING, m.phase)
        }
        assertEquals(Action.NONE, m.step(Input.JobDone))
        assertEquals("the ignored taps were not queued", Action.START_RECORDING, m.step(Input.BubbleTap))
    }

    @Test
    fun `capture silenced and engine finished are ignored outside recording`() {
        val idle = Machine()
        assertEquals(Action.NONE, idle.step(Input.CaptureSilenced))
        assertEquals(Action.NONE, idle.step(Input.EngineFinished))
        assertEquals(Phase.IDLE, idle.phase)

        val busy = thinking()
        assertEquals("a late callback after a stop must not move the machine", Action.NONE, busy.step(Input.CaptureSilenced))
        assertEquals(Action.NONE, busy.step(Input.EngineFinished))
        assertEquals(Phase.THINKING, busy.phase)

        val cancelled = recording().also { it.step(Input.Cancel) }
        assertEquals(Action.NONE, cancelled.step(Input.CaptureSilenced))
        assertEquals(Action.NONE, cancelled.step(Input.EngineFinished))
        assertEquals(Phase.IDLE, cancelled.phase)
    }

    @Test
    fun `start is idempotent and stop only applies to recording`() {
        val m = Machine()
        assertEquals(Action.NONE, m.step(Input.Stop))
        assertEquals(Action.START_RECORDING, m.step(Input.Start))
        assertEquals("a second start while recording is a no-op", Action.NONE, m.step(Input.Start))
        assertEquals(Phase.RECORDING, m.phase)
        assertEquals(Action.STOP_RECORDING, m.step(Input.Stop))
        assertEquals("stop while transcribing is a no-op", Action.NONE, m.step(Input.Stop))
        assertEquals(Phase.THINKING, m.phase)
    }

    @Test
    fun `tap cycle repeats`() {
        val m = Machine()
        repeat(3) {
            assertEquals(Action.START_RECORDING, m.step(Input.BubbleTap))
            assertTrue(m.isRecording)
            assertTrue(m.isBusy)
            assertEquals(Action.STOP_RECORDING, m.step(Input.BubbleTap))
            assertFalse(m.isRecording)
            assertTrue(m.isBusy)
            assertEquals(Action.NONE, m.step(Input.JobDone))
            assertFalse(m.isBusy)
        }
    }

    @Test
    fun `cancel while idle does nothing`() {
        val m = Machine()
        assertEquals(Action.NONE, m.step(Input.Cancel))
        assertEquals(Action.NONE, m.step(Input.CancelTap))
        assertEquals(Phase.IDLE, m.phase)
    }
}
