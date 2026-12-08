package com.opentalk.android.access

import com.opentalk.android.model.CopyReason
import com.opentalk.android.model.InsertOptions
import com.opentalk.android.model.InsertResult
import com.opentalk.android.model.InsertResult.Inserted.Method
import com.opentalk.android.model.TargetApp
import com.opentalk.android.testing.FakeClipboardWriter
import com.opentalk.android.testing.FakeLog
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import kotlin.coroutines.EmptyCoroutineContext

/** The 8.3 algorithm against fake nodes. Robolectric because the Spannable merge uses the framework class. */
@RunWith(RobolectricTestRunner::class)
class AccessibilityTextInserterTest {
    private val clipboard = FakeClipboardWriter()
    private val source = FakeNodeSource()
    private val memory = InsertMethodMemory()
    private val log = FakeLog()
    private var generation = 1L
    private val pkg = "com.example.chat"
    private val dictated = "hello from the microphone"

    private val opts = InsertOptions(smartSpacing = true, keepInClipboard = false, target = null)

    @Before fun setUp() { log.install() }
    @After fun tearDown() { log.uninstall() }

    private fun inserter() = AccessibilityTextInserter(clipboard, source, memory, EmptyCoroutineContext) { generation }

    private fun TestScope.node(
        text: CharSequence = "",
        packageName: String? = pkg,
        configure: FakeNodeOps.() -> Unit = {},
    ): FakeNodeOps {
        val n = FakeNodeOps(text, clipboard = clipboard, now = { currentTime }).apply(configure)
        source.focused = FocusedInput(n, packageName)
        return n
    }

    @Test
    fun serviceDisabledCopiesTheTextSensitiveAndTouchesNoNode() = runTest {
        val n = node()
        source.connected = false
        val r = inserter().insert(dictated, opts)
        assertEquals(InsertResult.CopiedOnly(CopyReason.SERVICE_DISABLED), r)
        assertEquals(listOf(dictated to true), clipboard.writes)
        assertTrue(n.calls.isEmpty())
    }

    @Test
    fun noFocusedNodeIsNoTextField() = runTest {
        source.focused = null
        assertEquals(InsertResult.CopiedOnly(CopyReason.NO_TEXT_FIELD), inserter().insert(dictated, opts))
        assertEquals(listOf(dictated to true), clipboard.writes)
    }

    @Test
    fun nonEditableNodeIsNoTextField() = runTest {
        val n = node { editable = false }
        assertEquals(InsertResult.CopiedOnly(CopyReason.NO_TEXT_FIELD), inserter().insert(dictated, opts))
        assertEquals(0, n.count("setText") + n.count("paste"))
        assertEquals(1, n.released)
    }

    @Test
    fun passwordFieldIsNeverWrittenTo() = runTest {
        val n = node("secret") { password = true }
        val r = inserter().insert(dictated, opts)
        assertEquals(InsertResult.CopiedOnly(CopyReason.SENSITIVE_FIELD), r)
        assertEquals(listOf(dictated to true), clipboard.writes)
        assertTrue(n.calls.isEmpty()) // not a single node call
        assertEquals("secret", n.appText.toString())
    }

    @Test
    fun setTextIsVerifiedByAChangedNode() = runTest {
        val n = node("")
        val r = inserter().insert(dictated, opts)
        assertEquals(InsertResult.Inserted(pkg, Method.SET_TEXT), r)
        assertEquals("$dictated ", n.appText.toString()) // smart spacing
        assertEquals(0, n.count("paste"))
        assertTrue(clipboard.writes.isEmpty())
        assertEquals(listOf("$dictated ".length), n.selections.take(1))
        assertEquals(InsertMethodMemory.DEFAULT, memory.preferred(pkg))
        assertEquals(1, n.released)
    }

    @Test
    fun insertsAtTheCaretInTheMiddle() = runTest {
        val n = node("hello world") { selStart = 6; selEnd = 6 }
        inserter().insert("brave", opts)
        assertEquals("hello brave world", n.appText.toString())
        assertEquals(12, n.selections.first())
    }

    @Test
    fun replacesTheSelection() = runTest {
        val n = node("hello world") { selStart = 6; selEnd = 11 }
        inserter().insert("there", opts.copy(smartSpacing = false))
        assertEquals("hello there", n.appText.toString())
    }

    @Test
    fun hintTextIsReplacedNotKept() = runTest {
        val n = node("Type a message") { hint = true }
        val r = inserter().insert("hi", opts.copy(smartSpacing = false))
        assertEquals(InsertResult.Inserted(pkg, Method.SET_TEXT), r)
        assertEquals("hi", n.appText.toString())
    }

    @Test
    fun smartSpacingCanBeDisabled() = runTest {
        val n = node("")
        inserter().insert("abc", opts.copy(smartSpacing = false))
        assertEquals("abc", n.appText.toString())
    }

