package de.ytab.youtube

import java.io.IOException
import java.time.Instant
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeParseException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import okhttp3.Interceptor
import okhttp3.Response

class RateLimitedException : IOException("YouTube HTTP 429")

/**
 * Don't retry another client or feed endpoint during a server-requested pause. Existing media
 * transfers and metadata have separate budgets. Deadlines use a monotonic clock.
 */
internal class RequestLimits : Interceptor {
    private val catalog = AtomicLong()
    private val suggestions = AtomicLong()
    private val streams = AtomicLong()

    override fun intercept(chain: Interceptor.Chain): Response {
        val request = chain.request()
        val host = request.url.host
        val deadline =
            when {
                host == SUGGEST_HOST -> suggestions
                host == "youtube.com" || host.endsWith(".youtube.com") -> catalog
                host == "googlevideo.com" || host.endsWith(".googlevideo.com") -> streams
                else -> return chain.proceed(request)
            }
        if (deadline.get() > elapsed()) throw RateLimitedException()
        val response = chain.proceed(request)
        if (response.code != 429) return response
        response.use {
            val until = elapsed() + waitSeconds(it.header("Retry-After"), Instant.now()) * 1000
            deadline.updateAndGet { old -> maxOf(old, until) }
        }
        throw RateLimitedException()
    }

    private fun elapsed() = TimeUnit.NANOSECONDS.toMillis(System.nanoTime())

    internal fun waitSeconds(header: String?, now: Instant): Long {
        val value = header?.trim() ?: return 60
        val seconds =
            value.toLongOrNull()
                ?: try {
                    ZonedDateTime.parse(value, DateTimeFormatter.RFC_1123_DATE_TIME)
                        .toEpochSecond() - now.epochSecond
                } catch (_: DateTimeParseException) {
                    return 60
                }
        return seconds.coerceIn(1, 86_400)
    }
}
