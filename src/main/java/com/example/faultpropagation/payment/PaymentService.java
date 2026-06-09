package com.example.faultpropagation.payment;

import com.example.faultpropagation.fraud.FraudCheckRequest;
import com.example.faultpropagation.fraud.FraudCheckResponse;
import com.example.faultpropagation.fraud.FraudClient;
import io.github.resilience4j.bulkhead.BulkheadRegistry;
import io.github.resilience4j.bulkhead.ThreadPoolBulkhead;
import io.github.resilience4j.bulkhead.ThreadPoolBulkheadRegistry;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.CompletionException;

/**
 * Core payment orchestration service.
 *
 * <h2>Resilience Architecture</h2>
 * <pre>
 *   PaymentService
 *       │
 *       ├─ TimeLimiter (2s)        ← caps max wait per call
 *       ├─ CircuitBreaker          ← opens after sustained failures
 *       ├─ ThreadPoolBulkhead      ← limits concurrent downstream calls
 *       │
 *       └──► FraudClient ──► Fraud Service
 * </pre>
 *
 * <h2>Without Resilience4j (baseline)</h2>
 * Each payment request occupies a Tomcat thread for the duration of the Fraud Service
 * call. At 3000ms latency, 200 concurrent requests exhaust the default Tomcat thread
 * pool (200 threads), causing new requests to queue indefinitely.
 *
 * <h2>With Resilience4j (protected)</h2>
 * The ThreadPoolBulkhead caps concurrent Fraud Service calls at {@code maxConcurrent}.
 * Excess requests fail fast with BulkheadFullException → DEGRADED response.
 * The CircuitBreaker tracks the failure rate; once it opens, all calls fail fast
 * without touching the Fraud Service at all.
 */
@Service
public class PaymentService {

    private static final Logger log = LoggerFactory.getLogger(PaymentService.class);

    private static final String RESILIENCE4J_INSTANCE = "fraudService";

    private final FraudClient fraudClient;
    private final CircuitBreakerRegistry circuitBreakerRegistry;
    private final ThreadPoolBulkheadRegistry threadPoolBulkheadRegistry;

    public PaymentService(
            FraudClient fraudClient,
            CircuitBreakerRegistry circuitBreakerRegistry,
            ThreadPoolBulkheadRegistry threadPoolBulkheadRegistry) {
        this.fraudClient = fraudClient;
        this.circuitBreakerRegistry = circuitBreakerRegistry;
        this.threadPoolBulkheadRegistry = threadPoolBulkheadRegistry;
    }

    /**
     * Process a payment request.
     *
     * <p>The Fraud Service call is wrapped with a ThreadPoolBulkhead + CircuitBreaker.
     * A fallback is triggered on any resilience exception, returning a DEGRADED response
     * rather than propagating the failure up the call stack.
     *
     * <p>This design prevents thread exhaustion while making the degradation explicit
     * and observable (via metrics and the DEGRADED status in the response).
     */
    public PaymentResponse processPayment(PaymentRequest request) {
        CircuitBreaker cb = circuitBreakerRegistry.circuitBreaker(RESILIENCE4J_INSTANCE);
        ThreadPoolBulkhead bulkhead = threadPoolBulkheadRegistry.bulkhead(RESILIENCE4J_INSTANCE);

        log.debug("Circuit breaker state={} bulkhead queue_depth={}",
                cb.getState(),
                bulkhead.getMetrics().getQueueDepth());

        // Fail-fast if circuit is open (do not touch the bulkhead thread pool)
        if (cb.getState() == CircuitBreaker.State.OPEN) {
            log.warn("Circuit breaker OPEN for fraudService — returning DEGRADED paymentId={}",
                    request.paymentId());
            return PaymentResponse.degraded(
                    request.paymentId(), request.amount(), request.currency(),
                    "CIRCUIT_OPEN: Fraud service unavailable");
        }

        long fraudStart = System.currentTimeMillis();
        try {
            FraudCheckRequest fraudRequest = new FraudCheckRequest(
                    request.paymentId(),
                    request.accountId(),
                    request.amount(),
                    request.currency(),
                    request.merchantId()
            );

            // This call is wrapped by the bulkhead and circuit breaker via FraudClient annotations
            FraudCheckResponse fraudResponse = fraudClient.checkFraud(fraudRequest).join();
            long fraudLatencyMs = System.currentTimeMillis() - fraudStart;

            log.debug("Fraud check completed paymentId={} decision={} latencyMs={}",
                    request.paymentId(), fraudResponse.decision(), fraudLatencyMs);

            return switch (fraudResponse.decision()) {
                case APPROVE -> PaymentResponse.approved(
                        request.paymentId(), request.amount(), request.currency(),
                        fraudLatencyMs, fraudResponse.decision().name());
                case REJECT -> PaymentResponse.rejected(
                        request.paymentId(), request.amount(), request.currency(),
                        fraudLatencyMs, "Fraud signal: " + fraudResponse.riskScore());
            };

        } catch (CompletionException ce) {
            // Unwrap async exceptions from the bulkhead executor
            return handleFraudException(request, ce.getCause(), System.currentTimeMillis() - fraudStart);
        } catch (Exception e) {
            return handleFraudException(request, e, System.currentTimeMillis() - fraudStart);
        }
    }