    @Test
    fun appThatTransformsTheTextStillCountsAsVerified() = runTest {
        val n = node("") { transform = { it.toString().replaceFirstChar(Char::uppercase) } }
        val r = inserter().insert("hello", opts)
        assertEquals(InsertResult.Inserted(pkg, Method.SET_TEXT), r)
        assertEquals("Hello ", n.appText.toString())
        assertEquals(0, n.count("paste"))
        assertEquals(InsertMethodMemory.DEFAULT, memory.preferred(pkg))
    }

    @Test
    fun caretIsClampedWhenTheAppShortensTheText() = runTest {
        val n = node("") { transform = { it.toString().take(3) } }
        inserter().insert("hello", opts)
        assertEquals("hel", n.appText.toString())
        assertEquals(3, n.selections.last())
    }

    @Test
    fun setTextFalseFallsBackToPasteAndRemembersIt() = runTest {
        val n = node("") { setTextResult = false }
        val r = inserter().insert(dictated, opts)
        assertEquals(InsertResult.Inserted(pkg, Method.PASTE), r)
        assertEquals(listOf("$dictated " to true), clipboard.writes)
        assertEquals("$dictated ", n.appText.toString())
        assertEquals(InsertMethodMemory.PASTE_FIRST, memory.preferred(pkg))
        assertEquals("the pasted dictation does not stay on the clipboard", 1, clipboard.clears)
    }

    @Test
    fun rememberedPasteSkipsSetTextOnTheNextInsert() = runTest {
        node("") { setTextResult = false }
        inserter().insert(dictated, opts)
        val n2 = node("") { setTextResult = true }
        val r = inserter().insert("second", opts)
        assertEquals(InsertResult.Inserted(pkg, Method.PASTE), r)
        assertEquals(0, n2.count("setText"))
        assertEquals(1, n2.count("paste"))
    }

    @Test
    fun setTextTrueButUnchangedGivesUnverifiedAndNeverPastes() = runTest {
        val n = node("") { applyDelayMs = 10_000 }
        val ins = inserter()
        val r = ins.insert(dictated, opts)
        assertEquals(InsertResult.CopiedOnly(CopyReason.INSERT_UNVERIFIED), r)
        assertEquals(0, n.count("paste"))
        assertEquals(listOf(dictated to true), clipboard.writes)
        assertEquals(InsertMethodMemory.DEFAULT, memory.preferred(pkg)) // not remembered
        assertEquals(0, memory.size)
        // The poll window is 250 ms of (virtual) time.
        assertEquals(AccessibilityTextInserter.POLL_WINDOW_MS, currentTime)
    }

    @Test
    fun setTextAppliedTwoHundredMillisLateYieldsExactlyOneCopy() = runTest {
        val n = node("") { applyDelayMs = 200 }
        val r = inserter().insert(dictated, opts)
        assertEquals(InsertResult.Inserted(pkg, Method.SET_TEXT), r)
        assertEquals(0, n.count("paste"))
        assertEquals(1, Regex(Regex.escape(dictated)).findAll(n.appText).count())
        assertTrue(clipboard.writes.isEmpty())
    }

    @Test
    fun lateApplyAfterTheWindowStillLeavesExactlyOneCopy() = runTest {
        val n = node("") { applyDelayMs = 400 }
        val r = inserter().insert(dictated, opts)
        assertEquals(InsertResult.CopiedOnly(CopyReason.INSERT_UNVERIFIED), r)
        // The slow app finally applies the text: there is still exactly one copy because PASTE was never tried.
        delay(500)
        n.refresh()
        assertEquals(1, Regex(Regex.escape(dictated)).findAll(n.appText).count())
        assertEquals(0, n.count("paste"))
    }

    @Test
    fun methodMemoryIsPerPackage() = runTest {
        node("", "com.a") { setTextResult = false }
        inserter().insert("one", opts)
        val b = node("", "com.b")
        val rb = inserter().insert("two", opts)
        assertEquals(InsertResult.Inserted("com.b", Method.SET_TEXT), rb)
        assertEquals(0, b.count("paste"))
        assertEquals(InsertMethodMemory.PASTE_FIRST, memory.preferred("com.a"))
        assertEquals(InsertMethodMemory.DEFAULT, memory.preferred("com.b"))
    }

    @Test
    fun theTargetPackageIsUsedWhenTheNodeHasNone() = runTest {
        node("", null)
        val r = inserter().insert("hi", opts.copy(target = TargetApp("com.target", null, true, false)))
        assertEquals(InsertResult.Inserted("com.target", Method.SET_TEXT), r)
        assertEquals(1, memory.size)
    }

