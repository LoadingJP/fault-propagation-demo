package com.example.faultpropagation.payment;

import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

import java.math.BigDecimal;
import java.util.UUID;

/**
 * Inbound payment authorization request.
 *
 * <p>In a production system this would carry tokenized card data, merchant details,
 * and risk signals. Here it carries the minimum fields required to route a fraud-check
 * call and demonstrate latency propagation.
 */
public record PaymentRequest(

        @NotBlank(message = "paymentId must not be blank")
        String paymentId,

        @NotBlank(message = "accountId must not be blank")
        String accountId,

        @NotNull(message = "amount must not be null")
        @DecimalMin(value = "0.01", message = "amount must be positive")
        BigDecimal amount,

        @NotBlank(message = "currency must not be blank")
        @Size(min = 3, max = 3, message = "currency must be ISO-4217 (3 chars)")
        String currency,

        /** Optional merchant descriptor, forwarded to fraud scoring. */
        String merchantId
) {
    /** Factory helper for tests. */
    public static PaymentRequest sample() {
        return new PaymentRequest(
                UUID.randomUUID().toString(),
                "ACC-" + UUID.randomUUID().toString().substring(0, 8).toUpperCase(),
                new BigDecimal("250.00"),
                "USD",
                "MER-DEMO-001"
        );
    }
}
