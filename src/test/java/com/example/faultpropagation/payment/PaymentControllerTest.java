package com.example.faultpropagation.payment;

import com.example.faultpropagation.metrics.PaymentMetrics;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;

import java.math.BigDecimal;
import java.time.Instant;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/**
 * Unit tests for {@link PaymentController}.
 *
 * <p>These tests verify HTTP semantics (status codes, response bodies, validation)
 * without exercising the Resilience4j stack — that is covered in integration tests.
 */
@WebMvcTest(PaymentController.class)
@DisplayName("PaymentController")
class PaymentControllerTest {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @MockBean
    private PaymentService paymentService;

    @MockBean
    private PaymentMetrics paymentMetrics;

    // ─── POST /payments ───────────────────────────────────────────────

    @Test
    @DisplayName("POST /payments → 200 OK when payment is APPROVED")
    void processPayment_approved_returns200() throws Exception {
        PaymentRequest request = PaymentRequest.sample();
        PaymentResponse response = PaymentResponse.approved(
                request.paymentId(), request.amount(), request.currency(), 52L, "APPROVE");

        when(paymentService.processPayment(any())).thenReturn(response);

        mockMvc.perform(post("/payments")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(request)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.paymentId").value(request.paymentId()))
                .andExpect(jsonPath("$.status").value("APPROVED"))
                .andExpect(jsonPath("$.fraudCheckLatencyMs").value(52));
    }

    @Test
    @DisplayName("POST /payments → 422 Unprocessable Entity when payment is REJECTED")
    void processPayment_rejected_returns422() throws Exception {
        PaymentRequest request = PaymentRequest.sample();
        PaymentResponse response = PaymentResponse.rejected(
                request.paymentId(), request.amount(), request.currency(),
                48L, "Fraud signal: 0.91");

        when(paymentService.processPayment(any())).thenReturn(response);

        mockMvc.perform(post("/payments")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(request)))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.status").value("REJECTED"))
                .andExpect(jsonPath("$.rejectionReason").exists());
    }

    @Test
    @DisplayName("POST /payments → 503 Service Unavailable when payment is DEGRADED (fault propagation)")
    void processPayment_degraded_returns503() throws Exception {
        PaymentRequest request = PaymentRequest.sample();
        PaymentResponse response = PaymentResponse.degraded(
                request.paymentId(), request.amount(), request.currency(),
                "CIRCUIT_OPEN: Fraud service unavailable");

        when(paymentService.processPayment(any())).thenReturn(response);

        mockMvc.perform(post("/payments")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(request)))
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.status").value("DEGRADED"))
                .andExpect(jsonPath("$.rejectionReason").value("CIRCUIT_OPEN: Fraud service unavailable"));
    }

    @Test
    @DisplayName("POST /payments → 400 Bad Request when paymentId is blank")
    void processPayment_missingPaymentId_returns400() throws Exception {
        String invalidJson = """
                {
                  "paymentId": "",
                  "accountId": "ACC-123",
                  "amount": 100.00,
                  "currency": "USD"
                }
                """;

        mockMvc.perform(post("/payments")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(invalidJson))
                .andExpect(status().isBadRequest());
    }

    @Test
    @DisplayName("POST /payments → 400 Bad Request when amount is negative")
    void processPayment_negativeAmount_returns400() throws Exception {
        String invalidJson = """
                {
                  "paymentId": "PAY-001",
                  "accountId": "ACC-123",
                  "amount": -50.00,
                  "currency": "USD"
                }
                """;

        mockMvc.perform(post("/payments")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(invalidJson))
                .andExpect(status().isBadRequest());
    }

    @Test
    @DisplayName("POST /payments → 400 Bad Request when currency is invalid length")
    void processPayment_invalidCurrency_returns400() throws Exception {
        String invalidJson = """
                {
                  "paymentId": "PAY-001",
                  "accountId": "ACC-123",
                  "amount": 100.00,
                  "currency": "USDC"
                }
                """;

        mockMvc.perform(post("/payments")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(invalidJson))
                .andExpect(status().isBadRequest());
    }

    // ─── GET /payments/status ─────────────────────────────────────────

    @Test
    @DisplayName("GET /payments/status → 200 OK with operational details")
    void operationalStatus_returns200WithDetails() throws Exception {
        when(paymentService.getOperationalStatus()).thenReturn(
                java.util.Map.of(
                        "component", "PaymentService",
                        "transactionPathHealthy", true
                )
        );

        mockMvc.perform(get("/payments/status"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.component").value("PaymentService"))
                .andExpect(jsonPath("$.transactionPathHealthy").value(true));
    }
}
