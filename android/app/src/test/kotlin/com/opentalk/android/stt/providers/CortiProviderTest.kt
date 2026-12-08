package com.opentalk.android.stt.providers

import com.opentalk.android.api.HttpBody
import com.opentalk.android.api.HttpRequest
import com.opentalk.android.api.HttpResponse
import com.opentalk.android.model.OtConfig
import com.opentalk.android.model.SttErrorCode
import com.opentalk.android.model.SttException
import com.opentalk.android.stt.SttTestSupport
import com.opentalk.android.stt.SttTestSupport.opts
import com.opentalk.android.testing.FakeHttpTransport
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CortiProviderTest {
    private val wav = SttTestSupport.wav
    private val cfg = OtConfig()
    private val creds = SttTestSupport.creds(
        "client-id-1",
        mapOf("client_secret" to "client-secret-xyz", "environment" to "eu", "tenant" to "acme-1"),
    )

    private fun json(body: String) = FakeHttpTransport.json(200, body)

    /** The 4-call script of a successful dictation, plus the DELETE answer. */
    private fun scripted(http: FakeHttpTransport, transcripts: String = """{"transcripts":[{"text":"Hello"},{"text":"world."}]}""") = http
        .enqueue(json("""{"access_token":"tok-abc","expires_in":300}"""))
        .enqueue(json("""{"interactionId":"int-1"}"""))
        .enqueue(json("""{"recordingId":"rec-1"}"""))
        .enqueue(json(transcripts))
        .enqueue(HttpResponse(204, emptyMap(), ByteArray(0)))

    private fun provider(http: FakeHttpTransport, now: () -> Long = { 0L }) =
        CortiProvider(http, CoroutineScope(Dispatchers.Unconfined), now) { "uuid-1" }

    @Test
    fun theFourCallFlowAndTheCleanupDelete() {
        val http = scripted(FakeHttpTransport())
        val t = runBlocking { provider(http).transcribe(wav, opts("corti-transcribe", "de-DE"), creds, cfg) }
        assertEquals("Hello world.", t.text)
        assertEquals("corti", t.provider)
        assertEquals(5, http.requests.size)

        val token = http.requests[0]
        assertEquals("POST", token.method)
        assertEquals("https://auth.eu.corti.app/realms/acme-1/protocol/openid-connect/token", token.url)
        assertTrue(token.headers.isEmpty())
        assertEquals(12_000L, token.timeoutMs)
        assertEquals(
            listOf("grant_type" to "client_credentials", "client_id" to "client-id-1", "client_secret" to "client-secret-xyz", "scope" to "openid"),
            (token.body as HttpBody.Form).fields,
        )

        val auth = mapOf("Authorization" to "Bearer tok-abc", "Tenant-Name" to "acme-1")
        val create = http.requests[1]
        assertEquals("POST", create.method)
        assertEquals("https://api.eu.corti.app/v2/interactions/", create.url)
        assertEquals(auth, create.headers)
        assertEquals(
            """{"encounter":{"identifier":"opentalk-uuid-1","status":"completed","type":"consultation"}}""",
            SttTestSupport.jsonBody(create),
        )

        val rec = http.requests[2]
        assertEquals("https://api.eu.corti.app/v2/interactions/int-1/recordings/", rec.url)
        assertEquals(auth, rec.headers)
        val recBody = rec.body as HttpBody.Bytes
        assertEquals("application/octet-stream", recBody.contentType)
        assertArrayEquals(wav, recBody.bytes)

        val tr = http.requests[3]
        assertEquals("https://api.eu.corti.app/v2/interactions/int-1/transcripts/", tr.url)
        assertEquals(auth, tr.headers)
        assertEquals("""{"recordingId":"rec-1","primaryLanguage":"de","isDictation":true}""", SttTestSupport.jsonBody(tr))

        val del: HttpRequest = http.requests[4]
        assertEquals("DELETE", del.method)
        assertEquals("https://api.eu.corti.app/v2/interactions/int-1", del.url)
        assertEquals(auth, del.headers)
        assertNull(del.body)
        assertEquals(10_000L, del.timeoutMs)
    }

    @Test
    fun defaultsAndAutoLanguage() {
        val http = scripted(FakeHttpTransport())
        runBlocking {
            provider(http).transcribe(wav, opts("m", "auto"), SttTestSupport.creds("id-1", mapOf("client_secret" to "secret-1")), cfg)
        }
        assertEquals("https://auth.us.corti.app/realms/base/protocol/openid-connect/token", http.requests[0].url)
        assertEquals("https://api.us.corti.app/v2/interactions/", http.requests[1].url)
        assertEquals("Base", "base", http.requests[1].headers["Tenant-Name"])
        assertTrue(SttTestSupport.jsonBody(http.requests[3]).contains(""""primaryLanguage":"en""""))
    }

    @Test
    fun theTokenIsCachedUntilItsLifetimeMinusThirtySeconds() {
        var t = 0L
        val http = FakeHttpTransport()
        val p = provider(http) { t }
        fun tokenCalls() = http.requests.count { it.url.endsWith("/token") }

        scripted(http)
        runBlocking { p.transcribe(wav, opts("m"), creds, cfg) }
        assertEquals(1, tokenCalls())

        // 300 s lifetime - 30 s margin = 270 s: one millisecond before that the cached token is used
        http.requests.clear()
        t = 269_999
        http.enqueue(json("""{"interactionId":"int-2"}"""))
            .enqueue(json("""{"recordingId":"rec-2"}"""))
            .enqueue(json("""{"transcripts":[{"text":"again"}]}"""))
            .enqueue(HttpResponse(204, emptyMap(), ByteArray(0)))
        assertEquals("again", runBlocking { p.transcribe(wav, opts("m"), creds, cfg) }.text)
        assertEquals(0, tokenCalls())
        assertEquals("Bearer tok-abc", http.requests[0].headers["Authorization"])

        // at 270 s the token is refreshed (and the new one honours its own expires_in)
        http.requests.clear()
        t = 270_000
        http.enqueue(json("""{"access_token":"tok-2","expires_in":60}"""))
            .enqueue(json("""{"interactionId":"int-3"}"""))
            .enqueue(json("""{"recordingId":"rec-3"}"""))
            .enqueue(json("""{"transcripts":[{"text":"third"}]}"""))
            .enqueue(HttpResponse(204, emptyMap(), ByteArray(0)))
        runBlocking { p.transcribe(wav, opts("m"), creds, cfg) }
        assertEquals(1, tokenCalls())
        assertEquals("Bearer tok-2", http.requests[1].headers["Authorization"])
    }

    @Test
    fun editedCredentialsReauthenticate() {
        val http = FakeHttpTransport()
        val p = provider(http)
        scripted(http)
        runBlocking { p.transcribe(wav, opts("m"), creds, cfg) }
        http.requests.clear()
        scripted(http)
        val other = SttTestSupport.creds("client-id-1", mapOf("client_secret" to "a-different-secret", "environment" to "eu", "tenant" to "acme-1"))
        runBlocking { p.transcribe(wav, opts("m"), other, cfg) }
        assertEquals(1, http.requests.count { it.url.endsWith("/token") })
    }

    @Test
    fun theInteractionIsDeletedEvenWhenTheTranscriptFails() {
        val http = FakeHttpTransport()
            .enqueue(json("""{"access_token":"tok-0123456789"}"""))
            .enqueue(json("""{"interactionId":"int-1"}"""))
            .enqueue(json("""{"recordingId":"rec-1"}"""))
            .enqueue(FakeHttpTransport.json(500, """{"error":"boom client-secret-xyz tok-0123456789"}"""))
            .enqueue(HttpResponse(204, emptyMap(), ByteArray(0)))
        val e = try {
            runBlocking { provider(http).transcribe(wav, opts("m"), creds, cfg) }
            throw AssertionError("expected failure")
        } catch (e: SttException) {
            e
        }
        assertEquals(SttErrorCode.UNAVAILABLE, e.code)
        assertEquals("Corti is having problems right now. Try again shortly.", e.userMessage)
        assertFalse(e.detail, e.detail.contains("client-secret-xyz") || e.detail.contains("tok-0123456789"))
        assertEquals("DELETE", http.requests.last().method)
        assertEquals(5, http.requests.size)
    }

    @Test
    fun aFailingDeleteIsIgnored() {
        val http = FakeHttpTransport()
            .enqueue(json("""{"access_token":"tok-abc"}"""))
            .enqueue(json("""{"interactionId":"int-1"}"""))
            .enqueue(json("""{"recordingId":"rec-1"}"""))
            .enqueue(json("""{"transcripts":[{"text":"ok"}]}"""))
            .enqueueFailure(false, "network")
        assertEquals("ok", runBlocking { provider(http).transcribe(wav, opts("m"), creds, cfg) }.text)
    }

    @Test
    fun authFailureOfTheTokenCallAndMissingFields() {
        fun fail(vararg responses: HttpResponse): SttException {
            val http = FakeHttpTransport()
            responses.forEach { http.enqueue(it) }
            return try {
                runBlocking { provider(http).transcribe(wav, opts("m"), creds, cfg) }
                throw AssertionError("expected failure")
            } catch (e: SttException) {
                e
            }
        }
        val denied = fail(FakeHttpTransport.json(401, """{"error":"invalid_client"}"""))
        assertEquals(SttErrorCode.AUTH_FAILED, denied.code)
        assertEquals("Corti rejected your API key.", denied.userMessage)
        val noToken = fail(json("{}"))
        assertEquals(SttErrorCode.AUTH_FAILED, noToken.code)
        assertEquals("Corti authentication failed: no access token in response", noToken.userMessage)
        val noInteraction = fail(json("""{"access_token":"t"}"""), json("{}"))
        assertEquals("Corti returned an unexpected response.", noInteraction.userMessage)
        assertEquals("no `interactionId` (keys: )", noInteraction.detail)
    }

    @Test
    fun anAuthFailureOnTheApiForgetsTheCachedToken() {
        val http = FakeHttpTransport()
        val p = provider(http)
        http.enqueue(json("""{"access_token":"tok-old"}"""))
            .enqueue(FakeHttpTransport.json(401, "expired"))
        try {
            runBlocking { p.transcribe(wav, opts("m"), creds, cfg) }
            throw AssertionError("expected failure")
        } catch (e: SttException) {
            assertEquals(SttErrorCode.AUTH_FAILED, e.code)
        }
        http.requests.clear()
        scripted(http)
        runBlocking { p.transcribe(wav, opts("m"), creds, cfg) }
        assertEquals("a new token is requested", 1, http.requests.count { it.url.endsWith("/token") })
    }

    @Test
    fun targetValidation() {
        val us = CortiProvider.resolveTarget(null, null)
        assertEquals("https://api.us.corti.app/v2", us.api)
        assertEquals("https://auth.us.corti.app/realms/base/protocol/openid-connect/token", us.tokenUrl)
        assertEquals("https://api.eu.corti.app/v2", CortiProvider.resolveTarget("EU", "a_b-C9").api)
        for ((env, tenant) in listOf("mars" to "base", "us" to "bad tenant", "us" to "a/b", "us" to "té")) {
            val e = try {
                CortiProvider.resolveTarget(env, tenant)
                null
            } catch (e: SttException) {
                e
            }
            assertEquals("$env/$tenant", SttErrorCode.BAD_REQUEST, e!!.code)
        }
        assertEquals("https://api.eu.corti.app/v2", CortiProvider.prewarmUrl(" eu ", " acme "))
        assertEquals("https://api.us.corti.app/v2", CortiProvider.prewarmUrl("", ""))
        assertNull(CortiProvider.prewarmUrl("mars", "base"))
    }

    @Test
    fun theClientSecretIsRequired() {
        val http = FakeHttpTransport()
        val e = try {
            runBlocking { provider(http).transcribe(wav, opts("m"), SttTestSupport.creds("id-1"), cfg) }
            throw AssertionError("expected failure")
        } catch (e: SttException) {
            e
        }
        assertEquals(SttErrorCode.NOT_CONFIGURED, e.code)
        assertTrue(http.requests.isEmpty())
    }
}
