package com.opentalk.android.access

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class NodeSafetyTest {
    @Test
    fun passwordInputTypeVariations() {
        assertTrue(NodeSafety.isPasswordInputType(0x00000081)) // textPassword
        assertTrue(NodeSafety.isPasswordInputType(0x00000091)) // textVisiblePassword
        assertTrue(NodeSafety.isPasswordInputType(0x000000e1)) // textWebPassword
        assertTrue(NodeSafety.isPasswordInputType(0x00000012)) // numberPassword
    }

    @Test
    fun ordinaryInputTypesAreNotPasswords() {
        assertFalse(NodeSafety.isPasswordInputType(0)) // TYPE_NULL
        assertFalse(NodeSafety.isPasswordInputType(0x00000001)) // text
        assertFalse(NodeSafety.isPasswordInputType(0x00020001)) // text multiLine flag
        assertFalse(NodeSafety.isPasswordInputType(0x00000021)) // email address
        assertFalse(NodeSafety.isPasswordInputType(0x00000002)) // number
        assertFalse(NodeSafety.isPasswordInputType(0x00000011)) // class text, number's password variation bits do not apply
    }

    @Test
    fun flagOrInputTypeMakesANodeSensitive() {
        assertTrue(NodeSafety.isSensitive(true, 0))
        assertTrue(NodeSafety.isSensitive(false, 0x81))
        assertFalse(NodeSafety.isSensitive(false, 0x01))
    }

    @Test
    fun hintIsNotContent() {
        assertEquals("", NodeSafety.effectiveText("Type a message", showingHint = true).toString())
        assertEquals("real", NodeSafety.effectiveText("real", showingHint = false).toString())
        assertEquals("", NodeSafety.effectiveText(null, showingHint = false).toString())
    }

    @Test
    fun sizeGuard() {
        assertFalse(NodeSafety.isTooLarge("x".repeat(NodeSafety.MAX_TEXT_LENGTH)))
        assertTrue(NodeSafety.isTooLarge("x".repeat(NodeSafety.MAX_TEXT_LENGTH + 1)))
    }
}
