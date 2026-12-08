package com.opentalk.android.net

import com.opentalk.android.api.HttpBody
import com.opentalk.android.api.HttpException
import com.opentalk.android.api.HttpRequest
import com.opentalk.android.api.HttpResponse
import java.io.IOException
import java.io.InterruptedIOException
import java.net.SocketTimeoutException
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.SocketEffect
import okhttp3.Dispatcher
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class OkHttpTransportTest {
    private lateinit var server: MockWebServer
    private val transports = mutableListOf<OkHttpTransport>()

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
    }

    @After
    fun tearDown() {
        transports.forEach {
            it.sharedClient.dispatcher.executorService.shutdown()
            it.sharedClient.connectionPool.evictAll()
        }
        server.close()
    }

    private fun url(path: String = "/") = "http://localhost:${server.port}$path"

    private fun transport(
        base: OkHttpClient? = null,
        idleKeepAliveMs: Long = OkHttpTransport.IDLE_KEEP_ALIVE_MS,
        maxResponseBytes: Long = OkHttpTransport.MAX_RESPONSE_BYTES,
    ) = OkHttpTransport(base, idleKeepAliveMs, maxResponseBytes).also { transports += it }

    private fun exec(t: OkHttpTransport, req: HttpRequest): HttpResponse = runBlocking { t.execute(req) }

    private fun failure(t: OkHttpTransport, req: HttpRequest): HttpException = try {
        exec(t, req)
        throw AssertionError("expected an HttpException")
    } catch (e: HttpException) {
        e
    }

    private fun ok(body: String = "ok") = MockResponse.Builder().code(200).body(body).build()

    // ---- ordinary requests --------------------------------------------------------------------------------------

    @Test
    fun multipartPostGoesOutAsMultipartFormData() {
        server.enqueue(MockResponse.Builder().code(200).addHeader("Content-Type", "application/json").addHeader("X-Request-Id", "req_1").body("""{"text":"hi"}""").build())
        val body = HttpBody.Multipart(
            listOf(
                HttpBody.Multipart.Part.File("file", "audio.wav", "audio/wav", byteArrayOf(1, 2, 3, 4)),
                HttpBody.Multipart.Part.Text("model", "whisper-1"),
            ),
        )
        val resp = exec(transport(), HttpRequest("POST", url("/v1/audio/transcriptions"), mapOf("Authorization" to "Bearer k-123"), body))
        assertEquals(200, resp.status)
        assertEquals("""{"text":"hi"}""", resp.text)
        assertEquals("application/json", resp.headers["content-type"])
        assertEquals("response header keys are lower-case", "req_1", resp.headers["x-request-id"])

        val r = server.takeRequest(5, TimeUnit.SECONDS)!!
        assertEquals("POST", r.method)
        assertEquals("/v1/audio/transcriptions", r.target)
        assertEquals("Bearer k-123", r.headers["Authorization"])
        assertEquals(OkHttpTransport.USER_AGENT, r.headers["User-Agent"])
        assertTrue(r.headers["Content-Type"]!!.startsWith("multipart/form-data; boundary="))
        val text = r.body!!.utf8()
        assertTrue(text.contains("""name="file"; filename="audio.wav""""))
        assertTrue(text.contains("Content-Type: audio/wav"))
        assertTrue(text.contains("name=\"model\""))
        assertTrue(text.contains("whisper-1"))
    }

    @Test
    fun jsonBytesKeepTheExactContentType() {
        server.enqueue(ok())
        exec(transport(), HttpRequest("POST", url("/x"), body = HttpBody.Bytes("application/json", """{"a":1}""".toByteArray())))
        val r = server.takeRequest(5, TimeUnit.SECONDS)!!
        assertEquals("application/json", r.headers["Content-Type"])
        assertEquals("""{"a":1}""", r.body!!.utf8())
        assertEquals("7", r.headers["Content-Length"])
    }

    @Test
    fun octetStreamBytesAreSentVerbatim() {
        server.enqueue(ok())
        val payload = ByteArray(5000) { (it % 251).toByte() }
        exec(transport(), HttpRequest("POST", url("/rec"), body = HttpBody.Bytes("application/octet-stream", payload)))
        val r = server.takeRequest(5, TimeUnit.SECONDS)!!
        assertEquals("application/octet-stream", r.headers["Content-Type"])
        assertEquals(payload.toList(), r.body!!.toByteArray().toList())
    }

    @Test
    fun formBodyIsUrlEncoded() {
        server.enqueue(ok())
        val form = HttpBody.Form(listOf("grant_type" to "client_credentials", "client_id" to "a&b", "scope" to "openid"))
        exec(transport(), HttpRequest("POST", url("/token"), body = form))
        val r = server.takeRequest(5, TimeUnit.SECONDS)!!
        assertEquals("application/x-www-form-urlencoded", r.headers["Content-Type"])
        assertEquals("grant_type=client_credentials&client_id=a%26b&scope=openid", r.body!!.utf8())
    }

    @Test
    fun aPostWithoutABodyIsSentWithAnEmptyOne() {
        server.enqueue(ok())
        exec(transport(), HttpRequest("POST", url("/empty")))
        val r = server.takeRequest(5, TimeUnit.SECONDS)!!
        assertEquals("POST", r.method)
        assertEquals("0", r.headers["Content-Length"])
        assertEquals(0L, r.bodySize)
    }

    @Test
    fun deleteAndHeadWork() {
        server.enqueue(MockResponse.Builder().code(204).build())
        server.enqueue(MockResponse.Builder().code(200).addHeader("X-Probe", "1").build())
        val t = transport()
        assertEquals(204, exec(t, HttpRequest("DELETE", url("/v2/interactions/1"), mapOf("Tenant-Name" to "acme"))).status)
        val head = exec(t, HttpRequest("HEAD", url("/")))
        assertEquals(200, head.status)
        assertEquals(0, head.body.size)
        val delete = server.takeRequest(5, TimeUnit.SECONDS)!!
        assertEquals("DELETE", delete.method)
        assertEquals("acme", delete.headers["Tenant-Name"])
        assertEquals("HEAD", server.takeRequest(5, TimeUnit.SECONDS)!!.method)
    }

    @Test
    fun aCallerSuppliedUserAgentIsKept() {
        server.enqueue(ok())
        exec(transport(), HttpRequest("POST", url("/"), mapOf("user-agent" to "custom/1"), HttpBody.Bytes("text/plain", ByteArray(1))))
        assertEquals("custom/1", server.takeRequest(5, TimeUnit.SECONDS)!!.headers["User-Agent"])
    }

    @Test
    fun non2xxIsReturnedNotThrown() {
        server.enqueue(MockResponse.Builder().code(401).addHeader("X-Request-Id", "r9").body("""{"error":"nope"}""").build())
        server.enqueue(MockResponse.Builder().code(503).build())
        val t = transport()
        val a = exec(t, HttpRequest("POST", url("/a"), body = HttpBody.Bytes("text/plain", ByteArray(1))))
        assertEquals(401, a.status)
        assertEquals("""{"error":"nope"}""", a.text)
        assertEquals("r9", a.headers["x-request-id"])
        assertEquals(503, exec(t, HttpRequest("POST", url("/b"), body = HttpBody.Bytes("text/plain", ByteArray(1)))).status)
    }

    @Test
    fun repeatedResponseHeadersAreJoined() {
        server.enqueue(MockResponse.Builder().code(200).addHeader("X-A", "1").addHeader("X-A", "2").build())
        assertEquals("1, 2", exec(transport(), HttpRequest("DELETE", url("/"))).headers["x-a"])
    }

    @Test
    fun redirectsAreNotFollowedSoKeysNeverLeaveTheOrigin() {
        server.enqueue(MockResponse.Builder().code(302).addHeader("Location", "http://localhost:${server.port}/elsewhere").build())
        server.enqueue(ok("final"))
        val resp = exec(transport(), HttpRequest("POST", url("/start"), mapOf("x-api-key" to "k"), HttpBody.Bytes("text/plain", ByteArray(1))))
        assertEquals(302, resp.status)
        assertEquals(1, server.requestCount)
    }

    // ---- deadlines ----------------------------------------------------------------------------------------------

    @Test
    fun callTimeoutIsTheOverallDeadlineForSlowHeaders() {
        server.enqueue(MockResponse.Builder().code(200).body("late").headersDelay(3, TimeUnit.SECONDS).build())
        val start = System.nanoTime()
        val e = failure(transport(), HttpRequest("DELETE", url("/"), timeoutMs = 400))
        assertTrue("timeout flag", e.timeout)
        assertTrue("fails at the deadline, not after the delay", elapsedMs(start) < 2_500)
    }

    @Test
    fun callTimeoutCoversTheBodyDownloadToo() {
        server.enqueue(MockResponse.Builder().code(200).body("a body that trickles in").bodyDelay(3, TimeUnit.SECONDS).build())
        val start = System.nanoTime()
        val e = failure(transport(), HttpRequest("DELETE", url("/"), timeoutMs = 400))
        assertTrue(e.timeout)
        assertTrue(elapsedMs(start) < 2_500)
    }

    @Test
    fun aFastResponseWithinTheDeadlineSucceeds() {
        server.enqueue(MockResponse.Builder().code(200).body("quick").headersDelay(100, TimeUnit.MILLISECONDS).build())
        assertEquals("quick", exec(transport(), HttpRequest("DELETE", url("/"), timeoutMs = 5_000)).text)
    }

    @Test
    fun theClientConfigurationMatchesThePlan() {
        val c = transport().sharedClient
        assertEquals(10_000, c.connectTimeoutMillis)
        assertEquals("the per-request callTimeout is the deadline", 0, c.readTimeoutMillis)
        assertEquals(0, c.writeTimeoutMillis)
        assertFalse(c.retryOnConnectionFailure)
        assertFalse(c.followRedirects)
        assertFalse(c.followSslRedirects)
        assertEquals(10_000L, OkHttpTransport.CONNECT_TIMEOUT_MS)
        assertEquals(4, OkHttpTransport.MAX_IDLE_CONNECTIONS)
        assertEquals(30_000L, OkHttpTransport.IDLE_KEEP_ALIVE_MS)
        assertEquals(32L * 1024 * 1024, OkHttpTransport.MAX_RESPONSE_BYTES)
        assertEquals(5_000L, OkHttpTransport.PREWARM_TIMEOUT_MS)
    }

    @Test
    fun aBaseClientCannotWeakenTheMandatorySettings() {
        val base = OkHttpClient.Builder().retryOnConnectionFailure(true).followRedirects(true).connectTimeout(60, TimeUnit.SECONDS).build()
        val c = transport(base).sharedClient
        assertFalse(c.retryOnConnectionFailure)
        assertFalse(c.followRedirects)
        assertEquals(10_000, c.connectTimeoutMillis)
    }

    // ---- no retry / connection pool ----------------------------------------------------------------------------------

    @Test
    fun aPostIsNeverRetriedAfterTheConnectionDrops() {
        server.enqueue(MockResponse.Builder().code(200).body("never").onResponseStart(SocketEffect.CloseSocket()).build())
        server.enqueue(ok("second"))
        val e = failure(transport(), HttpRequest("POST", url("/once"), body = HttpBody.Bytes("application/octet-stream", ByteArray(100))))
        assertFalse("a dropped connection is not a timeout", e.timeout)
        Thread.sleep(300)
        assertEquals("the request reached the server exactly once", 1, server.requestCount)
    }

    @Test
    fun aDroppedPooledConnectionIsNotSilentlyRetriedEither() {
        val t = transport()
        server.enqueue(ok("first"))
        server.enqueue(MockResponse.Builder().code(200).body("x").onResponseStart(SocketEffect.CloseSocket()).build())
        server.enqueue(ok("third"))
        assertEquals("first", exec(t, HttpRequest("DELETE", url("/"))).text)
        failure(t, HttpRequest("POST", url("/"), body = HttpBody.Bytes("text/plain", ByteArray(1))))
        Thread.sleep(300)
        assertEquals(2, server.requestCount)
    }

    @Test
    fun anIdleConnectionIsReusedWhileItIsFresh() {
        server.enqueue(ok("1"))
        server.enqueue(ok("2"))
        val t = transport()
        exec(t, HttpRequest("DELETE", url("/a")))
        exec(t, HttpRequest("DELETE", url("/b")))
        val first = server.takeRequest(5, TimeUnit.SECONDS)!!
        val second = server.takeRequest(5, TimeUnit.SECONDS)!!
        assertEquals("keep-alive reuses the socket", first.connectionIndex, second.connectionIndex)
        assertEquals(1, second.exchangeIndex)
    }

    @Test
    fun aConnectionIdleLongerThanTheKeepAliveIsNeverReused() {
        server.enqueue(ok("1"))
        server.enqueue(ok("2"))
        val t = transport(idleKeepAliveMs = 250)
        exec(t, HttpRequest("DELETE", url("/a")))
        Thread.sleep(900)
        exec(t, HttpRequest("DELETE", url("/b")))
        val first = server.takeRequest(5, TimeUnit.SECONDS)!!
        val second = server.takeRequest(5, TimeUnit.SECONDS)!!
        assertNotEquals("the evicted connection was not reused", first.connectionIndex, second.connectionIndex)
        assertEquals(0, second.exchangeIndex)
    }

    @Test
    fun theIdlePoolHoldsAtMostFourConnections() {
        val dispatcher = Dispatcher().apply {
            maxRequests = 64
            maxRequestsPerHost = 16
        }
        val t = transport(OkHttpClient.Builder().dispatcher(dispatcher).build())
        repeat(8) { server.enqueue(MockResponse.Builder().code(200).body("ok").headersDelay(600, TimeUnit.MILLISECONDS).build()) }
        runBlocking {
            (1..8).map { async(Dispatchers.IO) { t.execute(HttpRequest("DELETE", url("/c$it"))) } }.awaitAll()
        }
        val pool = t.sharedClient.connectionPool
        var count = pool.connectionCount()
        val deadline = System.nanoTime() + 5_000_000_000L
        while (count > 4 && System.nanoTime() < deadline) {
            Thread.sleep(50)
            count = pool.connectionCount()
        }
        assertEquals("trimmed to the 4 idle connections of the pool", 4, count)
        Thread.sleep(200)
        assertEquals(4, pool.connectionCount())
    }

    // ---- prewarm ------------------------------------------------------------------------------------------------

    @Test
    fun prewarmIsAHeadToTheOriginRoot() {
        server.enqueue(MockResponse.Builder().code(200).build())
        transport().prewarm(url("/v1/audio/transcriptions?x=1"))
        val r = server.takeRequest(5, TimeUnit.SECONDS)
        assertNotNull("prewarm request arrived", r)
        assertEquals("HEAD", r!!.method)
        assertEquals("/", r.target)
        assertEquals(OkHttpTransport.USER_AGENT, r.headers["User-Agent"])
    }

    @Test
    fun prewarmIgnoresFailuresAndRejectedUrls() {
        val t = transport()
        t.prewarm("not a url")
        t.prewarm("http://stt.example.com") // cleartext to a public host is refused by UrlPolicy: nothing is sent
        t.prewarm("")
        server.close()
        t.prewarm(url("/")) // connection refused: logged, never thrown
        Thread.sleep(200)
    }

    // ---- response cap -------------------------------------------------------------------------------------------

    @Test
    fun aBodyOverTheCapIsRejectedByItsDeclaredLength() {
        server.enqueue(ok("x".repeat(2000)))
        val e = failure(transport(maxResponseBytes = 1000), HttpRequest("DELETE", url("/")))
        assertFalse(e.timeout)
        assertTrue(e.message!!, e.message!!.contains("exceeds the 1000 byte limit"))
    }

    @Test
    fun aChunkedBodyOverTheCapIsCutOffWhileReading() {
        server.enqueue(MockResponse.Builder().code(200).chunkedBody("y".repeat(5000), 512).build())
        val e = failure(transport(maxResponseBytes = 1000), HttpRequest("DELETE", url("/")))
        assertTrue(e.message!!, e.message!!.contains("exceeds the 1000 byte limit"))
    }

    @Test
    fun aBodyExactlyAtTheCapIsAccepted() {
        server.enqueue(ok("z".repeat(1000)))
        assertEquals(1000, exec(transport(maxResponseBytes = 1000), HttpRequest("DELETE", url("/"))).body.size)
        server.enqueue(MockResponse.Builder().code(200).chunkedBody("w".repeat(1000), 100).build())
        assertEquals(1000, exec(transport(maxResponseBytes = 1000), HttpRequest("DELETE", url("/"))).body.size)
    }

    @Test
    fun the32MiBCapRejectsADeclaredOversizeBodyWithoutDownloadingIt() {
        server.enqueue(MockResponse.Builder().code(200).body("").setHeader("Content-Length", (32L * 1024 * 1024 + 1).toString()).build())
        val e = failure(transport(), HttpRequest("DELETE", url("/")))
        assertFalse(e.timeout)
        assertTrue(e.message!!, e.message!!.contains("exceeds the 33554432 byte limit"))
    }

    // ---- failures -----------------------------------------------------------------------------------------------

    @Test
    fun anInvalidHeaderOrUrlNeverEchoesTheKey() {
        val t = transport()
        val badHeader = failure(t, HttpRequest("POST", url("/"), mapOf("Authorization" to "Bearer sk-secret-123\nX-Evil: 1")))
        assertFalse(badHeader.timeout)
        assertEquals("invalid request (url or header)", badHeader.message)
        val badUrl = failure(t, HttpRequest("POST", "not a url sk-secret-123"))
        assertEquals("invalid request (url or header)", badUrl.message)
        assertEquals("nothing was sent", 0, server.requestCount)
    }

    @Test
    fun cleartextToAPublicHostIsRefusedByTheTransportItselfEvenWhenTheUrlLooksPrivate() {
        val t = transport()
        val bs = 92.toChar()
        for (u in listOf("http://evil.example.com/v1", "http://evil.example.com" + bs + "@10.0.0.5/v1", "http://8.8.8.8:8080/")) {
            val e = failure(t, HttpRequest("POST", u, timeoutMs = 1_000))
            assertFalse(u, e.timeout)
            assertEquals(u, "cleartext request to a non-private host refused", e.message)
        }
        assertEquals("nothing was sent", 0, server.requestCount)
    }

    @Test
    fun connectionRefusedIsAnUnreachableFailureNotATimeout() {
        val dead = url("/")
        server.close()
        val e = failure(transport(), HttpRequest("DELETE", dead, timeoutMs = 5_000))
        assertFalse(e.timeout)
    }

    @Test
    fun cancellingTheCoroutineAbortsTheCall() {
        server.enqueue(MockResponse.Builder().code(200).body("slow").headersDelay(10, TimeUnit.SECONDS).build())
        val t = transport()
        val start = System.nanoTime()
        runBlocking {
            val job = launch(Dispatchers.IO) { t.execute(HttpRequest("DELETE", url("/"), timeoutMs = 60_000)) }
            assertNotNull("the server saw the request", server.takeRequest(5, TimeUnit.SECONDS))
            job.cancelAndJoin()
            assertTrue(job.isCancelled)
            delay(50)
            assertEquals("the in-flight call was cancelled", 0, t.sharedClient.dispatcher.runningCallsCount())
        }
        assertTrue(elapsedMs(start) < 5_000)
    }

    @Test
    fun failuresAreMappedToTimeoutOrNot() {
        assertTrue(mapFailureOf(SocketTimeoutException("Read timed out")).timeout)
        assertTrue(mapFailureOf(InterruptedIOException("timeout")).timeout)
        assertTrue(mapFailureOf(IOException("connect timeout")).timeout)
        val other = mapFailureOf(IOException("Connection reset"))
        assertFalse(other.timeout)
        assertEquals("IOException: Connection reset", other.message)
    }

    private fun elapsedMs(startNanos: Long) = (System.nanoTime() - startNanos) / 1_000_000
}
