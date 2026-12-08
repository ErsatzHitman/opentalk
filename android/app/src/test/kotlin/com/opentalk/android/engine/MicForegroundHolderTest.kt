package com.opentalk.android.engine

import com.opentalk.android.model.MicEnsureResult
import com.opentalk.android.testing.FakeMicForeground
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Test

class MicForegroundHolderTest {
    @After
    fun reset() {
        MicForegroundHolder.impl = null
    }

    @Test
    fun `without a registered service ensure needs the app open`() = runTest {
        MicForegroundHolder.impl = null
        assertEquals(MicEnsureResult.NEEDS_APP_OPEN, MicForegroundHolder.ensure())
        MicForegroundHolder.invalidate()
        MicForegroundHolder.release()
    }

    @Test
    fun `delegates to the registered service and forgets it when cleared`() = runTest {
        val service = FakeMicForeground(MicEnsureResult.READY)
        MicForegroundHolder.impl = service
        assertEquals(MicEnsureResult.READY, MicForegroundHolder.ensure())
        service.result = MicEnsureResult.NO_PERMISSION
        assertEquals(MicEnsureResult.NO_PERMISSION, MicForegroundHolder.ensure())
        MicForegroundHolder.invalidate()
        assertEquals(1, service.invalidated)
        assertEquals(2, service.ensureCount)
        MicForegroundHolder.impl = null
        assertEquals(MicEnsureResult.NEEDS_APP_OPEN, MicForegroundHolder.ensure())
    }
}
