package com.example.faultpropagation.payment;

/**
 * Lifecycle states for a payment authorization attempt.
 *
 * <p>{@code DEGRADED} is a distinct terminal state — it differs from {@code REJECTED}
 * (which is a deliberate fraud decision) in that it represents a systemic failure
 * to obtain a fraud decision at all. This distinction is critical for:
 * <ul>
 *   <li>Alerting — DEGRADED events should page on-call, REJECTED events should not</li>
 *   <li>Retry logic — DEGRADED is potentially retryable, REJECTED is not</li>
 *   <li>Revenue impact reporting — DEGRADED directly measures fault-propagation cost</li>
 * </ul>
 */
public enum PaymentStatus {

    /** Fraud check passed; payment authorized. */
    APPROVED,

    /** Fraud check returned a positive fraud signal; payment denied. */
    REJECTED,

    /**
     * Fraud service unavailable (circuit open, bulkhead full, or timeout).
     * Payment could not be evaluated; no authorization issued.
     * This is the observable symptom of fault propagation.
     */
    DEGRADED
}
