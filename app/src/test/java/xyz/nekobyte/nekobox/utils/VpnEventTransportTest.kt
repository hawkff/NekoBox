package xyz.nekobyte.nekobox.utils

import io.sentry.RequestDetails
import io.sentry.SentryClient
import io.sentry.SentryEnvelope
import io.sentry.SentryEvent
import io.sentry.SentryOptions
import io.sentry.UncaughtExceptionHandlerIntegration.UncaughtExceptionHint
import io.sentry.hints.SubmissionResult
import io.sentry.protocol.SentryId
import io.sentry.util.HintUtils
import okhttp3.Headers.Companion.toHeaders
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit.SECONDS
import java.util.concurrent.atomic.AtomicBoolean
import java.util.zip.GZIPInputStream

class VpnEventTransportTest {
    private val options = SentryOptions().apply {
        dsn = "https://public@example.com/1"
        isAttachServerName = false
        isSendClientReports = false
        connectionTimeoutMillis = 1234
        readTimeoutMillis = 2345
    }
    private val details = RequestDetails("https://example.com/api/1/envelope/", emptyMap())
    private val requests = CopyOnWriteArrayList<Request>()

    private fun envelope() = SentryEnvelope.from(options.serializer, SentryEvent(), null)

    private fun client(respond: (Interceptor.Chain) -> Response = { it.response() }) = OkHttpClient.Builder()
        .addInterceptor { chain ->
            requests += chain.request()
            respond(chain)
        }.build()

    private fun Interceptor.Chain.response(code: Int = 200, headers: Map<String, String> = emptyMap()) = Response.Builder()
        .request(request()).protocol(Protocol.HTTP_1_1).code(code).message("").body("{}".toResponseBody())
        .headers(headers.toHeaders()).build()

    private class Result : SubmissionResult {
        @Volatile var submitted: Boolean? = null
        override fun setResult(success: Boolean) {
            submitted = success
        }
        override fun isSuccess() = submitted == true
    }

    @Test
    fun sentryClientFlushDeliversTheHandledCrashUsingTheSuppliedClient() {
        var sender: Thread? = null
        var timeouts: Pair<Int, Int>? = null
        val http = client { chain ->
            sender = Thread.currentThread()
            timeouts = chain.connectTimeoutMillis() to chain.readTimeoutMillis()
            chain.response()
        }
        options.setTransportFactory { opts, request -> VpnEventTransport(opts, request, http) }
        val sdk = SentryClient(options)
        try {
            val id = sdk.captureException(IllegalStateException())
            assertNotEquals(SentryId.EMPTY_ID, id)
            sdk.flush(5000)
            val request = requests.single()
            assertNotSame(Thread.currentThread(), sender)
            assertEquals(1234 to 2345, timeouts)
            assertEquals("POST", request.method)
            assertEquals(details.url.toString(), request.url.toString())
            assertEquals(options.sentryClientName, request.header("User-Agent"))
            assertTrue(request.header("X-Sentry-Auth").orEmpty().contains("sentry_key=public"))
            assertEquals("application/x-sentry-envelope", request.header("Content-Type"))
            assertEquals("application/json", request.header("Accept"))
            assertEquals("gzip", request.header("Content-Encoding"))
            val body = Buffer()
            requireNotNull(request.body).writeTo(body)
            val sent = requireNotNull(GZIPInputStream(body.inputStream()).use { options.serializer.deserializeEnvelope(it) })
            assertNotNull(sent.header.sentAt)
            assertEquals(id, sent.items.single().getEvent(options.serializer)?.eventId)
        } finally {
            sdk.close()
        }
    }

    @Test
    fun cleartextDisabledAndFailingGatesNeverReachTheHttpClient() {
        val http = client()
        assertThrows(IllegalArgumentException::class.java) {
            VpnEventTransport(options, RequestDetails("http://example.com/", emptyMap()), http)
        }
        VpnEventTransport(options, details, http).use { transport ->
            options.isEnabled = false
            transport.send(envelope())
            transport.flush(5000)
            options.isEnabled = true
            options.setTransportGate { error("unavailable") }
            transport.send(envelope())
            transport.flush(5000)
            assertTrue(requests.isEmpty())
            options.setTransportGate { true }
            transport.send(envelope())
            transport.flush(5000)
            assertEquals(1, requests.size)
        }
    }

