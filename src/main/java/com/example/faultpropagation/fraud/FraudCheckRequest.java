package com.example.faultpropagation.fraud;

import java.math.BigDecimal;

/**
 * Request payload sent from Payment Service to Fraud Service.
 *
 * <p>In production this would include device fingerprint, geolocation, velocity
 * signals, and tokenized card metadata. The fields here are the minimum required
 * to demonstrate the latency propagation pattern.
 */
public record FraudCheckRequest(
        String paymentId,
        String accountId,
        BigDecimal amount,
        String currency,
        String merchantId
) {}
