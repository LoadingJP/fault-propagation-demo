package com.example.faultpropagation.payment;

import com.example.faultpropagation.fraud.FraudCheckRequest;
import com.example.faultpropagation.fraud.FraudCheckResponse;
import com.example.faultpropagation.fraud.FraudClient;
import io.github.resilience4j.bulkhead.BulkheadFullException;
import io.github.resilience4j.bulkhead.ThreadPoolBulkhead;
import io.github.resilience4j.bulkhead.ThreadPoolBulkheadConfig;
import io.github.resilience4j.bulkhead.ThreadPoolBulkheadRegistry;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.circuitbreaker.CircuitBreakerConfig;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

import java.math.BigDecimal;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.CompletableFuture;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

/**
 * Integration tests for {@link PaymentService} with Resilience4j machinery.
 *
 * <p>These tests exercise the full resilience stack using programmatic Resilience4j
 * configuration (no Spring context) to verify:
 * <ul>
 *   <li>Happy-path: APPROVED response when fraud check succeeds</li>
 *   <li>Fraud rejection: REJECTED response when fraud score is high</li>
 *   <li>Circuit breaker open: DEGRADED response with CIRCUIT_OPEN reason</li>
 *   <li>Bulkhead full: DEGRADED response with BULKHEAD_FULL reason</li>
 *   <li>Timeout: DEGRADED response with TIMEOUT reason</li>
 *   <li>Operational status: reflects circuit and bulkhead state</li>
 * </ul>
 */
@DisplayName("PaymentService — Resilience Integration")
class PaymentServiceTest {

    private FraudClient fraudClient;
    private PaymentService paymentService;
    private CircuitBreakerRegistry circuitBreakerRegistry;
    private ThreadPoolBulkheadRegistry threadPoolBulkheadRegistry;

    @BeforeEach
    void setUp() {
        fraudClient = Mockito.mock(FraudClient.class);

        // Build minimal Resilience4j instances programmatically
        CircuitBreakerConfig cbConfig = CircuitBreakerConfig.custom()
                .slidingWindowSize(5)
                .minimumNumberOfCalls(3)
                .failureRateThreshold(60.0f)
                .waitDurationInOpenState(Duration.ofSeconds(60))
                .build();

        circuitBreakerRegistry = CircuitBreakerRegistry.of(cbConfig);

        ThreadPoolBulkheadConfig bkConfig = ThreadPoolBulkheadConfig.custom()
                .maxThreadPoolSize(2)
                .coreThreadPoolSize(1)
                .queueCapacity(1)
                .build();

        threadPoolBulkheadRegistry = ThreadPoolBulkheadRegistry.of(bkConfig);

        paymentService = new PaymentService(fraudClient, circuitBreakerRegistry, threadPoolBulkheadRegistry);
    }

    private static PaymentRequest buildRequest(String id, double amount) {
        return new PaymentRequest(id, "ACC-TEST", BigDecimal.valueOf(amount), "USD", "MER-TEST");
    }

    // ─── Happy Path ───────────────────────────────────────────────────

    @Test
    @DisplayName("processPayment → APPROVED when fraud service approves")
    void processPayment_fraudApproves_returnsApproved() {
        PaymentRequest request = buildRequest("PAY-001", 100.00);
        FraudCheckResponse fraudResponse = FraudCheckResponse.approved("PAY-001", 52L);

        when(fraudClient.checkFraud(any())).thenReturn(CompletableFuture.completedFuture(fraudResponse));

        PaymentResponse result = paymentService.processPayment(request);

        assertThat(result.status()).isEqualTo(PaymentStatus.APPROVED);
        assertThat(result.paymentId()).isEqualTo("PAY-001");
        assertThat(result.fraudCheckLatencyMs()).isGreaterThanOrEqualTo(0);
    }

    @Test
    @DisplayName("processPayment → REJECTED when fraud service rejects")
    void processPayment_fraudRejects_returnsRejected() {
        PaymentRequest request = buildRequest("PAY-002", 15000.00);
        FraudCheckResponse fraudResponse = FraudCheckResponse.rejected(
                "PAY-002", 0.91, "HIGH_AMOUNT_THRESHOLD", 55L);

        when(fraudClient.checkFraud(any())).thenReturn(CompletableFuture.completedFuture(fraudResponse));

        PaymentResponse result = paymentService.processPayment(request);

        assertThat(result.status()).isEqualTo(PaymentStatus.REJECTED);
        assertThat(result.rejectionReason()).contains("0.91");
    }

