package ru.quipy.payments.logic

import org.slf4j.LoggerFactory
import org.springframework.stereotype.Service
import ru.quipy.core.EventSourcingService
import ru.quipy.payments.api.PaymentAggregate
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.RejectedExecutionException

@Service
class OrderPayer(
    private val paymentESService: EventSourcingService<UUID, PaymentAggregate, PaymentAggregateState>,
    private val paymentService: PaymentService,
    private val executors: PaymentExecutors,
) {
    companion object {
        private val logger = LoggerFactory.getLogger(OrderPayer::class.java)
    }

    fun processPayment(orderId: UUID, amount: Int, paymentId: UUID, deadline: Long): Long {
        val createdAt = now()
        if (deadline <= createdAt) throw TooManyRequestsException(createdAt + 100)

        try {
            CompletableFuture.runAsync({
                paymentESService.create { it.create(paymentId, orderId, amount) }
            }, executors.events).thenCompose {
                paymentService.submitPaymentRequest(paymentId, amount, createdAt, deadline)
            }.whenComplete { _, error ->
                if (error != null) logger.error("Payment {} failed", paymentId, error)
            }
        } catch (_: RejectedExecutionException) {
            throw TooManyRequestsException(createdAt + 100)
        }
        return createdAt
    }
}