    private PaymentResponse handleFraudException(PaymentRequest request, Throwable cause, long elapsedMs) {
        String causeType = cause != null ? cause.getClass().getSimpleName() : "Unknown";
        log.error("Fraud check failed paymentId={} cause={} elapsedMs={}",
                request.paymentId(), causeType, elapsedMs);

        String reason = switch (causeType) {
            case "BulkheadFullException"             -> "BULKHEAD_FULL: Too many concurrent fraud checks";
            case "CallNotPermittedException"         -> "CIRCUIT_OPEN: Fraud service circuit breaker open";
            case "TimeoutException", "TimeLimiterExceededException" ->
                    "TIMEOUT: Fraud service did not respond within SLA";
            default -> "FRAUD_SERVICE_UNAVAILABLE: " + causeType;
        };

        return PaymentResponse.degraded(request.paymentId(), request.amount(), request.currency(), reason);
    }

    /**
     * Returns a snapshot of the resilience layer's operational state.
     *
     * <p>This is the data that makes the invisible visible — /actuator/health will
     * show UP while this may reveal OPEN circuit breakers or high bulkhead utilization.
     */
    public Map<String, Object> getOperationalStatus() {
        CircuitBreaker cb = circuitBreakerRegistry.circuitBreaker(RESILIENCE4J_INSTANCE);
        ThreadPoolBulkhead bulkhead = threadPoolBulkheadRegistry.bulkhead(RESILIENCE4J_INSTANCE);

        CircuitBreaker.Metrics cbMetrics = cb.getMetrics();
        ThreadPoolBulkhead.Metrics bkMetrics = bulkhead.getMetrics();

        Map<String, Object> status = new LinkedHashMap<>();
        status.put("component", "PaymentService");
        status.put("fraudServiceInstance", RESILIENCE4J_INSTANCE);

        Map<String, Object> circuitBreakerStatus = new LinkedHashMap<>();
        circuitBreakerStatus.put("state", cb.getState().name());
        circuitBreakerStatus.put("failureRate", cbMetrics.getFailureRate() + "%");
        circuitBreakerStatus.put("slowCallRate", cbMetrics.getSlowCallRate() + "%");
        circuitBreakerStatus.put("bufferedCalls", cbMetrics.getNumberOfBufferedCalls());
        circuitBreakerStatus.put("failedCalls", cbMetrics.getNumberOfFailedCalls());
        circuitBreakerStatus.put("successfulCalls", cbMetrics.getNumberOfSuccessfulCalls());
        status.put("circuitBreaker", circuitBreakerStatus);

        Map<String, Object> bulkheadStatus = new LinkedHashMap<>();
        bulkheadStatus.put("coreThreadPoolSize", bkMetrics.getCoreThreadPoolSize());
        bulkheadStatus.put("maxThreadPoolSize", bkMetrics.getMaximumThreadPoolSize());
        bulkheadStatus.put("activeThreadCount", bkMetrics.getThreadPoolSize());
        bulkheadStatus.put("queueDepth", bkMetrics.getQueueDepth());
        bulkheadStatus.put("queueCapacity", bkMetrics.getQueueCapacity());
        bulkheadStatus.put("remainingQueueCapacity", bkMetrics.getRemainingQueueCapacity());
        bulkheadStatus.put("utilization", bkMetrics.getQueueDepth() + "/" + bkMetrics.getQueueCapacity());
        status.put("threadPoolBulkhead", bulkheadStatus);

        // The key research insight: infrastructure says UP, but transaction path may be degraded
        boolean transactionPathHealthy = cb.getState() == CircuitBreaker.State.CLOSED
                && bkMetrics.getRemainingQueueCapacity() > 0;
        status.put("transactionPathHealthy", transactionPathHealthy);
        status.put("note", transactionPathHealthy
                ? "Transaction path nominal"
                : "DEGRADED: Infrastructure may report healthy while transaction path is impaired");

        return status;
    }
}
