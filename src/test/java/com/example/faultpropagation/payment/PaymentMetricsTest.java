package com.example.faultpropagation.payment;

import com.example.faultpropagation.metrics.PaymentMetrics;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Tests for {@link PaymentMetrics} — verifies meters are correctly registered
 * and that recording methods update the correct meters.
 *
 * <h2>Why Metrics Tests Matter</h2>
 * In a distributed financial system, alerting rules are derived from metric names
 * and tags. If metrics are not emitted correctly, alerts silently stop working.
 * Testing metric registration and recording is a production safety concern, not
 * gold-plating.
 */
@DisplayName("PaymentMetrics")
class PaymentMetricsTest {

    private MeterRegistry registry;
    private PaymentMetrics metrics;

    @BeforeEach
    void setUp() {
        registry = new SimpleMeterRegistry();
        metrics = new PaymentMetrics(registry);
    }

    @Test
    @DisplayName("active requests gauge starts at zero")
    void activeRequestsGauge_startsAtZero() {
        Gauge gauge = registry.find("payment.requests.active").gauge();
        assertThat(gauge).isNotNull();
        assertThat(gauge.value()).isEqualTo(0.0);
    }

    @Test
    @DisplayName("active requests gauge increments and decrements correctly")
    void activeRequestsGauge_incrementDecrementTracksCorrectly() {
        metrics.incrementActiveRequests();
        metrics.incrementActiveRequests();
        assertThat(metrics.getActiveRequests()).isEqualTo(2);

        metrics.decrementActiveRequests();
        assertThat(metrics.getActiveRequests()).isEqualTo(1);
    }

    @Test
    @DisplayName("APPROVED status counter increments on APPROVED recording")
    void recordRequestLatency_approved_incrementsApprovedCounter() {
        metrics.recordRequestLatency(60L, "APPROVED");

        Counter counter = registry.find("payment.requests.total")
                .tag("status", "APPROVED")
                .counter();

        assertThat(counter).isNotNull();
        assertThat(counter.count()).isEqualTo(1.0);
    }

    @Test
    @DisplayName("REJECTED status counter increments on REJECTED recording")
    void recordRequestLatency_rejected_incrementsRejectedCounter() {
        metrics.recordRequestLatency(55L, "REJECTED");

        Counter counter = registry.find("payment.requests.total")
                .tag("status", "REJECTED")
                .counter();

        assertThat(counter).isNotNull();
        assertThat(counter.count()).isEqualTo(1.0);
    }

    @Test
    @DisplayName("DEGRADED status counter increments on DEGRADED recording")
    void recordRequestLatency_degraded_incrementsDegradedCounter() {
        metrics.recordRequestLatency(10L, "DEGRADED");
        metrics.recordRequestLatency(5L, "DEGRADED");

        Counter counter = registry.find("payment.requests.total")
                .tag("status", "DEGRADED")
                .counter();

        assertThat(counter).isNotNull();
        assertThat(counter.count()).isEqualTo(2.0);
    }

    @Test
    @DisplayName("latency timer records measurements")
    void recordRequestLatency_updatesTimer() {
        metrics.recordRequestLatency(100L, "APPROVED");
        metrics.recordRequestLatency(3050L, "DEGRADED"); // simulates slow-mode impact

        var timer = registry.find("payment.requests.latency").timer();
        assertThat(timer).isNotNull();
        assertThat(timer.count()).isEqualTo(2);
    }

    @Test
    @DisplayName("fraud latency distribution records positive values")
    void recordFraudCheckLatency_recordsPositiveValues() {
        metrics.recordFraudCheckLatency(52L);
        metrics.recordFraudCheckLatency(3020L); // slow mode latency

        var summary = registry.find("payment.fraud.latency.ms").summary();
        assertThat(summary).isNotNull();
        assertThat(summary.count()).isEqualTo(2);
        assertThat(summary.totalAmount()).isEqualTo(52L + 3020L);
    }

    @Test
    @DisplayName("fraud latency distribution ignores negative latency (fallback path)")
    void recordFraudCheckLatency_ignoresNegativeValues() {
        metrics.recordFraudCheckLatency(-1L); // DEGRADED responses use -1

        var summary = registry.find("payment.fraud.latency.ms").summary();
        assertThat(summary).isNotNull();
        assertThat(summary.count()).isEqualTo(0);
    }

    @Test
    @DisplayName("degraded responses gauge reflects cumulative DEGRADED count")
    void degradedResponsesGauge_reflectsCumulativeCount() {
        metrics.recordRequestLatency(5L, "DEGRADED");
        metrics.recordRequestLatency(5L, "DEGRADED");
        metrics.recordRequestLatency(5L, "DEGRADED");

        Gauge gauge = registry.find("payment.degraded.responses.total").gauge();
        assertThat(gauge).isNotNull();
        assertThat(gauge.value()).isEqualTo(3.0);
    }
}