    @Test
    fun memoryIsClearedWhenTheServiceReconnects() = runTest {
        memory.remember(pkg, Method.PASTE)
        val ins = inserter()
        val n = node("")
        generation = 2 // the service reconnected
        val r = ins.insert("hi", opts)
        assertEquals(InsertResult.Inserted(pkg, Method.SET_TEXT), r)
        assertEquals(0, n.count("paste"))
    }

    @Test
    fun keepInClipboardPutsPasteFirstAndSetsTheClipboardFirst() = runTest {
        val n = node("")
        val r = inserter().insert(dictated, opts.copy(keepInClipboard = true))
        assertEquals(InsertResult.Inserted(pkg, Method.PASTE), r)
        assertEquals(listOf("$dictated " to true), clipboard.writes)
        assertEquals(0, n.count("setText"))
        assertEquals(1, n.count("paste"))
        assertEquals(0, memory.size) // a forced order is no evidence about the app
        assertEquals("keep in clipboard keeps it", 0, clipboard.clears)
    }

    @Test
    fun keepInClipboardFallsBackToSetTextWhenPasteFails() = runTest {
        val n = node("") { pasteResult = false }
        val r = inserter().insert(dictated, opts.copy(keepInClipboard = true))
        assertEquals(InsertResult.Inserted(pkg, Method.SET_TEXT), r)
        assertEquals(listOf("paste"), n.calls.take(1))
        assertEquals("$dictated ", n.appText.toString())
        assertEquals(1, clipboard.writes.size) // set once, up front
    }

    @Test
    fun keepInClipboardWithFailingClipboardNeverPastesStaleContent() = runTest {
        clipboard.succeed = false
        val n = node("")
        val r = inserter().insert(dictated, opts.copy(keepInClipboard = true))
        assertEquals(InsertResult.Inserted(pkg, Method.SET_TEXT), r)
        assertEquals(0, n.count("paste"))
    }

    @Test
    fun everyMethodFailingGivesInsertFailedWithTheTextOnTheClipboard() = runTest {
        node("") { setTextResult = false; pasteResult = false }
        val r = inserter().insert(dictated, opts)
        assertEquals(InsertResult.CopiedOnly(CopyReason.INSERT_FAILED), r)
        assertTrue(clipboard.writes.isNotEmpty())
        assertTrue(clipboard.writes.all { it.second })
        assertEquals("copied-only text is the user's to paste", 0, clipboard.clears)
    }

    @Test
    fun clipboardFailureOnThePastePathIsReported() = runTest {
        clipboard.succeed = false
        val n = node("") { setTextResult = false }
        assertEquals(InsertResult.ClipboardFailed, inserter().insert(dictated, opts))
        assertEquals(0, n.count("paste"))
    }

    @Test
    fun clipboardFailureWhenCopyingOnly() = runTest {
        clipboard.succeed = false
        source.focused = null
        assertEquals(InsertResult.ClipboardFailed, inserter().insert(dictated, opts))
    }

    @Test
    fun fieldsOverTheSizeGuardSkipSetText() = runTest {
        val n = node("x".repeat(NodeSafety.MAX_TEXT_LENGTH + 1))
        val r = inserter().insert(dictated, opts)
        assertEquals(InsertResult.Inserted(pkg, Method.PASTE), r)
        assertEquals(0, n.count("setText"))
    }

    @Test
    fun existingSpansSurviveInTheTextSentToTheApp() = runTest {
        val current = android.text.SpannableString("hello world").apply {
            setSpan(android.text.style.UnderlineSpan(), 6, 11, android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
        val n = node(current) { selStart = 5; selEnd = 5 }
        inserter().insert(",", opts.copy(smartSpacing = false))
        val sent = n.setTextArgs.single() as android.text.Spanned
        assertEquals("hello, world", sent.toString())
        val spans = sent.getSpans(0, sent.length, android.text.style.UnderlineSpan::class.java)
        assertEquals(1, spans.size)
        assertEquals(7, sent.getSpanStart(spans[0]))
        assertEquals(12, sent.getSpanEnd(spans[0]))
    }

    @Test
    fun noLogLineEverContainsTheDictatedTextOrTheFieldContent() = runTest {
        val field = "my private field content"
        val scenarios = listOf<suspend () -> Unit>(
            { node(field); inserter().insert(dictated, opts) },
            { node(field) { setTextResult = false }; inserter().insert(dictated, opts) },
            { node(field) { applyDelayMs = 10_000 }; inserter().insert(dictated, opts) },
            { node(field) { password = true }; inserter().insert(dictated, opts) },
            { node(field) { editable = false }; inserter().insert(dictated, opts) },
            { node(field) { setTextResult = false; pasteResult = false }; inserter().insert(dictated, opts) },
        )
        for (s in scenarios) s()
        assertFalse(log.entries.isEmpty())
        for (e in log.entries) {
            assertFalse(e.msg, e.msg.contains(dictated) || e.msg.contains(field))
            assertFalse(e.t?.message.orEmpty().contains(dictated))
        }
    }
}
