package com.example.faultpropagation.fraud;

import io.github.resilience4j.bulkhead.annotation.Bulkhead;
import io.github.resilience4j.circuitbreaker.annotation.CircuitBreaker;
import io.github.resilience4j.timelimiter.annotation.TimeLimiter;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.client.WebClient;
import org.springframework.web.reactive.function.client.WebClientResponseException;

import java.time.Duration;
import java.util.concurrent.CompletableFuture;

/**
 * HTTP client for the Fraud Service.
 *
 * <h2>Resilience4j Decoration Stack</h2>
 * <pre>
 *   checkFraud(request)
 *       │
 *       ├─ @TimeLimiter("fraudService")       ← wraps the CompletableFuture; cancels if > 2s
 *       ├─ @CircuitBreaker("fraudService")    ← records outcomes; opens on failure threshold
 *       └─ @Bulkhead(type=THREADPOOL)         ← submits to isolated thread pool; rejects if full
 *           │
 *           └──► POST http://localhost:8080/fraud/check
 * </pre>
 *
 * <h2>Why CompletableFuture?</h2>
 * {@code @TimeLimiter} requires an async return type ({@code CompletableFuture} or Reactor types).
 * The calling code in {@link com.example.faultpropagation.payment.PaymentService} blocks on the
 * future, keeping the API synchronous from the controller's perspective while allowing Resilience4j
 * to enforce the time limit on the bulkhead's thread pool thread — not on the Tomcat request thread.
 *
 * <h2>Fault Isolation</h2>
 * Without the bulkhead, each slow Fraud Service call occupies a Tomcat thread for up to 3000ms.
 * With the bulkhead, slow calls occupy only the bulkhead's dedicated thread pool. The Tomcat thread
 * is released as soon as the future is returned (async dispatch), which prevents thread exhaustion
 * from propagating up to the HTTP layer.
 */
@Component
public class FraudClient {

    private static final Logger log = LoggerFactory.getLogger(FraudClient.class);

    private static final String INSTANCE_NAME = "fraudService";

    private final WebClient webClient;

    public FraudClient(
            WebClient.Builder webClientBuilder,
            @Value("${fraud-service.base-url:http://localhost:8080}") String fraudServiceBaseUrl) {
        this.webClient = webClientBuilder
                .baseUrl(fraudServiceBaseUrl)
                .defaultHeader("Content-Type", "application/json")
                .defaultHeader("Accept", "application/json")
                .codecs(configurer -> configurer.defaultCodecs().maxInMemorySize(256 * 1024))
                .build();
    }

    /**
     * Send a fraud check request to the Fraud Service.
     *
     * <p>This method is annotated with all three Resilience4j decorators. The order of
     * application (innermost to outermost in execution) is:
     * <ol>
     *   <li>ThreadPoolBulkhead — execution moves to bulkhead thread pool</li>
     *   <li>CircuitBreaker — tracks success/failure/slow-call rates</li>
     *   <li>TimeLimiter — cancels the CompletableFuture if it takes too long</li>
     * </ol>
     *
     * @param request the fraud check payload
     * @return a CompletableFuture that resolves to a fraud decision
     * @throws io.github.resilience4j.bulkhead.BulkheadFullException if bulkhead is saturated
     * @throws io.github.resilience4j.circuitbreaker.CallNotPermittedException if circuit is open
     * @throws java.util.concurrent.TimeoutException if the call exceeds the time limit
     */
    @TimeLimiter(name = INSTANCE_NAME)
    @CircuitBreaker(name = INSTANCE_NAME)
    @Bulkhead(name = INSTANCE_NAME, type = Bulkhead.Type.THREADPOOL)
    public CompletableFuture<FraudCheckResponse> checkFraud(FraudCheckRequest request) {
        log.debug("Initiating fraud check paymentId={} via WebClient", request.paymentId());

        return webClient.post()
                .uri("/fraud/check")
                .bodyValue(request)
                .retrieve()
                .bodyToMono(FraudCheckResponse.class)
                .timeout(Duration.ofSeconds(4)) // WebClient-level safety net (wider than TimeLimiter)
                .doOnSuccess(response -> log.debug(
                        "Fraud response received paymentId={} decision={} processingTimeMs={}",
                        response.paymentId(), response.decision(), response.processingTimeMs()))
                .doOnError(e -> log.warn(
                        "Fraud check error paymentId={} errorType={}",
                        request.paymentId(), e.getClass().getSimpleName()))
                .toFuture();
    }

    /**
     * Fallback invoked by Resilience4j when the primary call fails due to any resilience
     * exception. The exception type determines the reason string in the DEGRADED response.
     *
     * <p>Note: fallback methods must have the same return type and accept the exception as
     * the last parameter.
     */
    public CompletableFuture<FraudCheckResponse> checkFraudFallback(
            FraudCheckRequest request, Throwable throwable) {
        log.warn("Fraud client fallback triggered paymentId={} reason={}",
                request.paymentId(), throwable.getClass().getSimpleName());
        // Re-throw so PaymentService can record the precise failure type in the response
        return CompletableFuture.failedFuture(throwable);
    }
}
