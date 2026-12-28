package xyz.nekobyte.nekobox.utils

import io.sentry.DateUtils
import io.sentry.Hint
import io.sentry.RequestDetails
import io.sentry.SentryEnvelope
import io.sentry.SentryOptions
import io.sentry.hints.DiskFlushNotification
import io.sentry.hints.SubmissionResult
import io.sentry.transport.DistrustedCertificates
import io.sentry.transport.ITransport
import io.sentry.transport.RateLimiter
import io.sentry.transport.ReusableCountLatch
import io.sentry.util.HintUtils
import okhttp3.Call
import okhttp3.Headers.Companion.toHeaders
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okio.Buffer
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadFactory
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit.MILLISECONDS
import java.util.zip.GZIPOutputStream

/** Sentry's URLConnection transport can't check the VPN before opening the TCP socket. */
internal class VpnEventTransport(
    private val options: SentryOptions,
    private val details: RequestDetails,
    client: OkHttpClient,
) : ITransport {
    init {
        require(details.url.protocol == "https")
    }

    private val http = client.newBuilder()
        .sslSocketFactory(DistrustedCertificates.wrap(client.sslSocketFactory), requireNotNull(client.x509TrustManager))
        .connectTimeout(options.connectionTimeoutMillis.toLong(), MILLISECONDS)
        .readTimeout(options.readTimeoutMillis.toLong(), MILLISECONDS)
        .followRedirects(false)
        .retryOnConnectionFailure(false)
        .build()
    private val limiter = RateLimiter(options)
    private val pending = ReusableCountLatch()
    private val worker = object : ThreadPoolExecutor(
        1,
        1,
        0,
        MILLISECONDS,
        LinkedBlockingQueue(options.maxQueueSize),
        ThreadFactory { Thread(it, "SentryDelivery").apply { isDaemon = true } },
    ) {
        override fun terminated() {
            limiter.close()
            http.connectionPool.evictAll()
        }
    }

    @Volatile private var aborted = false

    @Volatile private var active: Call? = null

    override fun getRateLimiter() = limiter

    override fun isHealthy() = !worker.isShutdown && pending.count < options.maxQueueSize && !limiter.isAnyRateLimitActive

    @Synchronized
    override fun send(envelope: SentryEnvelope, hint: Hint) {
        val delivery = Delivery(envelope, hint)
        if (!options.isEnabled || pending.count >= options.maxQueueSize) return delivery.complete(false)
        pending.increment()
        try {
            worker.execute(delivery)
        } catch (_: RejectedExecutionException) {
            delivery.reject()
        }
    }

    private inner class Delivery(private val envelope: SentryEnvelope, private val hint: Hint) : Runnable {
        override fun run() {
            try {
                // A previous response may have rate-limited this event while it was queued.
                val filtered = limiter.filter(envelope, hint) ?: return
                val success = try {
                    !aborted && options.isEnabled && options.transportGate.isConnected && post(filtered)
                } catch (_: Exception) {
                    false
                }
                complete(success)
            } finally {
                pending.decrement()
            }
        }

        fun reject() {
            complete(false)
            pending.decrement()
        }

        fun complete(success: Boolean) {
            val result = HintUtils.getSentrySdkHint(hint)
            if (result is SubmissionResult) result.setResult(success)
            // Without a disk queue, the crash handler must wait for the send attempt itself.
            if (result is DiskFlushNotification && result.isFlushable(envelope.header.eventId)) result.markFlushed()
        }
    }

    private fun post(envelope: SentryEnvelope): Boolean {
        envelope.header.sentAt = DateUtils.toUtilDateNotNull(options.dateProvider.now())
        val body = Buffer()
        GZIPOutputStream(body.outputStream()).use { options.serializer.serialize(envelope, it) }
        val request = Request.Builder()
            .url(details.url)
            .headers(details.headers.toHeaders())
            .header("Content-Type", "application/x-sentry-envelope")
            .header("Content-Encoding", "gzip")
            .header("Accept", "application/json")
            .header("Connection", "close")
            .post(body.readByteString().toRequestBody())
            .build()
        val call = http.newCall(request)
        options.socketTagger.tagSockets()
        try {
            active = call
            if (aborted) return false
            return call.execute().use { response ->
                limiter.updateRetryAfterLimits(response.header("X-Sentry-Rate-Limits"), response.header("Retry-After"), response.code)
                response.code == 200
            }
        } finally {
            active = null
            options.socketTagger.untagSockets()
        }
    }

    override fun flush(timeoutMillis: Long) {
        try {
            pending.waitTillZero(timeoutMillis, MILLISECONDS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
    }

    override fun close() = close(false)

    override fun close(isRestarting: Boolean) {
        worker.shutdown()
        if (isRestarting) return
        try {
            if (worker.awaitTermination(options.flushTimeoutMillis, MILLISECONDS)) return
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
        aborted = true
        active?.cancel()
        worker.shutdownNow().forEach { (it as Delivery).reject() }
    }
}
