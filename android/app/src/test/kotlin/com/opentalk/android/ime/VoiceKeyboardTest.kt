package com.opentalk.android.ime

import android.text.InputType
import android.view.inputmethod.EditorInfo
import com.opentalk.android.engine.MicForegroundHolder
import com.opentalk.android.api.MicForeground
import com.opentalk.android.model.CopyReason
import com.opentalk.android.model.InsertOptions
import com.opentalk.android.model.InsertResult
import com.opentalk.android.model.MicEnsureResult
import com.opentalk.android.testing.FakeTextInserter
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class VoiceKeyboardTest {
    private class FakeKeyboard(var active: Boolean, var accepts: Boolean = true, var current: Boolean = false) : KeyboardTarget {
        val commits = mutableListOf<String>()
        val stashed = mutableListOf<String>()
        override fun isCurrent() = current
        override fun stash(text: String, nowMs: Long) {
            stashed += text
        }
        override fun isActive() = active
        override suspend fun commit(text: String): Boolean {
            if (accepts) commits += text
            return accepts
        }
        override fun packageName() = "com.example.chat"
    }

    private val opts = InsertOptions(smartSpacing = true, keepInClipboard = false, target = null)

    @After
    fun clear() {
        MicForegroundHolder.visibleUi = null
        MicForegroundHolder.impl = null
        ImeBridge.session = null
    }

    @Test
    fun theKeyboardTypesWhenItIsOnScreen() = runBlocking {
        val kb = FakeKeyboard(active = true)
        val fallback = FakeTextInserter()
        val r = RoutingTextInserter(kb, fallback).insert("Hello there", opts)
        assertEquals(InsertResult.Inserted("com.example.chat", InsertResult.Inserted.Method.COMMIT), r)
        assertEquals(listOf("Hello there "), kb.commits) // smart spacing, as with the other insert methods
        assertTrue(fallback.inserts.isEmpty())
    }

    @Test
    fun smartSpacingOffCommitsTheTextAsIs() = runBlocking {
        val kb = FakeKeyboard(active = true)
        RoutingTextInserter(kb, FakeTextInserter()).insert("Hi", opts.copy(smartSpacing = false))
        assertEquals(listOf("Hi"), kb.commits)
    }

    @Test
    fun withoutTheKeyboardAccessibilityInserts() = runBlocking {
        val kb = FakeKeyboard(active = false)
        val fallback = FakeTextInserter(InsertResult.CopiedOnly(CopyReason.SERVICE_DISABLED))
        val r = RoutingTextInserter(kb, fallback).insert("Hi", opts)
        assertEquals(InsertResult.CopiedOnly(CopyReason.SERVICE_DISABLED), r)
        assertEquals(listOf("Hi" to opts), fallback.inserts)
        assertTrue(kb.commits.isEmpty())
    }

    @Test
    fun aFieldThatWentAwayFallsBack() = runBlocking {
        val kb = FakeKeyboard(active = true, accepts = false)
        val fallback = FakeTextInserter()
        RoutingTextInserter(kb, fallback).insert("Hi", opts)
        assertEquals(1, fallback.inserts.size)
    }

    @Test
    fun aSpeechRequestFromAnotherAppGetsTheTextInsteadOfAnyField() = runBlocking {
        val kb = FakeKeyboard(active = true, current = true)
        val got = mutableListOf<String>()
        val req = SpeechRequest("com.example.kbd") { got += it }
        val fallback = FakeTextInserter(InsertResult.CopiedOnly(CopyReason.NO_TEXT_FIELD))
        val r = RoutingTextInserter(kb, fallback, request = { req }).insert("Hello there", opts)
        assertEquals(InsertResult.Inserted("com.example.kbd", InsertResult.Inserted.Method.RESULT), r)
        assertEquals(listOf("Hello there"), got)
        // neither typed, copied nor kept for later
        assertTrue(kb.commits.isEmpty())
        assertTrue(kb.stashed.isEmpty())
    }

    @Test
    fun aCopiedDictationIsKeptForTheSelectedKeyboardToTypeOnReturn() = runBlocking {
        val kb = FakeKeyboard(active = false, current = true)
        RoutingTextInserter(kb, FakeTextInserter(InsertResult.CopiedOnly(CopyReason.SERVICE_DISABLED))).insert("Hi", opts)
        assertEquals(listOf("Hi "), kb.stashed)
        // not for a sensitive field, and not when the keyboard is not the selected one
        val sensitive = FakeKeyboard(active = false, current = true)
        RoutingTextInserter(sensitive, FakeTextInserter(InsertResult.CopiedOnly(CopyReason.SENSITIVE_FIELD))).insert("pw", opts)
        assertTrue(sensitive.stashed.isEmpty())
        val other = FakeKeyboard(active = false, current = false)
        RoutingTextInserter(other, FakeTextInserter(InsertResult.CopiedOnly(CopyReason.NO_TEXT_FIELD))).insert("Hi", opts)
        assertTrue(other.stashed.isEmpty())
    }

    @Test
    fun aStashedDictationExpiresAndIsTypedOnce() {
        ImeBridge.stash("Hello ", nowMs = 1_000)
        assertEquals("Hello ", ImeBridge.takePending(nowMs = 1_000 + ImeBridge.PENDING_TTL_MS))
        assertEquals(null, ImeBridge.takePending(nowMs = 2_000))
        ImeBridge.stash("Old ", nowMs = 0)
        assertEquals(null, ImeBridge.takePending(nowMs = ImeBridge.PENDING_TTL_MS + 1))
    }

    @Test
    fun passwordFieldsAreNeverTypedInto() {
        fun info(type: Int) = EditorInfo().apply { inputType = type }
        assertTrue(ImeBridge.isPassword(info(InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD)))
        assertTrue(ImeBridge.isPassword(info(InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD)))
        assertTrue(ImeBridge.isPassword(info(InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_VARIATION_PASSWORD)))
        assertFalse(ImeBridge.isPassword(info(InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE)))
        assertFalse(ImeBridge.isPassword(null))

        ImeBridge.session = object : ImeBridge.Session {
            override val editorInfo = info(InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD)
            override fun commitText(text: String) = true
        }
        assertFalse(ImeBridge.isActive())
        ImeBridge.session = object : ImeBridge.Session {
            override val editorInfo = info(InputType.TYPE_CLASS_TEXT)
            override fun commitText(text: String) = true
        }
        assertTrue(ImeBridge.isActive())
    }

    @Test
    fun aShownKeyboardGivesTheMicrophoneWithoutTheBubbleService() = runBlocking {
        assertEquals(MicEnsureResult.NEEDS_APP_OPEN, MicForegroundHolder.ensure())
        MicForegroundHolder.visibleUi = object : MicForeground {
            override suspend fun ensure() = MicEnsureResult.READY
            override fun invalidate() {}
            override fun release() {}
        }
        assertEquals(MicEnsureResult.READY, MicForegroundHolder.ensure())
    }

    @Test
    fun elapsedTimeIsMinutesAndSeconds() {
        assertEquals("0:00", formatElapsed(0))
        assertEquals("0:07", formatElapsed(7_900))
        assertEquals("2:05", formatElapsed(125_000))
    }
}