    @Test
    fun queuedEventsRecheckTheGateAndOverflowNeverRunsOnTheCaller() {
        options.maxQueueSize = 2
        val enabled = AtomicBoolean(true)
        options.setTransportGate(enabled::get)
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val http = client { chain ->
            entered.countDown()
            release.await(5, SECONDS)
            chain.response()
        }
        VpnEventTransport(options, details, http).use { transport ->
            val first = envelope()
            val crash = UncaughtExceptionHint(0, options.logger).apply { setFlushable(requireNotNull(first.header.eventId)) }
            val queued = Result()
            val rejected = Result()
            try {
                transport.send(first, HintUtils.createWithTypeCheckHint(crash))
                assertTrue(entered.await(5, SECONDS))
                transport.send(envelope(), HintUtils.createWithTypeCheckHint(queued))
                transport.send(envelope(), HintUtils.createWithTypeCheckHint(rejected))
                transport.flush(0)
                transport.close(true)
                assertFalse(crash.waitFlush())
                assertNull(queued.submitted)
                assertEquals(false, rejected.submitted)
                enabled.set(false)
            } finally {
                release.countDown()
            }
            transport.flush(5000)
            assertTrue(crash.waitFlush())
            assertEquals(false, queued.submitted)
            assertEquals(1, requests.size)
        }
    }

    @Test
    fun bothSentryAndHttpRateLimitsApplyToFollowingEnvelopes() {
        for ((code, headers) in listOf(200 to mapOf("X-Sentry-Rate-Limits" to "60:error:key"), 429 to mapOf("Retry-After" to "60"))) {
            requests.clear()
            val http = client { it.response(code, headers) }
            VpnEventTransport(options, details, http).use { transport ->
                val result = Result()
                transport.send(envelope(), HintUtils.createWithTypeCheckHint(result))
                transport.send(envelope())
                transport.flush(5000)
                assertEquals(code == 200, result.submitted)
                assertFalse(transport.isHealthy())
                assertEquals(1, requests.size)
            }
        }
    }

    @Test
    fun failedDeliveryIsNotRetriedAndCloseDrainsThenRejectsNewWork() {
        val http = client {
            if (requests.size == 1) throw IOException("blocked")
            it.response()
        }
        val failed = Result()
        val delivered = Result()
        val rejected = Result()
        val transport = VpnEventTransport(options, details, http)
        transport.use {
            it.send(envelope(), HintUtils.createWithTypeCheckHint(failed))
            it.send(envelope(), HintUtils.createWithTypeCheckHint(delivered))
        }
        transport.send(envelope(), HintUtils.createWithTypeCheckHint(rejected))
        assertEquals(false, failed.submitted)
        assertEquals(true, delivered.submitted)
        assertEquals(false, rejected.submitted)
        assertEquals(2, requests.size)
    }

    @Test
    fun closeTimeoutCancelsTheCallAndDropsTheBacklog() {
        options.flushTimeoutMillis = 0
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val canceled = AtomicBoolean()
        val http = client { chain ->
            entered.countDown()
            try {
                release.await(5, SECONDS)
            } finally {
                canceled.set(chain.call().isCanceled())
            }
            chain.response()
        }
        val queued = Result()
        val transport = VpnEventTransport(options, details, http)
        try {
            transport.send(envelope())
            assertTrue(entered.await(5, SECONDS))
            transport.send(envelope(), HintUtils.createWithTypeCheckHint(queued))
        } finally {
            transport.close()
            release.countDown()
        }
        transport.flush(5000)
        assertTrue(canceled.get())
        assertEquals(false, queued.submitted)
        assertEquals(1, requests.size)
    }
}
