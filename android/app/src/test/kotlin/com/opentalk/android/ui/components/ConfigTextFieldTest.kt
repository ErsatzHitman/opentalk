package com.opentalk.android.ui.components

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ConfigTextFieldTest {
    private var now = 0L
    private val sent = SentValues(ttlMs = 3_000) { now }

    @Test
    fun anEchoOfAnOlderWriteDoesNotOverwriteNewerTyping() {
        // typed "a", "ab", "abc"; the config echoes "ab" while "abc" is on screen
        listOf("a", "ab", "abc").forEach(sent::add)
        assertTrue("the echo of an older write is the field's own", sent.consumeEcho("ab"))
        assertTrue("so is the next one", sent.consumeEcho("abc"))
        assertFalse("nothing is pending any more: a later change is from outside", sent.consumeEcho("abc"))
    }

    @Test
    fun aValueTheFieldNeverSentIsAnOutsideChange() {
        sent.add("abc")
        assertFalse(sent.consumeEcho("reset value"))
        assertTrue("an outside change does not eat the pending echo", sent.consumeEcho("abc"))
    }

    @Test
    fun anEchoSettlesOlderPendingWritesOfTheSameField() {
        listOf("a", "ab", "abc").forEach(sent::add)
        assertTrue(sent.consumeEcho("abc"))
        assertFalse("older writes were settled with it", sent.consumeEcho("ab"))
    }

    @Test
    fun aWriteThatChangedNothingExpiresInsteadOfHidingALaterReset() {
        sent.add("same") // never echoed: the stored value did not change
        now += 3_001
        assertFalse(sent.consumeEcho("same"))
    }

    @Test
    fun theSameValueSentTwiceIsConsumedStepByStep() {
        listOf("ab", "abc", "ab").forEach(sent::add)
        assertTrue(sent.consumeEcho("ab"))
        assertTrue(sent.consumeEcho("abc"))
        assertTrue(sent.consumeEcho("ab"))
        assertFalse(sent.consumeEcho("ab"))
    }
}
