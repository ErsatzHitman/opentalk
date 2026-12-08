package com.opentalk.android.net

import com.opentalk.android.api.HttpException
import com.opentalk.android.api.HttpRequest
import com.opentalk.android.api.HttpResponse
import com.opentalk.android.api.HttpTransport

/** [HttpTransport] over OkHttp (Package 2). */
class OkHttpTransport : HttpTransport {
    override suspend fun execute(req: HttpRequest): HttpResponse =
        throw HttpException(timeout = false, message = "HTTP transport is not implemented yet")

    override fun prewarm(url: String) {}
}
