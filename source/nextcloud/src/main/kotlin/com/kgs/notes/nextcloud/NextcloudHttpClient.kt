package com.kgs.notes.nextcloud

import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import okhttp3.ConnectionSpec
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response

/**
 * A small or idle server can need well over OkHttp's ten seconds to prepare a listing.
 * Only waiting for its answer is extended; an unreachable server still fails quickly.
 * Sharing one client preserves connection and thread pools across Sources and login flows.
 */
private val sharedClient: OkHttpClient by lazy {
    OkHttpClient.Builder()
        .followRedirects(false)
        .followSslRedirects(false)
        .connectionSpecs(listOf(ConnectionSpec.MODERN_TLS))
        .connectTimeout(15, TimeUnit.SECONDS)
        .writeTimeout(30, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .callTimeout(120, TimeUnit.SECONDS)
        .build()
}

internal fun nextcloudHttpClient(): OkHttpClient = sharedClient

/**
 * Executes [request] so coroutine cancellation aborts the in-flight OkHttp call promptly
 * instead of leaving an IO thread blocked until a timeout expires. Calls inside
 * [kotlinx.coroutines.NonCancellable] remain non-cancellable.
 */
internal suspend inline fun <T> OkHttpClient.executeCancellable(
    request: Request,
    block: (Response) -> T,
): T {
    val context = currentCoroutineContext()
    context.ensureActive()
    val call = newCall(request)
    val callJob = Job(context[Job])
    val handle = callJob.invokeOnCompletion { cause ->
        if (cause is CancellationException) call.cancel()
    }
    try {
        return call.execute().use { response -> block(response) }
    } catch (failure: IOException) {
        if (call.isCanceled()) context.ensureActive()
        throw failure
    } finally {
        handle.dispose()
        callJob.complete()
    }
}
