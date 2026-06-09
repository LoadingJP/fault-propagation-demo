package com.example.faultpropagation.payment;

import com.example.faultpropagation.metrics.PaymentMetrics;
import jakarta.validation.Valid;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.Map;

/**
 * REST controller exposing payment authorization.
 *
 * <h2>Endpoints</h2>
 * <pre>
 *   POST /payments          — submit a payment for fraud screening + authorization
 *   GET  /payments/status   — operational status summary (thread pool, circuit state)
 * </pre>
 *
 * <h2>Observable Failure Propagation</h2>
 * Under normal Fraud Service latency (50ms), this endpoint responds in ~55-70ms.
 * When the Fraud Service is degraded (3000ms) and Resilience4j protection is absent,
 * Tomcat's request threads park waiting for the downstream response. Under concurrent
 * load, the thread pool saturates and this endpoint queues — even though:
 * <ul>
 *   <li>/actuator/health → UP (Spring Boot health checks do not call Fraud Service)</li>
 *   <li>CPU utilization remains low (threads are blocked, not computing)</li>
 *   <li>Kubernetes readiness probe remains green (it hits /actuator/health)</li>
 * </ul>
 * This is the core failure mode this demo exists to illustrate.
 */
@RestController
@RequestMapping("/payments")
public class PaymentController {

    private static final Logger log = LoggerFactory.getLogger(PaymentController.class);

    private final PaymentService paymentService;
    private final PaymentMetrics paymentMetrics;

    public PaymentController(PaymentService paymentService, PaymentMetrics paymentMetrics) {
        this.paymentService = paymentService;
        this.paymentMetrics = paymentMetrics;
    }

    /**
     * Submit a payment for fraud screening and authorization.
     *
     * <p>This call is synchronous from the caller's perspective. Internally it may use
     * an async thread pool (bulkhead) to isolate the Fraud Service call, but the HTTP
     * response is not returned until a decision is available or a fallback is triggered.
     *
     * <p>HTTP status codes carry semantic meaning:
     * <ul>
     *   <li>200 — payment approved</li>
     *   <li>422 — payment rejected by fraud scoring</li>
     *   <li>503 — payment could not be evaluated (fault propagation / circuit open)</li>
     * </ul>
     */
    @PostMapping
    public ResponseEntity<PaymentResponse> processPayment(@Valid @RequestBody PaymentRequest request) {
        log.info("Received payment request paymentId={} accountId={} amount={} {}",
                request.paymentId(), request.accountId(), request.amount(), request.currency());

        long startNs = System.nanoTime();
        paymentMetrics.incrementActiveRequests();

        try {
            PaymentResponse response = paymentService.processPayment(request);
            long elapsedMs = (System.nanoTime() - startNs) / 1_000_000;

            paymentMetrics.recordRequestLatency(elapsedMs, response.status().name());

            log.info("Payment decision paymentId={} status={} fraudCheckLatencyMs={} totalElapsedMs={}",
                    response.paymentId(), response.status(), response.fraudCheckLatencyMs(), elapsedMs);

            return switch (response.status()) {
                case APPROVED  -> ResponseEntity.ok(response);
                case REJECTED  -> ResponseEntity.unprocessableEntity().body(response);
                case DEGRADED  -> ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).body(response);
            };

        } finally {
            paymentMetrics.decrementActiveRequests();
        }
    }

    /**
     * Returns operational status including circuit breaker state and bulkhead metrics.
     *
     * <p>This endpoint exists to make the invisible visible: while /actuator/health
     * shows UP, this endpoint may reveal OPEN circuit breakers or saturated bulkheads
     * — the true health of the transaction path.
     */
    @GetMapping("/status")
    public ResponseEntity<Map<String, Object>> operationalStatus() {
        return ResponseEntity.ok(paymentService.getOperationalStatus());
    }
}
