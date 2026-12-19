package io.github.mans230.rdpmonitor.core.security

import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.Callback
import okhttp3.Response
import java.io.IOException

/** Read once on OkHttp's worker. Navigation or dismissal cancels the underlying socket. */
internal suspend fun Call.awaitText(limit: Long, rejection: (Int) -> Exception): String =
    suspendCancellableCoroutine { result ->
        result.invokeOnCancellation { cancel() }
        enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                result.resumeWith(Result.failure(e))
            }

            override fun onResponse(call: Call, response: Response) {
                result.resumeWith(runCatching {
                    response.use {
                        if (!it.isSuccessful) throw rejection(it.code)
                        val source = checkNotNull(it.body).source()
                        require(!source.request(limit + 1))
                        source.readUtf8()
                    }
                })
            }
        })
    }
