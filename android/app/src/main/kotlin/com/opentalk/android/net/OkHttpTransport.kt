package com.opentalk.android.net

import com.opentalk.android.BuildConfig
import com.opentalk.android.api.HttpBody
import com.opentalk.android.api.HttpException
import com.opentalk.android.api.HttpRequest
import com.opentalk.android.api.HttpResponse
import com.opentalk.android.api.HttpTransport
import com.opentalk.android.util.OtLog
import com.opentalk.android.util.UrlPolicy
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InterruptedIOException
import java.net.SocketTimeoutException
import java.util.Locale
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.Callback
import okhttp3.ConnectionPool
import okhttp3.FormBody
import okhttp3.Headers
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response

/**
 * [HttpTransport] over OkHttp (Package 2).
 *
 * - One shared client; the per-request [HttpRequest.timeoutMs] is an overall call deadline (`callTimeout`, which covers
 *   connect, TLS, upload and download), so the per-read and per-write timeouts are disabled.
 * - `connectTimeout` 10 s; `ConnectionPool(4, 30 s idle)`: a pooled connection idle for longer is evicted, never reused
 *   (a NAT-dropped socket looks alive and would swallow the POST until the whole deadline).
 * - `retryOnConnectionFailure(false)`: a POST is never silently re-sent after a dropped connection.
 * - Redirects are not followed: the API keys travel in headers (`x-api-key`, `x-goog-api-key`) that OkHttp would forward.
 * - The response body is read up to [maxResponseBytes] (32 MiB), more fails the call.
 * - A timeout (`callTimeout`, connect or read) is `HttpException(timeout = true)`; every other failure `timeout = false`.
 */
