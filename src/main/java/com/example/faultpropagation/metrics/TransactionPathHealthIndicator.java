package com.example.faultpropagation.metrics;

import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import io.github.resilience4j.bulkhead.ThreadPoolBulkhead;
import io.github.resilience4j.bulkhead.ThreadPoolBulkheadRegistry;
import org.springframework.boot.actuate.health.Health;
import org.springframework.boot.actuate.health.HealthIndicator;
import org.springframework.stereotype.Component;

/**
 * Custom health indicator for the transaction reliability path.
 *
 * <h2>The Core Research Insight</h2>
 * Spring Boot's default {@code /actuator/health} endpoint aggregates component health
 * checks (datasource connectivity, disk space, JVM status). It does NOT include the
 * state of downstream HTTP dependencies unless explicitly configured.
 *
 * <p>This means a Kubernetes readiness probe pointing at {@code /actuator/health} will
 * report the pod as ready to receive traffic even when:
 * <ol>
 *   <li>The Fraud Service is responding in 3000ms (vs 50ms SLA)</li>
 *   <li>The CircuitBreaker is OPEN (all fraud checks failing fast)</li>
 *   <li>The ThreadPoolBulkhead is full (requests being rejected immediately)</li>
 * </ol>
 *
 * <p>This indicator bridges that gap by including circuit breaker and bulkhead state
 * in the health response. It can be wired into Kubernetes readiness if desired, though
 * the trade-off is that a flapping fraud service causes rolling restarts — which may
 * be worse than serving DEGRADED responses.
 *
 * <h2>Registration</h2>
 * Spring Boot auto-discovers {@code HealthIndicator} beans. This indicator will appear
 * at {@code /actuator/health/transactionPath}.
 *
 * <p>The top-level {@code /actuator/health} status will be DOWN if this indicator
 * returns DOWN — demonstrating the choice architects must make between infrastructure
 * health and transaction reliability reporting.
 */
@Component("transactionPath")
public class TransactionPathHealthIndicator implements HealthIndicator {

    private static final String INSTANCE_NAME = "fraudService";

    /** Bulkhead utilization above this threshold is considered degraded. */
    private static final double QUEUE_UTILIZATION_WARN_THRESHOLD = 0.75;

    private final CircuitBreakerRegistry circuitBreakerRegistry;
    private final ThreadPoolBulkheadRegistry threadPoolBulkheadRegistry;

    public TransactionPathHealthIndicator(
            CircuitBreakerRegistry circuitBreakerRegistry,
            ThreadPoolBulkheadRegistry threadPoolBulkheadRegistry) {
        this.circuitBreakerRegistry = circuitBreakerRegistry;
        this.threadPoolBulkheadRegistry = threadPoolBulkheadRegistry;
    }

    @Override
    public Health health() {
        CircuitBreaker cb = circuitBreakerRegistry.circuitBreaker(INSTANCE_NAME);
        ThreadPoolBulkhead bulkhead = threadPoolBulkheadRegistry.bulkhead(INSTANCE_NAME);

        CircuitBreaker.State cbState = cb.getState();
        CircuitBreaker.Metrics cbMetrics = cb.getMetrics();
        ThreadPoolBulkhead.Metrics bkMetrics = bulkhead.getMetrics();

        double queueUtilization = bkMetrics.getQueueCapacity() > 0
                ? (double) bkMetrics.getQueueDepth() / bkMetrics.getQueueCapacity()
                : 0.0;

        Health.Builder builder = switch (cbState) {
            case OPEN -> Health.down();
            case HALF_OPEN -> Health.unknown();
            case CLOSED, DISABLED, METRICS_ONLY, FORCED_OPEN -> {
                if (queueUtilization >= QUEUE_UTILIZATION_WARN_THRESHOLD) {
                    yield Health.unknown(); // degraded but not failed
                }
                yield Health.up();
            }
        };

        return builder
                // Circuit breaker details
                .withDetail("circuitBreaker.state", cbState.name())
                .withDetail("circuitBreaker.failureRate", cbMetrics.getFailureRate() + "%")
                .withDetail("circuitBreaker.slowCallRate", cbMetrics.getSlowCallRate() + "%")
                .withDetail("circuitBreaker.bufferedCalls", cbMetrics.getNumberOfBufferedCalls())
                // Bulkhead details
                .withDetail("bulkhead.maxThreads", bkMetrics.getMaximumThreadPoolSize())
                .withDetail("bulkhead.activeThreads", bkMetrics.getThreadPoolSize())
                .withDetail("bulkhead.queueDepth", bkMetrics.getQueueDepth())
                .withDetail("bulkhead.queueCapacity", bkMetrics.getQueueCapacity())
                .withDetail("bulkhead.queueUtilization", String.format("%.1f%%", queueUtilization * 100))
                // Research note
                .withDetail("note", """
                    This indicator reflects transaction-path health, NOT infrastructure health.
                    The default /actuator/health may report UP while this reports DOWN or UNKNOWN.
                    This is the observable gap between infrastructure reliability and transaction reliability.""")
                .build();
    }
}
