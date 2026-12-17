package ru.quipy.payments.logic

import io.micrometer.core.instrument.Gauge
import io.micrometer.core.instrument.MeterRegistry
import jakarta.annotation.PreDestroy
import org.springframework.stereotype.Component
import ru.quipy.common.utils.NamedThreadFactory
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

@Component
class PaymentExecutors(registry: MeterRegistry) {
    // JDBC is blocking, so keep it away from HTTP completion and scheduling threads.
    val events = ThreadPoolExecutor(
        96, 96, 0, TimeUnit.MILLISECONDS, LinkedBlockingQueue(50_000),
        NamedThreadFactory("payment-events"), ThreadPoolExecutor.AbortPolicy()
    )
    val scheduler = ScheduledThreadPoolExecutor(2, NamedThreadFactory("payment-scheduler"))

    init {
        Gauge.builder("payment_workers_active", events) { it.activeCount.toDouble() }.register(registry)
        Gauge.builder("process_payments_gauge", events) { it.queue.size.toDouble() }.register(registry)
        scheduler.removeOnCancelPolicy = true
    }

    @PreDestroy
    fun shutdown() {
        scheduler.shutdown()
        events.shutdown()
    }
}
