package ru.quipy.payments.logic

import io.micrometer.core.instrument.Counter
import io.micrometer.core.instrument.MeterRegistry
import org.springframework.stereotype.Service
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

@Service
class PaymentSystemImpl(
    private val paymentAccounts: List<PaymentExternalSystemAdapter>,
    private val meterRegistry: MeterRegistry,
    private val executors: PaymentExecutors,
) : PaymentService {
    private val successCounter = Counter.builder("http_request_success_pay")
        .description("Counts the number of success pays").register(meterRegistry)
    private val failCounter = Counter.builder("http_request_fail_pay")
        .description("Counts the number of fail pay").register(meterRegistry)

    override fun submitPaymentRequest(
        paymentId: UUID, amount: Int, paymentStartedAt: Long, deadline: Long
    ): CompletableFuture<PaymentAttempt> {
        val accounts = paymentAccounts.filter { it.isEnabled() }
        fun attempt(accountIndex: Int, number: Int): CompletableFuture<PaymentAttempt> {
            if (accountIndex >= accounts.size || now() >= deadline) {
                return CompletableFuture.completedFuture(PaymentAttempt(false))
            }
            val account = accounts[accountIndex]
            return account.performPaymentAsync(paymentId, amount, paymentStartedAt, deadline).thenCompose { result ->
                if (result.success) {
                    successCounter.increment()
                    CompletableFuture.completedFuture(result)
                } else {
                    failCounter.increment()
                    if (!result.retryable || number >= 10) {
                        attempt(accountIndex + 1, 1)
                    } else {
                        val delay = 10L * number
                        if (now() + delay >= deadline) return@thenCompose CompletableFuture.completedFuture(result)
                        val retry = CompletableFuture<PaymentAttempt>()
                        executors.scheduler.schedule({
                            if (now() >= deadline) {
                                retry.complete(result)
                            } else {
                                meterRegistry.counter("payment_retries", "account", account.name()).increment()
                                attempt(accountIndex, number + 1).whenComplete { value, error ->
                                    if (error != null) retry.completeExceptionally(error) else retry.complete(value)
                                }
                            }
                        }, delay, TimeUnit.MILLISECONDS)
                        retry
                    }
                }
            }
        }
        return attempt(0, 1)
    }
}
