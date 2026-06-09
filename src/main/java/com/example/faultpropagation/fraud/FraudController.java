package com.example.faultpropagation.fraud;

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.time.Instant;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Simulated Fraud Service controller.
 *
 * <p>This controller models a downstream fraud-scoring service with two operating modes:
 * <ul>
 *   <li><b>normal</b>: ~50ms latency, representing a healthy ML inference service</li>
 *   <li><b>slow</b>: ~3000ms latency, representing GC pause, overload, or cold start</li>
 * </ul>
 *
 * <h2>Why Simulate in the Same Process?</h2>
 * Running both services in the same Spring Boot application simplifies local reproduction
 * while preserving the HTTP round-trip, which is the mechanism through which latency
 * propagates in production. The thread blocking behavior is identical whether the Fraud
 * Service runs in-process or across a network.
 *
 * <h2>Mode Switching</h2>
 * <pre>
 *   # Switch to slow mode (simulate degraded dependency)
 *   curl -X POST "http://localhost:8080/fraud/mode?mode=slow"
 *
 *   # Return to normal mode
 *   curl -X POST "http://localhost:8080/fraud/mode?mode=normal"
 * </pre>
 */
@RestController
@RequestMapping("/fraud")
public class FraudController {

    private static final Logger log = LoggerFactory.getLogger(FraudController.class);

    /** Normal processing latency — represents healthy ML inference (50ms). */
    private static final long NORMAL_LATENCY_MS = 50L;

    /**
     * Degraded processing latency — represents a pathological downstream condition.
     *
     * <p>3000ms is deliberately chosen to exceed typical HTTP timeouts (1s–2s) and to
     * be long enough that even a small number of concurrent requests can saturate a
     * default Tomcat thread pool (200 threads × 3s = 600 thread-seconds capacity).
     */
    private static final long SLOW_LATENCY_MS = 3_000L;

    /** Small jitter added to latency to make traces more realistic. */
    private static final long JITTER_MS = 10L;

    public enum FraudMode { NORMAL, SLOW }

    private final AtomicReference<FraudMode> currentMode = new AtomicReference<>(FraudMode.NORMAL);

    private final MeterRegistry meterRegistry;

    public FraudController(MeterRegistry meterRegistry) {
        this.meterRegistry = meterRegistry;
    }

    /**
     * Evaluate a payment for fraud signals.
     *
     * <p>Latency is injected via {@link Thread#sleep(long)} to simulate blocking I/O
     * (database query, model inference, external API call) — the most common real-world
     * cause of slow downstream dependencies. CPU remains near zero during the sleep,
     * which is why infrastructure metrics do not reflect the degradation.
     */
    @PostMapping("/check")
    public ResponseEntity<FraudCheckResponse> checkFraud(@RequestBody FraudCheckRequest request) {
        FraudMode mode = currentMode.get();
        long targetLatencyMs = (mode == FraudMode.NORMAL) ? NORMAL_LATENCY_MS : SLOW_LATENCY_MS;
        long jitter = (long) (Math.random() * JITTER_MS);
        long totalLatencyMs = targetLatencyMs + jitter;

        log.debug("Processing fraud check paymentId={} mode={} simulatedLatencyMs={}",
                request.paymentId(), mode, totalLatencyMs);

        Timer.Sample timerSample = Timer.start(meterRegistry);

        try {
            // This sleep is the core mechanism of fault propagation:
            // The calling thread is blocked here, consuming a thread slot without doing work.
            Thread.sleep(totalLatencyMs);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            log.warn("Fraud check interrupted paymentId={}", request.paymentId());
            return ResponseEntity.status(503).build();
        } finally {
            timerSample.stop(Timer.builder("fraud.check.duration")
                    .description("Fraud check processing time")
                    .tag("mode", mode.name().toLowerCase())
                    .register(meterRegistry));
        }

        // Deterministic fraud decision: amounts > $10,000 trigger rejection for demo purposes
        FraudCheckResponse response;
        if (request.amount() != null && request.amount().doubleValue() > 10_000.00) {
            response = FraudCheckResponse.rejected(
                    request.paymentId(),
                    0.91,
                    "HIGH_AMOUNT_THRESHOLD",
                    totalLatencyMs
            );
        } else {
            response = FraudCheckResponse.approved(request.paymentId(), totalLatencyMs);
        }

        log.debug("Fraud decision paymentId={} decision={} riskScore={}",
                request.paymentId(), response.decision(), response.riskScore());

        return ResponseEntity.ok(response);
    }

    /**
     * Switch the Fraud Service operating mode.
     *
     * @param mode "normal" or "slow"
     */
    @PostMapping("/mode")
    public ResponseEntity<Map<String, Object>> setMode(@RequestParam String mode) {
        FraudMode newMode = switch (mode.toLowerCase().trim()) {
            case "normal" -> FraudMode.NORMAL;
            case "slow"   -> FraudMode.SLOW;
            default -> throw new IllegalArgumentException("Invalid mode: " + mode + ". Use 'normal' or 'slow'");
        };

        FraudMode previous = currentMode.getAndSet(newMode);
        log.info("Fraud service mode changed: {} → {}", previous, newMode);

        return ResponseEntity.ok(Map.of(
                "previousMode", previous.name(),
                "currentMode", newMode.name(),
                "simulatedLatencyMs", newMode == FraudMode.NORMAL ? NORMAL_LATENCY_MS : SLOW_LATENCY_MS,
                "changedAt", Instant.now().toString(),
                "note", newMode == FraudMode.SLOW
                        ? "Thread blocking active — observe /actuator/health vs /payments/status"
                        : "Normal operation restored"
        ));
    }

    /**
     * Returns current Fraud Service operating parameters.
     */
    @GetMapping("/mode")
    public ResponseEntity<Map<String, Object>> getMode() {
        FraudMode mode = currentMode.get();
        return ResponseEntity.ok(Map.of(
                "currentMode", mode.name(),
                "simulatedLatencyMs", mode == FraudMode.NORMAL ? NORMAL_LATENCY_MS : SLOW_LATENCY_MS,
                "note", mode == FraudMode.SLOW
                        ? "DEGRADED: Fraud service is simulating high latency"
                        : "NORMAL: Fraud service operating within SLA"
        ));
    }
}
