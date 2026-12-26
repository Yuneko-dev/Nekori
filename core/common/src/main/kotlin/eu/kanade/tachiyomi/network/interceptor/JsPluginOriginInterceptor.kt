package eu.kanade.tachiyomi.network.interceptor

import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response

/** Marks Hermes plugin traffic so JS-only network policies do not affect app requests. */
object JsPluginOrigin

private class JsPluginOriginInterceptor : Interceptor {
    override fun intercept(chain: Interceptor.Chain): Response = chain.proceed(
        chain.request().newBuilder()
            .tag(JsPluginOrigin::class.java, JsPluginOrigin)
            .build(),
    )
}

/**
 * Returns a client identical to this one but whose requests are tagged as plugin-JavaScript
 * traffic. Inserted at the front so downstream interceptors can read the origin tag.
 */
fun OkHttpClient.markJsPluginOrigin(): OkHttpClient = newBuilder()
    .apply { interceptors().add(0, JsPluginOriginInterceptor()) }
    .build()

val Request.isJsPluginOrigin: Boolean
    get() = tag(JsPluginOrigin::class.java) != null
