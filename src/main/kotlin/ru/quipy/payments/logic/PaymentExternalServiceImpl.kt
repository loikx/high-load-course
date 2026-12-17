package ru.quipy.payments.logic

import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.module.kotlin.registerKotlinModule
import io.micrometer.core.instrument.Gauge
import io.micrometer.core.instrument.MeterRegistry
import io.micrometer.core.instrument.Timer
import jakarta.annotation.PreDestroy
import org.slf4j.LoggerFactory
import ru.quipy.common.utils.SlidingWindowRateLimiter
import ru.quipy.core.EventSourcingService
import ru.quipy.payments.api.PaymentAggregate
import java.net.URI
import java.net.URLEncoder
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.net.http.HttpTimeoutException
import java.nio.charset.StandardCharsets
import java.time.Duration
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionException
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class PaymentExternalSystemAdapterImpl(
    private val properties: PaymentAccountProperties,
    private val paymentESService: EventSourcingService<UUID, PaymentAggregate, PaymentAggregateState>,
    private val paymentProviderHostPort: String,
    private val token: String,
    private val meterRegistry: MeterRegistry,
    private val timeoutMillis: Long,
    private val executors: PaymentExecutors,
) : PaymentExternalSystemAdapter {
    companion object {
        private val logger = LoggerFactory.getLogger(PaymentExternalSystemAdapterImpl::class.java)
        private val mapper = ObjectMapper().registerKotlinModule()
        private val client = HttpClient.newBuilder()
            .version(HttpClient.Version.HTTP_2)
            .connectTimeout(Duration.ofSeconds(1))
            .build()
    }

    private data class Pending(
        val paymentId: UUID, val amount: Int, val startedAt: Long, val deadline: Long,
        val transactionId: UUID = UUID.randomUUID(),
        val result: CompletableFuture<Outcome> = CompletableFuture(),
    )
    private data class Outcome(val attempt: PaymentAttempt, val reason: String?)

    // При 1000 запросах/с за отведённые 50 секунд может накопиться до 50 000 запросов.
    private val pending = LinkedBlockingQueue<Pending>(50_000)
    private val active = AtomicInteger()
    private val limiter = SlidingWindowRateLimiter(properties.rateLimitPerSec.toLong(), Duration.ofSeconds(1))
    private val pump = executors.scheduler.scheduleWithFixedDelay({
        try {
            drain()
        } catch (error: Exception) {
            logger.error("[{}] Cannot dispatch payments", name(), error)
        }
    }, 0, 2, TimeUnit.MILLISECONDS)

    init {
        Gauge.builder("payment_pending_requests", pending) { it.size.toDouble() }
            .tag("account", name()).register(meterRegistry)
        Gauge.builder("payment_in_flight_requests", active) { it.get().toDouble() }
            .tag("account", name()).register(meterRegistry)
    }

    override fun performPaymentAsync(
        paymentId: UUID, amount: Int, paymentStartedAt: Long, deadline: Long
    ): CompletableFuture<PaymentAttempt> {
        val request = Pending(paymentId, amount, paymentStartedAt, deadline)
        return CompletableFuture.runAsync({
            paymentESService.update(paymentId) {
                it.logSubmission(true, request.transactionId, now(), Duration.ofMillis(now() - paymentStartedAt))
            }
        }, executors.events).thenCompose {
            if (!pending.offer(request)) {
                meterRegistry.counter("payment_queue_rejected", "account", name()).increment()
                request.result.complete(Outcome(PaymentAttempt(false), "Payment queue is full"))
            }
            request.result
        }.thenApplyAsync({ outcome ->
            // Сохраняем результат каждой попытки перед её завершением или запуском повтора.
            paymentESService.update(paymentId) {
                it.logProcessing(outcome.attempt.success, now(), request.transactionId, reason = outcome.reason)
            }
            outcome.attempt
        }, executors.events)
    }

    private fun drain() {
        while (true) {
            val next = pending.peek() ?: return
            val remaining = next.deadline - now()
            if (remaining <= 1) {
                meterRegistry.counter("payment_queue_expired", "account", name()).increment()
                pending.poll().result.complete(Outcome(PaymentAttempt(false), "Deadline exceeded before HTTP call"))
                continue
            }
            if (active.get() >= properties.parallelRequests || !limiter.tick()) return
            pending.poll()
            active.incrementAndGet()
            // Проверяем ограничения непосредственно перед HTTP-вызовом, после работы с БД.
            val attempt = try {
                send(next, next.transactionId, minOf(timeoutMillis, remaining))
            } catch (error: Exception) {
                CompletableFuture.completedFuture(Outcome(PaymentAttempt(false), error.message))
            }
            attempt.whenComplete { result, error ->
                active.decrementAndGet()
                if (error != null) next.result.completeExceptionally(error) else next.result.complete(result)
            }
        }
    }

    private fun send(pending: Pending, transactionId: UUID, callBudgetMillis: Long): CompletableFuture<Outcome> {
        val providerBudget = Duration.ofMillis((callBudgetMillis - minOf(50L, callBudgetMillis / 10)).coerceAtLeast(1))
        val query = mapOf(
            "serviceName" to properties.serviceName, "token" to token, "accountName" to name(),
            "transactionId" to transactionId.toString(), "paymentId" to pending.paymentId.toString(),
            "amount" to pending.amount.toString(), "timeout" to providerBudget.toString(),
        ).entries.joinToString("&") { (key, value) ->
            "$key=${URLEncoder.encode(value, StandardCharsets.UTF_8)}"
        }
        val request = HttpRequest.newBuilder(URI("http://$paymentProviderHostPort/external/process?$query"))
            .timeout(Duration.ofMillis(callBudgetMillis))
            .POST(HttpRequest.BodyPublishers.noBody()).build()
        val started = System.nanoTime()
        meterRegistry.counter("payment_http_requests", "account", name()).increment()
        return client.sendAsync(request, HttpResponse.BodyHandlers.ofString()).handle { response, error ->
            val cause = if (error is CompletionException) error.cause else error
            val status = when {
                cause is HttpTimeoutException -> "timeout"
                cause != null -> "error"
                else -> response.statusCode().toString()
            }
            Timer.builder("payment_http_duration")
                .description("External HTTP call duration, excluding local queues")
                .tags("account", name(), "status", status)
                .publishPercentiles(0.5, 0.8, 0.95, 0.99).register(meterRegistry)
                .record(System.nanoTime() - started, TimeUnit.NANOSECONDS)
            if (cause != null) {
                Outcome(PaymentAttempt(false, cause is HttpTimeoutException), cause.message)
            } else {
                meterRegistry.counter("payment_http_responses", "account", name(), "protocol", response.version().name).increment()
                try {
                    val body = mapper.readValue(response.body(), ExternalSysResponse::class.java)
                    Outcome(PaymentAttempt(body.result, !body.result && response.statusCode() in listOf(408, 429, 500, 502, 503, 504)), body.message)
                } catch (parseError: Exception) {
                    Outcome(PaymentAttempt(false), "Invalid provider response: HTTP ${response.statusCode()}")
                }
            }
        }
    }

    @PreDestroy
    fun shutdown() { pump.cancel(false) }

    override fun price() = properties.price
    override fun isEnabled() = properties.enabled
    override fun name() = properties.accountName
}

fun now() = System.currentTimeMillis()