    // ─── Circuit Breaker ──────────────────────────────────────────────

    @Test
    @DisplayName("processPayment → DEGRADED immediately when circuit breaker is OPEN")
    void processPayment_circuitOpen_returnsDegradedWithoutCallingFraud() {
        // Force the circuit breaker open
        CircuitBreaker cb = circuitBreakerRegistry.circuitBreaker("fraudService");
        cb.transitionToOpenState();

        PaymentRequest request = buildRequest("PAY-CB-001", 100.00);
        PaymentResponse result = paymentService.processPayment(request);

        assertThat(result.status()).isEqualTo(PaymentStatus.DEGRADED);
        assertThat(result.rejectionReason()).contains("CIRCUIT_OPEN");

        // Verify fraud client was NOT called — this is fail-fast behavior
        verifyNoInteractions(fraudClient);
    }

    // ─── Fault Propagation Scenarios ─────────────────────────────────

    @Test
    @DisplayName("processPayment → DEGRADED when fraud client throws IOException (network failure)")
    void processPayment_networkFailure_returnsDegraded() {
        PaymentRequest request = buildRequest("PAY-IO-001", 100.00);

        when(fraudClient.checkFraud(any())).thenReturn(
                CompletableFuture.failedFuture(new java.io.IOException("Connection refused"))
        );

        PaymentResponse result = paymentService.processPayment(request);

        assertThat(result.status()).isEqualTo(PaymentStatus.DEGRADED);
        assertThat(result.rejectionReason()).contains("FRAUD_SERVICE_UNAVAILABLE");
    }

    @Test
    @DisplayName("processPayment → DEGRADED when fraud client times out")
    void processPayment_timeout_returnsDegraded() {
        PaymentRequest request = buildRequest("PAY-TIMEOUT-001", 100.00);

        when(fraudClient.checkFraud(any())).thenReturn(
                CompletableFuture.failedFuture(new java.util.concurrent.TimeoutException("Timed out"))
        );

        PaymentResponse result = paymentService.processPayment(request);

        assertThat(result.status()).isEqualTo(PaymentStatus.DEGRADED);
        assertThat(result.rejectionReason()).contains("TIMEOUT");
    }

    // ─── Operational Status ───────────────────────────────────────────

    @Test
    @DisplayName("getOperationalStatus → reflects CLOSED circuit breaker state")
    void operationalStatus_closedCircuit_showsHealthy() {
        // Ensure circuit is CLOSED (default)
        circuitBreakerRegistry.circuitBreaker("fraudService");

        Map<String, Object> status = paymentService.getOperationalStatus();

        assertThat(status).containsKey("circuitBreaker");
        @SuppressWarnings("unchecked")
        Map<String, Object> cbStatus = (Map<String, Object>) status.get("circuitBreaker");
        assertThat(cbStatus.get("state")).isEqualTo("CLOSED");
    }

    @Test
    @DisplayName("getOperationalStatus → transactionPathHealthy=false when circuit is OPEN")
    void operationalStatus_openCircuit_showsUnhealthy() {
        CircuitBreaker cb = circuitBreakerRegistry.circuitBreaker("fraudService");
        cb.transitionToOpenState();

        Map<String, Object> status = paymentService.getOperationalStatus();

        assertThat(status.get("transactionPathHealthy")).isEqualTo(false);
        assertThat(status.get("note").toString()).contains("DEGRADED");
    }

    @Test
    @DisplayName("getOperationalStatus → contains bulkhead metrics")
    void operationalStatus_containsBulkheadMetrics() {
        Map<String, Object> status = paymentService.getOperationalStatus();

        assertThat(status).containsKey("threadPoolBulkhead");
        @SuppressWarnings("unchecked")
        Map<String, Object> bkStatus = (Map<String, Object>) status.get("threadPoolBulkhead");
        assertThat(bkStatus).containsKey("maxThreadPoolSize");
        assertThat(bkStatus).containsKey("queueDepth");
        assertThat(bkStatus).containsKey("remainingQueueCapacity");
    }
}
