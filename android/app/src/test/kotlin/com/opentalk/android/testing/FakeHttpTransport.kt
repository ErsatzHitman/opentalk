package com.opentalk.android.testing

import com.opentalk.android.api.HttpException
import com.opentalk.android.api.HttpRequest
import com.opentalk.android.api.HttpResponse
import com.opentalk.android.api.HttpTransport

/** Captures every [HttpRequest] and answers from a script (FIFO) or a default handler. */
class FakeHttpTransport : HttpTransport {
    val requests = mutableListOf<HttpRequest>()
    val prewarmed = mutableListOf<String>()
    private val script = ArrayDeque<(HttpRequest) -> HttpResponse>()

    /** Used when the script is empty. */
    var default: (HttpRequest) -> HttpResponse = { json(200, "{}") }

    fun enqueue(response: HttpResponse) = apply { script.addLast { response } }

    fun enqueue(handler: (HttpRequest) -> HttpResponse) = apply { script.addLast(handler) }

    fun enqueueFailure(timeout: Boolean, message: String = "failure") = apply { script.addLast { throw HttpException(timeout, message) } }

    override suspend fun execute(req: HttpRequest): HttpResponse {
        requests += req
        return (script.removeFirstOrNull() ?: default)(req)
    }

    override fun prewarm(url: String) {
        prewarmed += url
    }

    companion object {
        fun json(status: Int, body: String, headers: Map<String, String> = emptyMap()) =
            HttpResponse(status, mapOf("content-type" to "application/json") + headers, body.toByteArray())
    }
}
