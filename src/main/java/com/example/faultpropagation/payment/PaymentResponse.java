package com.example.faultpropagation.payment;

import com.fasterxml.jackson.annotation.JsonInclude;

import java.math.BigDecimal;
import java.time.Instant;

/**
 * Outbound payment authorization result.
 *
 * <p>{@code fraudCheckLatencyMs} is included so callers can directly observe
 * how downstream latency propagates into the end-to-end response time.
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record PaymentResponse(

        String paymentId,
        PaymentStatus status,
        BigDecimal amount,
        String currency,

        /** Milliseconds spent waiting on the Fraud Service — the key observability signal. */
        long fraudCheckLatencyMs,

        /** Downstream fraud decision forwarded to the caller. */
        String fraudDecision,

        /** Non-null when status == REJECTED or DEGRADED. */
        String rejectionReason,

        Instant processedAt
) {

    public static PaymentResponse approved(
            String paymentId,
            BigDecimal amount,
            String currency,
            long fraudCheckLatencyMs,
            String fraudDecision) {

        return new PaymentResponse(
                paymentId,
                PaymentStatus.APPROVED,
                amount,
                currency,
                fraudCheckLatencyMs,
                fraudDecision,
                null,
                Instant.now()
        );
    }

    public static PaymentResponse rejected(
            String paymentId,
            BigDecimal amount,
            String currency,
            long fraudCheckLatencyMs,
            String reason) {

        return new PaymentResponse(
                paymentId,
                PaymentStatus.REJECTED,
                amount,
                currency,
                fraudCheckLatencyMs,
                "REJECTED",
                reason,
                Instant.now()
        );
    }

    /**
     * Degraded response — returned when the Fraud Service is circuit-broken or the
     * bulkhead is full. Represents a controlled fallback; the payment is not processed.
     */
    public static PaymentResponse degraded(
            String paymentId,
            BigDecimal amount,
            String currency,
            String reason) {

        return new PaymentResponse(
                paymentId,
                PaymentStatus.DEGRADED,
                amount,
                currency,
                -1L,
                "UNAVAILABLE",
                reason,
                Instant.now()
        );
    }
}
