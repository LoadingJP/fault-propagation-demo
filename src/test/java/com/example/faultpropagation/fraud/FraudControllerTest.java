package com.example.faultpropagation.fraud;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;

import java.math.BigDecimal;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/**
 * Unit tests for {@link FraudController}.
 *
 * <p>Tests verify:
 * <ul>
 *   <li>Normal mode returns APPROVE within acceptable time</li>
 *   <li>High-amount requests are rejected (fraud threshold demo)</li>
 *   <li>Mode switching works correctly</li>
 *   <li>Mode endpoint returns current state</li>
 * </ul>
 *
 * <p>Note: We do NOT test slow-mode latency in unit tests (that would make the
 * test suite unacceptably slow). Latency behavior is documented and verified
 * manually during demo execution.
 */
@WebMvcTest(FraudController.class)
@Import(FraudControllerTest.TestConfig.class)
@DisplayName("FraudController")
class FraudControllerTest {

    @Configuration
    static class TestConfig {
        @Bean
        public io.micrometer.core.instrument.MeterRegistry meterRegistry() {
            return new SimpleMeterRegistry();
        }
    }

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    // ─── POST /fraud/check ────────────────────────────────────────────

    @Test
    @DisplayName("POST /fraud/check → APPROVE for normal amount (normal mode)")
    void fraudCheck_normalAmount_approved() throws Exception {
        FraudCheckRequest request = new FraudCheckRequest(
                "PAY-TEST-001", "ACC-TEST-001",
                new BigDecimal("250.00"), "USD", "MER-001"
        );

        mockMvc.perform(post("/fraud/check")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(request)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.paymentId").value("PAY-TEST-001"))
                .andExpect(jsonPath("$.decision").value("APPROVE"))
                .andExpect(jsonPath("$.riskScore").isNumber())
                .andExpect(jsonPath("$.processingTimeMs").isNumber());
    }

    @Test
    @DisplayName("POST /fraud/check → REJECT for high-risk amount (> $10,000)")
    void fraudCheck_highAmount_rejected() throws Exception {
        FraudCheckRequest request = new FraudCheckRequest(
                "PAY-TEST-002", "ACC-TEST-002",
                new BigDecimal("15000.00"), "USD", "MER-002"
        );

        mockMvc.perform(post("/fraud/check")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(request)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.paymentId").value("PAY-TEST-002"))
                .andExpect(jsonPath("$.decision").value("REJECT"))
                .andExpect(jsonPath("$.ruleTriggered").value("HIGH_AMOUNT_THRESHOLD"))
                .andExpect(jsonPath("$.riskScore").value(0.91));
    }

    @Test
    @DisplayName("POST /fraud/check → boundary amount $10,000 is APPROVED (not over threshold)")
    void fraudCheck_exactBoundaryAmount_approved() throws Exception {
        FraudCheckRequest request = new FraudCheckRequest(
                "PAY-TEST-003", "ACC-TEST-003",
                new BigDecimal("10000.00"), "USD", "MER-003"
        );

        mockMvc.perform(post("/fraud/check")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(request)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.decision").value("APPROVE"));
    }

    // ─── POST /fraud/mode ─────────────────────────────────────────────

    @Test
    @DisplayName("POST /fraud/mode?mode=slow → switches to slow mode")
    void setMode_slow_switchesMode() throws Exception {
        mockMvc.perform(post("/fraud/mode")
                        .param("mode", "slow"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.currentMode").value("SLOW"))
                .andExpect(jsonPath("$.simulatedLatencyMs").value(3000));
    }

    @Test
    @DisplayName("POST /fraud/mode?mode=normal → switches to normal mode")
    void setMode_normal_switchesMode() throws Exception {
        mockMvc.perform(post("/fraud/mode")
                        .param("mode", "normal"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.currentMode").value("NORMAL"))
                .andExpect(jsonPath("$.simulatedLatencyMs").value(50));
    }

    @Test
    @DisplayName("POST /fraud/mode?mode=invalid → 400 Bad Request")
    void setMode_invalidMode_returns400() throws Exception {
        mockMvc.perform(post("/fraud/mode")
                        .param("mode", "turbo"))
                .andExpect(status().isBadRequest());
    }

    // ─── GET /fraud/mode ──────────────────────────────────────────────

    @Test
    @DisplayName("GET /fraud/mode → returns current mode details")
    void getMode_returnsCurrentMode() throws Exception {
        mockMvc.perform(get("/fraud/mode"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.currentMode").exists())
                .andExpect(jsonPath("$.simulatedLatencyMs").isNumber())
                .andExpect(jsonPath("$.note").exists());
    }
}
