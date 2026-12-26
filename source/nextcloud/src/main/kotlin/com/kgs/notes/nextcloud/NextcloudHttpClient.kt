package com.kgs.notes.nextcloud

import java.util.concurrent.TimeUnit
import okhttp3.OkHttpClient

/**
 * A small or idle server can need well over OkHttp's ten seconds to prepare a listing.
 * Only waiting for its answer is extended; an unreachable server still fails quickly.
 */
internal fun nextcloudHttpClient(): OkHttpClient = OkHttpClient.Builder()
    .readTimeout(60, TimeUnit.SECONDS)
    .build()
