package com.opentalk.android.api

interface HttpTransport {
    /** Non-2xx is returned normally; a transport failure throws [HttpException]. */
    suspend fun execute(req: HttpRequest): HttpResponse

    /** Fire-and-forget HEAD {origin}/, 5 s, errors ignored. */
    fun prewarm(url: String)
}

data class HttpRequest(
    val method: String,
    val url: String,
    val headers: Map<String, String> = emptyMap(),
    val body: HttpBody? = null,
    val timeoutMs: Long = 30_000,
)

sealed interface HttpBody {
    class Bytes(val contentType: String, val bytes: ByteArray) : HttpBody

    /** application/x-www-form-urlencoded. */
    class Form(val fields: List<Pair<String, String>>) : HttpBody

    class Multipart(val parts: List<Part>) : HttpBody {
        sealed interface Part {
            class Text(val name: String, val value: String) : Part
            class File(val name: String, val filename: String, val contentType: String, val bytes: ByteArray) : Part
        }
    }
}

/** [headers] keys are lower-case. */
class HttpResponse(val status: Int, val headers: Map<String, String>, val body: ByteArray) {
    val text: String get() = body.decodeToString()
}

class HttpException(val timeout: Boolean, message: String) : Exception(message)
