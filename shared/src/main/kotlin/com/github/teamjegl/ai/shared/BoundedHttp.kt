package com.github.teamjegl.ai.shared

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.http.HttpClient
import java.net.http.HttpHeaders
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.net.http.HttpTimeoutException
import java.nio.ByteBuffer
import java.time.Duration
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionStage
import java.util.concurrent.ExecutionException
import java.util.concurrent.Flow
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/** A response whose body holds at most `maxBytes + 1` bytes; [tooLarge] tells that the cap was passed. */
class BoundedResponse(
    val status: Int,
    val body: ByteArray,
    val tooLarge: Boolean,
    val headers: HttpHeaders = NO_HEADERS,
) {
    override fun toString() = "BoundedResponse(status=$status, bytes=${body.size}, tooLarge=$tooLarge)"
}

private val NO_HEADERS: HttpHeaders = HttpHeaders.of(emptyMap()) { _, _ -> true }

/**
 * Sends one request whose **whole** exchange — connect, headers and body — must finish within a deadline.
 *
 * `HttpRequest.timeout` alone stops at the response headers; a server that stalls mid-body would otherwise hold
 * the caller (and any lock it holds) indefinitely. The body is read only for statuses accepted by `readBody` and
 * never past `maxBytes + 1` bytes, so a large answer cannot exhaust memory. Every failure — network, body read,
 * deadline — surfaces as an [IOException] without a cause or remote text.
 */
object BoundedHttp {
    private val EMPTY = ByteArray(0)

    @Suppress("SwallowedException", "ThrowsCount")
    fun send(
        client: HttpClient,
        request: HttpRequest,
        timeout: Duration,
        maxBytes: Int,
        readBody: (Int) -> Boolean = { true },
    ): BoundedResponse {
        val handler =
            HttpResponse.BodyHandler { info ->
                if (readBody(info.statusCode())) LimitedSubscriber(maxBytes) else HttpResponse.BodySubscribers.replacing(EMPTY)
            }
        val future = client.sendAsync(request, handler)
        val response =
            try {
                future.get(timeout.toMillis(), TimeUnit.MILLISECONDS)
            } catch (_: TimeoutException) {
                future.cancel(true)
                throw HttpTimeoutException("request deadline exceeded")
            } catch (failure: ExecutionException) {
                if (failure.cause is HttpTimeoutException) throw HttpTimeoutException("request deadline exceeded")
                throw IOException("request failed")
            } catch (interrupted: InterruptedException) {
                future.cancel(true)
                throw interrupted
            }
        val body = response.body()
        return BoundedResponse(response.statusCode(), body, body.size > maxBytes, response.headers())
    }

    /** Collects at most `limit + 1` bytes, then cancels the rest of the body. */
    private class LimitedSubscriber(
        private val limit: Int,
    ) : HttpResponse.BodySubscriber<ByteArray> {
        private val result = CompletableFuture<ByteArray>()
        private val buffer = ByteArrayOutputStream()
        private var subscription: Flow.Subscription? = null

        override fun getBody(): CompletionStage<ByteArray> = result

        override fun onSubscribe(subscription: Flow.Subscription) {
            this.subscription = subscription
            subscription.request(Long.MAX_VALUE)
        }

        override fun onNext(item: List<ByteBuffer>) {
            if (result.isDone) return
            for (chunk in item) {
                val take = minOf(chunk.remaining(), limit + 1 - buffer.size())
                if (take <= 0) break
                val bytes = ByteArray(take)
                chunk.get(bytes)
                buffer.write(bytes)
            }
            if (buffer.size() > limit) {
                subscription?.cancel()
                result.complete(buffer.toByteArray())
            }
        }

        override fun onError(throwable: Throwable) {
            result.completeExceptionally(throwable)
        }

        override fun onComplete() {
            result.complete(buffer.toByteArray())
        }
    }
}
