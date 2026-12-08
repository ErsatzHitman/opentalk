package com.opentalk.android.llm

import com.opentalk.android.api.HttpException
import com.opentalk.android.model.LlmError
import com.opentalk.android.model.LlmException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class LlmErrorsTest {
    private val key = "sk-test-key-12345"

    @Test
    fun detailPrefersErrorMessage() {
        assertEquals("boom", LlmErrors.errorDetail("""{"error":{"message":"boom","code":1}}""", key))
        assertEquals("plain string", LlmErrors.errorDetail("""{"error":"plain string"}""", key))
    }

    @Test
    fun detailFallsBackToTheRawBody() {
        assertEquals("upstream gateway down", LlmErrors.errorDetail("upstream gateway down", key))
        assertEquals("""{"message":"x"}""", LlmErrors.errorDetail("""{"message":"x"}""", key))
        assertEquals("""{"error":null}""", LlmErrors.errorDetail("""{"error":null}""", key))
        assertEquals("", LlmErrors.errorDetail("", key))
    }

    @Test
    fun detailCollapsesWhitespaceAndRedactsTheKey() {
        val body = "{\"error\":{\"message\":\"bad   key\\n  $key \\t was rejected\"}}"
        assertEquals("bad key [redacted] was rejected", LlmErrors.errorDetail(body, key))
        // a key shorter than 8 chars is not redacted
        assertEquals("abc is bad", LlmErrors.errorDetail("""{"error":"abc is bad"}""", "abc"))
        assertEquals("abcdefgh and [redacted]", LlmErrors.errorDetail("abcdefgh and $key", key))
    }

    @Test
    fun detailIsCutTo300CharactersPlusEllipsis() {
        val long = "x".repeat(450)
        val d = LlmErrors.errorDetail("""{"error":{"message":"$long"}}""", key)
        assertEquals(301, d.length)
        assertTrue(d.endsWith("…"))
        assertEquals("x".repeat(300), d.dropLast(1))
        // exactly 300 is kept whole
        assertEquals("y".repeat(300), LlmErrors.errorDetail("y".repeat(300), key))
    }

    @Test
    fun cutDoesNotSplitASurrogatePair() {
        val s = "😀".repeat(310)
        val d = LlmErrors.errorDetail(s, key)
        assertEquals(300 * 2 + 1, d.length)
        assertTrue(d.endsWith("…"))
    }

    @Test
    fun embeddedErrorStatus() {
        fun e(json: String) = LlmErrors.embedded(Json.parseToJsonElement(json).jsonObject, key)
        assertNull(e("""{"choices":[]}"""))
        assertNull(e("""{"error":null}"""))
        assertEquals(LlmError.Http(429, "slow down"), e("""{"error":{"code":429,"message":"slow down"}}"""))
        assertEquals(502, (e("""{"error":{"code":99,"message":"m"}}""") as LlmError.Http).status)
        assertEquals(502, (e("""{"error":{"code":600,"message":"m"}}""") as LlmError.Http).status)
        assertEquals(502, (e("""{"error":{"code":"rate_limit","message":"m"}}""") as LlmError.Http).status)
        assertEquals(502, (e("""{"error":{"message":"m"}}""") as LlmError.Http).status)
        assertEquals(LlmError.Http(502, "oops"), e("""{"error":"oops"}"""))
    }

    @Test
    fun transportFailures() {
        assertEquals(LlmError.Timeout, LlmErrors.transport(HttpException(true, "timeout"), key))
        assertEquals(LlmError.Network("connect failed"), LlmErrors.transport(HttpException(false, "connect failed"), key))
        assertEquals(LlmError.Network("auth [redacted] x"), LlmErrors.transport(HttpException(false, "auth $key x"), key))
    }

    @Test
    fun bodyParsing() {
        assertEquals("v", LlmErrors.parseBody("""{"a":"v"}""")["a"].toString().trim('"'))
        for (bad in listOf("not json", "", "[1,2]", "\"s\"", "null")) {
            try {
                LlmErrors.parseBody(bad)
                fail("accepted: $bad")
            } catch (e: LlmException) {
                assertTrue(bad, e.error is LlmError.InvalidOutput)
            }
        }
        assertEquals("empty completion (length)", (LlmErrors.emptyCompletion("length")).message)
        assertEquals("empty completion (no text in response)", (LlmErrors.emptyCompletion(null)).message)
        assertFalse(LlmErrors.redact("hello", "short").contains("redacted"))
    }
}
