package eu.kanade.tachiyomi.util.chapter

import kotlinx.coroutines.CancellationException
import okhttp3.Call
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.Closeable
import java.io.IOException

/** Only host-managed chapter requests. This is not a browser/global-XHR or redirect-contact sandbox. */
class ChapterRequestScope(
    private val authorizeRemote: (String) -> Unit,
    private val effectiveUrl: (String) -> String = { it },
    private val isOriginAllowed: (String) -> Boolean = { false },
) : Closeable {
    private val lock = Any()
    private val calls = mutableSetOf<Call>()
    private var closed = false

    /** A document origin is a separate capability from an ordinary HTTP subresource. */
    fun allowsOrigin(origin: String): Boolean {
        requireOpen()
        val allowed = isOriginAllowed(origin)
        requireOpen()
        return allowed
    }

    /** Admission precedes both a policy-sensitive cache read and native Call creation. */
    fun authorize(url: String) {
        requireOpen()
        requireAllowed(effectiveUrl(url))
        requireOpen()
    }

    fun newCall(client: OkHttpClient, request: Request): Call {
        authorize(request.url.toString())
        // Appended after the application's forwarding interceptor: check the actual managed target.
        // Final response checks do not claim prevention of unmediated redirect/cookie side effects.
        val scopedClient = client.newBuilder().addInterceptor { chain ->
            requireOpen()
            requireAllowed(chain.request().url.toString())
            val response = chain.proceed(chain.request())
            try {
                requireOpen()
                requireAllowed(response.request.url.toString())
                response
            } catch (error: Throwable) {
                response.close()
                throw error
            }
        }.build()
        val call = scopedClient.newCall(request)
        synchronized(lock) {
            if (closed) {
                call.cancel()
                throw ChapterRequestDeniedException()
            }
            calls += call
        }
        return call
    }

    fun release(call: Call) {
        synchronized(lock) { calls -= call }
    }

    private fun requireOpen() {
        synchronized(lock) { if (closed) throw ChapterRequestDeniedException() }
    }

    private fun requireAllowed(url: String) {
        try {
            authorizeRemote(url)
        } catch (error: CancellationException) {
            throw error
        } catch (_: Exception) {
            throw ChapterRequestDeniedException()
        }
    }

    override fun close() {
        val owned = synchronized(lock) {
            if (closed) return
            closed = true
            calls.toList().also { calls.clear() }
        }
        owned.forEach(Call::cancel)
    }
}

class ChapterRequestDeniedException : IOException("Source policy denies this chapter resource")