class OkHttpTransport(
    base: OkHttpClient? = null,
    idleKeepAliveMs: Long = IDLE_KEEP_ALIVE_MS,
    private val maxResponseBytes: Long = MAX_RESPONSE_BYTES,
    private val userAgent: String = USER_AGENT,
) : HttpTransport {
    private val client: OkHttpClient = buildClient(base, idleKeepAliveMs)

    /** The shared client (exposed for tests that assert the configuration). */
    internal val sharedClient: OkHttpClient get() = client

    override suspend fun execute(req: HttpRequest): HttpResponse {
        val call = newCall(req)
        // The body is read on OkHttp's own thread (inside the callback) so that cancelling the coroutine aborts the read too.
        return call.await { response -> response.use { read(it) } }
    }

    override fun prewarm(url: String) {
        val origin = UrlPolicy.originOrNull(url) ?: return
        val request = try {
            Request.Builder().url("$origin/").head().header("User-Agent", userAgent).build()
        } catch (e: IllegalArgumentException) {
            return
        }
        val call = client.newBuilder().callTimeout(PREWARM_TIMEOUT_MS, TimeUnit.MILLISECONDS).build().newCall(request)
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                OtLog.d(TAG, "prewarm failed: ${e.javaClass.simpleName}")
            }

            override fun onResponse(call: Call, response: Response) {
                response.close()
            }
        })
    }

    private fun newCall(req: HttpRequest): Call {
        val timeout = if (req.timeoutMs <= 0) DEFAULT_TIMEOUT_MS else req.timeoutMs
        val request = try {
            val builder = Request.Builder().url(req.url)
            val headers = Headers.Builder()
            req.headers.forEach { (k, v) -> headers.add(k, v) }
            if (req.headers.keys.none { it.equals("User-Agent", ignoreCase = true) }) headers.add("User-Agent", userAgent)
            builder.headers(headers.build())
            val method = req.method.uppercase(Locale.ROOT)
            val body = requestBody(req.body)
            builder.method(method, if (body == null && requiresBody(method)) EMPTY_BODY else body)
            builder.build()
        } catch (e: IllegalArgumentException) {
            // The OkHttp message can quote a header value (an API key): never forward it.
            throw HttpException(false, "invalid request (url or header)")
        }
        // The last line of defence, on the URL as OkHttp parsed it (not as UrlPolicy.parse reads the string): cleartext
        // http is only ever sent to a private host, so keys and dictated audio cannot leave in the clear.
        if (request.url.scheme != "https" && !UrlPolicy.isPrivateHost(request.url.host)) {
            throw HttpException(false, "cleartext request to a non-private host refused")
        }
        return client.newBuilder().callTimeout(timeout, TimeUnit.MILLISECONDS).build().newCall(request)
    }

    private fun requiresBody(method: String) = method == "POST" || method == "PUT" || method == "PATCH"

    private fun requestBody(body: HttpBody?): RequestBody? = when (body) {
        null -> null
        is HttpBody.Bytes -> body.bytes.toRequestBody(body.contentType.toMediaType())
        is HttpBody.Form -> FormBody.Builder().also { b -> body.fields.forEach { (k, v) -> b.add(k, v) } }.build()
        is HttpBody.Multipart -> MultipartBody.Builder().setType(MultipartBody.FORM).also { b ->
            body.parts.forEach { part ->
                when (part) {
                    is HttpBody.Multipart.Part.Text -> b.addFormDataPart(part.name, part.value)
                    is HttpBody.Multipart.Part.File ->
                        b.addFormDataPart(part.name, part.filename, part.bytes.toRequestBody(part.contentType.toMediaType()))
                }
            }
        }.build()
    }

    private fun read(response: Response): HttpResponse {
        val headers = LinkedHashMap<String, String>()
        for (i in 0 until response.headers.size) {
            val name = response.headers.name(i).lowercase(Locale.ROOT)
            // Repeated headers are joined the way HTTP defines it.
            headers[name] = headers[name]?.let { "$it, ${response.headers.value(i)}" } ?: response.headers.value(i)
        }
        val body = response.body
        val declared = body.contentLength()
        if (declared > maxResponseBytes) throw HttpException(false, "response body exceeds the $maxResponseBytes byte limit")
        val out = ByteArrayOutputStream(if (declared in 1..maxResponseBytes) declared.toInt() else 8 * 1024)
        try {
            body.byteStream().use { stream ->
                val buf = ByteArray(64 * 1024)
                var total = 0L
                while (true) {
                    val n = stream.read(buf)
                    if (n < 0) break
                    total += n
                    if (total > maxResponseBytes) throw HttpException(false, "response body exceeds the $maxResponseBytes byte limit")
                    out.write(buf, 0, n)
                }
            }
        } catch (e: IOException) {
            throw mapFailureOf(e)
        }
        return HttpResponse(response.code, headers, out.toByteArray())
    }

    companion object {
        private const val TAG = "OkHttpTransport"
        const val CONNECT_TIMEOUT_MS = 10_000L
        const val MAX_IDLE_CONNECTIONS = 4
        const val IDLE_KEEP_ALIVE_MS = 30_000L
        const val PREWARM_TIMEOUT_MS = 5_000L
        const val DEFAULT_TIMEOUT_MS = 30_000L
        const val MAX_RESPONSE_BYTES = 32L * 1024 * 1024
        val USER_AGENT: String = "OpenTalk/${BuildConfig.VERSION_NAME} (Android)"

        private val EMPTY_BODY: RequestBody = ByteArray(0).toRequestBody(null)

        /** The shared client configuration (see the class comment). [base] lets tests inject interceptors or a dispatcher. */
        internal fun buildClient(base: OkHttpClient?, idleKeepAliveMs: Long): OkHttpClient =
            (base?.newBuilder() ?: OkHttpClient.Builder())
                .connectTimeout(CONNECT_TIMEOUT_MS, TimeUnit.MILLISECONDS)
                .readTimeout(0, TimeUnit.MILLISECONDS)
                .writeTimeout(0, TimeUnit.MILLISECONDS)
                .callTimeout(0, TimeUnit.MILLISECONDS)
                .retryOnConnectionFailure(false)
                .followRedirects(false)
                .followSslRedirects(false)
                .connectionPool(ConnectionPool(MAX_IDLE_CONNECTIONS, idleKeepAliveMs, TimeUnit.MILLISECONDS))
                .build()
    }
}

/** Timeouts (`callTimeout`, connect, read) become `HttpException(timeout = true)`, everything else `timeout = false`. */
internal fun mapFailureOf(e: IOException): HttpException {
    val timeout = e is InterruptedIOException || e is SocketTimeoutException || e.message?.contains("timeout", ignoreCase = true) == true
    return HttpException(timeout, if (timeout) "timeout" else "${e.javaClass.simpleName}: ${e.message.orEmpty()}")
}

private suspend fun Call.await(transform: (Response) -> HttpResponse): HttpResponse = suspendCancellableCoroutine { cont ->
    cont.invokeOnCancellation { cancel() }
    enqueue(object : Callback {
        override fun onResponse(call: Call, response: Response) {
            val result = try {
                transform(response)
            } catch (e: Exception) {
                response.close()
                if (!cont.isCancelled) cont.resumeWithException(e)
                return
            }
            if (!cont.isCancelled) cont.resume(result)
        }

        override fun onFailure(call: Call, e: IOException) {
            if (!cont.isCancelled) cont.resumeWithException(mapFailureOf(e))
        }
    })
}
