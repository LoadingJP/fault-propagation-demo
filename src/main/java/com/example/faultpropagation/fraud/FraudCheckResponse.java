package com.example.faultpropagation.fraud;

import java.time.Instant;

/**
 * Response from the Fraud Service.
 *
 * <p>{@code riskScore} models a continuous 0.0–1.0 fraud probability estimate.
 * {@code processingTimeMs} is the self-reported latency of the Fraud Service,
 * included so callers can distinguish upstream latency from network latency.
 */
public record FraudCheckResponse(
        String paymentId,
        FraudDecision decision,
        double riskScore,
        String ruleTriggered,
        long processingTimeMs,
        Instant evaluatedAt
) {

    public enum FraudDecision {
        APPROVE,
        REJECT
    }

    /** Factory for tests and fallback scenarios. */
    public static FraudCheckResponse approved(String paymentId, long processingTimeMs) {
        return new FraudCheckResponse(
                paymentId,
                FraudDecision.APPROVE,
                0.04,
                "none",
                processingTimeMs,
                Instant.now()
        );
    }

    public static FraudCheckResponse rejected(String paymentId, double riskScore, String rule, long processingTimeMs) {
        return new FraudCheckResponse(
                paymentId,
                FraudDecision.REJECT,
                riskScore,
                rule,
                processingTimeMs,
                Instant.now()
        );
    }
}
