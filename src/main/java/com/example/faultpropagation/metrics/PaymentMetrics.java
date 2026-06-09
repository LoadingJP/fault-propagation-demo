package com.example.faultpropagation.metrics;

import io.micrometer.core.instrument.*;
import org.springframework.stereotype.Component;

import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.LongAdder;

/**
 * Custom Micrometer metrics for the Payment Service.
 *
 * <h2>Exported Metrics</h2>
 * <pre>
 *   payment.requests.active            (Gauge)   — concurrent in-flight payment requests
 *   payment.requests.latency           (Timer)   — end-to-end payment request latency
 *   payment.requests.total             (Counter) — total payment decisions by status
 *   payment.fraud.latency.ms           (DistributionSummary) — fraud check latency distribution
 *   payment.thread.exhaustion.risk     (Gauge)   — ratio of active vs max threads (0.0–1.0)
 * </pre>
 *
 * <h2>Why These Metrics Matter</h2>
 * The gap between infrastructure metrics (CPU, memory, GC) and transaction metrics
 * (request latency, fraud check latency, active threads) is the core observability
 * problem this demo illustrates. Infrastructure appears healthy; transaction metrics
 * reveal the degradation.
 *
 * <p>In a production system, alerting on {@code payment.requests.latency} p99 and
 * {@code payment.requests.active} would catch this failure mode long before Kubernetes
 * liveness probes or load balancer health checks detect anything.
 */
@Component
public class PaymentMetrics {

    // Gauges
    private final AtomicInteger activeRequests = new AtomicInteger(0);
    private final LongAdder totalDegradedResponses = new LongAdder();

    // Meters
    private final Timer requestLatencyTimer;
    private final Counter approvedCounter;
    private final Counter rejectedCounter;
    private final Counter degradedCounter;
    private final DistributionSummary fraudLatencyDistribution;

    public PaymentMetrics(MeterRegistry registry) {

        // Active in-flight request count — key signal for thread exhaustion risk
        Gauge.builder("payment.requests.active", activeRequests, AtomicInteger::get)
                .description("Number of payment requests currently being processed. " +
                        "Under degraded fraud service conditions this rises toward the thread pool limit.")
                .register(registry);

        // End-to-end request latency timer (includes fraud check wait time)
        this.requestLatencyTimer = Timer.builder("payment.requests.latency")
                .description("End-to-end payment request processing latency. " +
                        "p99 spikes are the first observable symptom of downstream degradation.")
                .publishPercentiles(0.5, 0.75, 0.95, 0.99, 0.999)
                .publishPercentileHistogram(true)
                .register(registry);

        // Per-status counters — rate of DEGRADED responses measures fault propagation impact
        this.approvedCounter = Counter.builder("payment.requests.total")
                .description("Total payment authorization decisions")
                .tag("status", "APPROVED")
                .register(registry);

        this.rejectedCounter = Counter.builder("payment.requests.total")
                .description("Total payment authorization decisions")
                .tag("status", "REJECTED")
                .register(registry);

        this.degradedCounter = Counter.builder("payment.requests.total")
                .description("Total payment authorization decisions — DEGRADED = fault propagation impact")
                .tag("status", "DEGRADED")
                .register(registry);

        // Fraud check latency distribution — isolates downstream contribution to total latency
        this.fraudLatencyDistribution = DistributionSummary.builder("payment.fraud.latency.ms")
                .description("Distribution of fraud check latency in milliseconds. " +
                        "Compare p50 to p99 — high spread indicates intermittent downstream slowness.")
                .baseUnit("ms")
                .publishPercentiles(0.5, 0.95, 0.99)
                .publishPercentileHistogram(true)
                .register(registry);

        // Degraded response rate gauge
        Gauge.builder("payment.degraded.responses.total", totalDegradedResponses, LongAdder::doubleValue)
                .description("Cumulative count of DEGRADED payment responses — direct measure of fault propagation impact on revenue")
                .register(registry);
    }

    public void incrementActiveRequests() {
        activeRequests.incrementAndGet();
    }

    public void decrementActiveRequests() {
        activeRequests.decrementAndGet();
    }

    public void recordRequestLatency(long elapsedMs, String status) {
        requestLatencyTimer.record(java.time.Duration.ofMillis(elapsedMs));

        switch (status) {
            case "APPROVED"  -> approvedCounter.increment();
            case "REJECTED"  -> rejectedCounter.increment();
            case "DEGRADED"  -> {
                degradedCounter.increment();
                totalDegradedResponses.increment();
            }
        }
    }

    public void recordFraudCheckLatency(long latencyMs) {
        if (latencyMs > 0) {
            fraudLatencyDistribution.record(latencyMs);
        }
    }

    public int getActiveRequests() {
        return activeRequests.get();
    }
}
