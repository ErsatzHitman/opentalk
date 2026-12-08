package com.opentalk.android.stt

import com.opentalk.android.api.HttpBody
import com.opentalk.android.api.HttpRequest
import com.opentalk.android.model.SttCredentials
import com.opentalk.android.model.SttOptions

/** Helpers shared by the Package 2 tests. */
object SttTestSupport {
    /** A tiny canonical WAV: 4 samples. */
    val wav: ByteArray = Wav.encode(shortArrayOf(1, 2, 3, 4))

    fun opts(model: String = "m", language: String? = null, hints: List<String> = emptyList(), timeoutMs: Long = 30_000) =
        SttOptions(model, language, hints, timeoutMs)

    fun creds(key: String? = "test-key-12345", extra: Map<String, String> = emptyMap()) = SttCredentials(key, extra)

    fun multipart(req: HttpRequest): List<HttpBody.Multipart.Part> = (req.body as HttpBody.Multipart).parts

    fun names(req: HttpRequest): List<String> = multipart(req).map {
        when (it) {
            is HttpBody.Multipart.Part.Text -> it.name
            is HttpBody.Multipart.Part.File -> it.name
        }
    }

    fun texts(req: HttpRequest, name: String): List<String> =
        multipart(req).filterIsInstance<HttpBody.Multipart.Part.Text>().filter { it.name == name }.map { it.value }

    fun file(req: HttpRequest): HttpBody.Multipart.Part.File = multipart(req).filterIsInstance<HttpBody.Multipart.Part.File>().single()

    fun jsonBody(req: HttpRequest): String = String((req.body as HttpBody.Bytes).bytes, Charsets.UTF_8)
}
