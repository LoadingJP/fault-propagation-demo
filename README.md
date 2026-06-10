# fault-propagation-demo

> Demonstrates how a slow downstream dependency creates transaction reliability problems in a cloud-native financial system, even when all infrastructure health indicators remain green.

---

## Table of Contents

1. [Research Purpose](#research-purpose)
2. [The Failure Mode](#the-failure-mode)
3. [Architecture](#architecture)
4. [Project Structure](#project-structure)
5. [Resilience4j Protection Stack](#resilience4j-protection-stack)
6. [Running the Demo](#running-the-demo)
7. [Experiment Guide](#experiment-guide)
8. [Validated Results](#validated-results)
9. [Metrics Reference](#metrics-reference)
10. [Why Kubernetes Stays Green](#why-kubernetes-stays-green)
11. [Key Takeaways](#key-takeaways)
12. [References](#references)

---

## Research Purpose

This project is a **runnable research artifact** for the paper:

> *"Advancing distributed transaction reliability in cloud-native financial systems through the development, application, and dissemination of fault isolation mechanisms, idempotency controls, and resilient event-processing patterns."*

It provides a concrete, executable demonstration of one of the most operationally dangerous failure modes in distributed payment systems: **latency amplification through downstream dependency degradation**, and the counterintuitive observation that this failure mode is invisible to standard infrastructure health checks.

The code is intentionally realistic. A distributed systems engineer familiar with Spring Boot, Resilience4j, or Micrometer should recognize the patterns and find the code usable as a direct reference or starting point.

---

## The Failure Mode

### Scenario

```
Client → Payment Service → Fraud Service
```

**Normal state:**
- Fraud Service responds in ~50ms
- Payment Service end-to-end latency: ~60ms
- Tomcat thread occupied for ~60ms per request

**Degraded state (3000ms Fraud Service latency):**
- Fraud Service responds in ~3000ms
- Payment Service end-to-end latency: ~3000ms
- Tomcat thread occupied for ~3000ms per request

### Thread Exhaustion Mathematics

With Tomcat's default thread pool of 200 threads:

```
Thread pool capacity = 200 threads
Under slow mode: each request holds a thread for ~3000ms

Throughput capacity = 200 threads / 3.0s = ~67 req/s maximum

At 100 req/s → queue grows without bound → requests begin timing out
```

Under load, this produces:
- **User experience**: requests hang, then time out
- **CPU**: near zero (threads are blocked in I/O, not computing)
- **Memory**: stable (threads are blocked, not allocating)
- **Kubernetes health probes**: ✅ UP
- **Load balancer health checks**: ✅ healthy
- **On-call alert from infrastructure monitoring**: 🔕 none

This is **silent failure propagation**.

### Why This Matters for Financial Systems

In a payment authorization flow, thread exhaustion means payment requests queue indefinitely. Revenue impact is direct:

```
Thread saturation → requests timeout → payments fail → revenue lost
```

A fraud scoring service degrading at 3am during low-traffic causes no immediate impact. The same degradation during peak traffic can take down the payment service.

---

## Architecture

### System Overview

```
┌─────────────────────────────────────────────────────────────┐
│                     fault-propagation-demo                  │
│                                                             │
│  ┌─────────────────────┐       ┌────────────────────────┐  │
│  │   Payment Service   │       │    Fraud Service       │  │
│  │                     │  HTTP │                        │  │
│  │ POST /payments ──────┼──────►  POST /fraud/check     │  │
│  │                     │       │                        │  │
│  │ ┌─────────────────┐ │       │  [normal mode: 50ms]   │  │
│  │ │  Resilience4j   │ │       │  [slow mode:  3000ms]  │  │
│  │ │  ─────────────  │ │       │                        │  │
│  │ │  TimeLimiter    │ │       │  POST /fraud/mode      │  │
│  │ │  CircuitBreaker │ │       │  GET  /fraud/mode      │  │
│  │ │  ThreadPoolBH   │ │       │                        │  │
│  │ └─────────────────┘ │       └────────────────────────┘  │
│  │                     │                                    │
│  │ GET /payments/status│                                    │
│  └─────────────────────┘                                    │
│                                                             │
│  ┌──────────────────────────────────────────────────────┐  │
│  │                    Actuator / Metrics                │  │
│  │  /actuator/health        — infrastructure health     │  │
│  │  /actuator/health/transactionPath — tx reliability   │  │
│  │  /actuator/prometheus    — Prometheus scrape target  │  │
│  │  /actuator/circuitbreakers — CB state                │  │
│  └──────────────────────────────────────────────────────┘  │
└─────────────────────────────────────────────────────────────┘
```

### Resilience4j Decoration Stack

```
PaymentService.processPayment(request)
    │
    │  1. Pre-flight: check CircuitBreaker state
    │     └─ OPEN → fail-fast DEGRADED (no thread pool usage)
    │
    └──► FraudClient.checkFraud(request)
              │
              │  Decoration order (outermost → innermost):
              │
              ├─ TimeLimiter (2s)
              │    └─ Cancels CompletableFuture if not resolved in 2s
              │    └─ Records TimeoutException → CircuitBreaker failure
              │
              ├─ CircuitBreaker
              │    └─ CLOSED: passes through, records outcome
              │    └─ OPEN:   throws CallNotPermittedException immediately
              │    └─ HALF_OPEN: allows probe calls, then transitions
              │
              └─ ThreadPoolBulkhead (max 10 threads, queue 20)
                   └─ Submits work to isolated thread pool
                   └─ Full → throws BulkheadFullException immediately
                   └─ Isolates Fraud Service latency from Tomcat threads
                        │
                        └──► WebClient POST /fraud/check
                                  │
                                  └──► Fraud Service
                                        [normal: 50ms | slow: 3000ms]
```

### Thread Pool Isolation

```
WITHOUT ThreadPoolBulkhead:

  Tomcat Thread Pool (50 threads)
  ┌────┬────┬────┬────┬────┬────┬────┬────┬────┬────┐
  │ T1 │ T2 │ T3 │ T4 │ T5 │ T6 │ T7 │ T8 │...│T50 │
  │[blocked waiting for Fraud Service — 3000ms each]  │
  └────────────────────────────────────────────────────┘
                         ↑
          17 concurrent slow requests exhaust the pool
          New requests: 503 or queue indefinitely


WITH ThreadPoolBulkhead (max 10 threads):

  Tomcat Thread Pool (50 threads)
  ┌────┬────┬────┬────┬────┐ ... (45 threads free for other work)
  │ T1 │ T2 │ T3 │ T4 │ T5 │
  │[dispatches to bulkhead] │
  └─────────────────────────┘
                ↓ (async dispatch — Tomcat thread released immediately)
  Bulkhead Thread Pool (max 10 threads)
  ┌────┬────┬────┬────┬────┬────┬────┬────┬────┬────┐
  │ B1 │ B2 │ B3 │ B4 │ B5 │ B6 │ B7 │ B8 │ B9 │B10 │
  │[blocked waiting for Fraud Service — 3000ms each]  │
  └────────────────────────────────────────────────────┘
                         ↑
          11th concurrent request: BulkheadFullException → DEGRADED
          Tomcat threads remain free; payment service stays responsive
```

### Circuit Breaker State Machine

```
                    ┌─────────────┐
                    │             │
              ┌────►│   CLOSED    │◄────┐
              │     │  (healthy)  │     │
              │     └─────────────┘     │ probe calls succeed
              │            │            │ (permittedCalls)
   manual     │            │ failureRate│
   reset or   │            │ ≥ 50% in   │
   wait        │            │ last 10    │     ┌──────────────┐
              │            │ calls      └─────┤  HALF_OPEN   │
              │            ▼                  │  (probing)   │
              │     ┌─────────────┐           └──────────────┘
              └─────│    OPEN     │                  ▲
                    │  (failing   │──────────────────┘
                    │   fast)     │   after 30s wait
                    └─────────────┘   (automatic transition)
```

---

## Project Structure

```
fault-propagation-demo/
├── pom.xml
├── README.md
└── src/
    ├── main/
    │   ├── java/com/example/faultpropagation/
    │   │   ├── FaultPropagationDemoApplication.java   # Entry point
    │   │   │
    │   │   ├── payment/
    │   │   │   ├── PaymentController.java    # POST /payments, GET /payments/status
    │   │   │   ├── PaymentService.java       # Orchestration + resilience logic
    │   │   │   ├── PaymentRequest.java       # Inbound payload
    │   │   │   ├── PaymentResponse.java      # Outbound result (APPROVED/REJECTED/DEGRADED)
    │   │   │   └── PaymentStatus.java        # APPROVED | REJECTED | DEGRADED
    │   │   │
    │   │   ├── fraud/
    │   │   │   ├── FraudController.java      # POST /fraud/check, POST /fraud/mode
    │   │   │   ├── FraudClient.java          # HTTP client + Resilience4j annotations
    │   │   │   ├── FraudCheckRequest.java    # Fraud evaluation payload
    │   │   │   └── FraudCheckResponse.java   # Fraud decision + risk score
    │   │   │
    │   │   ├── metrics/
    │   │   │   ├── PaymentMetrics.java                 # Custom Micrometer meters
    │   │   │   └── TransactionPathHealthIndicator.java # Custom HealthIndicator
    │   │   │
    │   │   └── config/
    │   │       ├── WebClientConfig.java      # Netty HTTP client tuning
    │   │       └── GlobalExceptionHandler.java # RFC 7807 error responses
    │   │
    │   └── resources/
    │       └── application.yml               # All configuration (Spring + Resilience4j)
    │
    └── test/
        └── java/com/example/faultpropagation/
            ├── payment/
            │   ├── PaymentControllerTest.java  # HTTP semantics (@WebMvcTest)
            │   ├── PaymentServiceTest.java     # Resilience4j integration
            │   └── PaymentMetricsTest.java     # Meter registration + recording
            └── fraud/
                └── FraudControllerTest.java    # Mode switching, fraud thresholds
```

---

## Resilience4j Protection Stack

### Configuration Summary (`application.yml`)

| Component | Setting | Value | Rationale |
|-----------|---------|-------|-----------|
| ThreadPoolBulkhead | maxThreadPoolSize | 10 | Cap concurrent Fraud calls; rest of Tomcat pool stays free |
| ThreadPoolBulkhead | queueCapacity | 20 | Allow burst; 21st request fails fast |
| CircuitBreaker | slidingWindowSize | 10 | Evaluate recent behavior, not all-time |
| CircuitBreaker | failureRateThreshold | 50% | Open after half of recent calls fail |
| CircuitBreaker | slowCallDurationThreshold | 2s | Slow = circuit-breaker concern |
| CircuitBreaker | slowCallRateThreshold | 80% | Open if 80% are slow |
| CircuitBreaker | waitDurationInOpenState | 30s | Give downstream time to recover |
| TimeLimiter | timeoutDuration | 2s | No request waits > 2s for fraud check |
| Tomcat | max threads | 50 | Reduced to make exhaustion visible sooner |

### Behavior Matrix

| Fraud Service State | Bulkhead | Circuit | Result | HTTP Status |
|--------------------|----------|---------|--------|-------------|
| Normal (50ms) | Available | CLOSED | APPROVED/REJECTED | 200/422 |
| Slow (3000ms), low load | Available | CLOSED → (accumulating slow calls) | APPROVED (slow) | 200 |
| Slow (3000ms), sustained | Full | CLOSED → OPEN | DEGRADED | 503 |
| Any state | Full | OPEN | DEGRADED (fast) | 503 |
| Recovering | Available | HALF_OPEN | APPROVED or re-OPEN | 200/503 |

---

## Running the Demo

### Prerequisites

```powershell
java -version   # Java 21+
mvn -version    # Maven 3.9+
```

### Build and Run

```powershell
# Clone and build
git clone https://github.com/your-org/distributed-financial-systems-research.git
cd distributed-financial-systems-research/fault-propagation-demo

# Build (skipping tests for faster startup)
mvn clean package -DskipTests

# Run
mvn spring-boot:run
```

The application starts on `http://localhost:8080`.

### Run Tests

```powershell
mvn test
```

---

## Experiment Guide

> **PowerShell note:** All HTTP commands below use `Invoke-RestMethod` (built into PowerShell 3+)
> and `curl.exe` (the real curl binary, built into Windows 10 1803+ and Windows 11).
> Do **not** use the `curl` alias — in PowerShell, `curl` is an alias for `Invoke-WebRequest`,
> which behaves differently. Always use `Invoke-RestMethod` or `curl.exe` explicitly.

---

### Experiment 1: Baseline (Normal Mode)

Verify healthy operation and observe latency profile.

```powershell
# Confirm fraud service is in normal mode
Invoke-RestMethod -Uri http://localhost:8080/fraud/mode | ConvertTo-Json -Depth 5

# Submit a payment
Invoke-RestMethod -Method POST `
  -Uri http://localhost:8080/payments `
  -ContentType "application/json" `
  -Body '{"paymentId":"PAY-001","accountId":"ACC-123456","amount":250.00,"currency":"USD","merchantId":"MER-DEMO-001"}' |
  ConvertTo-Json -Depth 5

# Expected: status=APPROVED, fraudCheckLatencyMs≈50
```

**What to observe:**
- `fraudCheckLatencyMs` ≈ 50ms
- `status` = APPROVED
- `/actuator/health` → UP

---

### Experiment 2: Fraud Rejection

Test the happy-path rejection flow (not related to fault propagation).

```powershell
Invoke-RestMethod -Method POST `
  -Uri http://localhost:8080/payments `
  -ContentType "application/json" `
  -Body '{"paymentId":"PAY-HIGHVAL-001","accountId":"ACC-SUSPECT","amount":15000.00,"currency":"USD","merchantId":"MER-UNKNOWN"}' |
  ConvertTo-Json -Depth 5

# Expected: status=REJECTED, HTTP 422
```

---

### Experiment 3: Latency Amplification (Single Request)

Switch to slow mode and observe latency propagation.

```powershell
# 1. Enable degraded mode
Invoke-RestMethod -Method POST -Uri "http://localhost:8080/fraud/mode?mode=slow" | ConvertTo-Json -Depth 5

# 2. Submit a single payment and time it
$start = Get-Date
Invoke-RestMethod -Method POST `
  -Uri http://localhost:8080/payments `
  -ContentType "application/json" `
  -Body '{"paymentId":"PAY-SLOW-001","accountId":"ACC-123456","amount":250.00,"currency":"USD"}' |
  ConvertTo-Json -Depth 5
$elapsed = (Get-Date) - $start
Write-Host "Total elapsed: $($elapsed.TotalSeconds)s"

# Expected: fraudCheckLatencyMs≈2000 (TimeLimiter fires at 2s)
# Expected: status=DEGRADED (timeout exceeded)
# Expected: rejectionReason contains "TIMEOUT"
```

**Key observation:** The payment could not be authorized — not because fraud said "reject", but because the fraud check took too long. This is fault propagation.

---

### Experiment 4: The Invisible Failure (Infrastructure Health vs Transaction Health)

While in slow mode, compare infrastructure health to transaction health.

```powershell
# In a second terminal, while a slow payment request is in-flight:

# Infrastructure says: HEALTHY
Invoke-RestMethod -Uri http://localhost:8080/actuator/health | ConvertTo-Json -Depth 5
# → { "status": "UP" }  (or potentially DOWN if transactionPath indicator affects it)

# Transaction path says: DEGRADED
Invoke-RestMethod -Uri http://localhost:8080/payments/status | ConvertTo-Json -Depth 5
# → { "transactionPathHealthy": false, ... }  (when circuit is open)

# Kubernetes readiness probe target
Invoke-RestMethod -Uri http://localhost:8080/actuator/health/readiness | ConvertTo-Json -Depth 5
# → { "status": "UP" }  — the readiness probe stays green
```

**This is the core research finding:** Standard infrastructure monitoring and Kubernetes health probes do not detect this failure mode.

---

### Experiment 5: Thread Exhaustion Under Load (Without Bulkhead)

> ⚠️ This experiment modifies `application.yml`. Restore after testing.

Temporarily disable the bulkhead by setting `max-thread-pool-size: 200` (same as Tomcat) and `queue-capacity: 0`. Then:

```powershell
# Send 60 concurrent requests while in slow mode
# Each will hold a Tomcat thread for ~3000ms

1..60 | ForEach-Object -Parallel {
    $i = $_
    $body = '{"paymentId":"PAY-LOAD-' + $i + '","accountId":"ACC-' + $i + '","amount":100.00,"currency":"USD"}'
    try {
        $response = Invoke-RestMethod -Method POST `
            -Uri http://localhost:8080/payments `
            -ContentType "application/json" `
            -Body $body
        Write-Host "Request $i`: status=$($response.status)"
    } catch {
        Write-Host "Request $i`: FAILED - $($_.Exception.Message)"
    }
} -ThrottleLimit 60

# Observe: later requests queue or fail
# CPU: low (threads blocked, not computing)
# Memory: stable
# Health endpoint: still UP
```

> **Note:** `-Parallel` requires PowerShell 7+. On Windows PowerShell 5, use `Start-Job` per request.

---

### Experiment 6: Circuit Breaker Opening

Watch the circuit breaker transition from CLOSED to OPEN.

```powershell
# Ensure slow mode is active
Invoke-RestMethod -Method POST -Uri "http://localhost:8080/fraud/mode?mode=slow"

# Poll circuit breaker state in one terminal window
while ($true) {
    $cb = Invoke-RestMethod -Uri http://localhost:8080/actuator/circuitbreakers
    Write-Host "$(Get-Date -Format 'HH:mm:ss')  state=$($cb.circuitBreakers.fraudService.state)"
    Start-Sleep -Seconds 1
}
```

```powershell
# In a second terminal, send requests to trip the circuit
1..15 | ForEach-Object -Parallel {
    $i = $_
    $body = '{"paymentId":"PAY-CB-' + $i + '","accountId":"ACC-' + $i + '","amount":100.00,"currency":"USD"}'
    $response = Invoke-RestMethod -Method POST `
        -Uri http://localhost:8080/payments `
        -ContentType "application/json" `
        -Body $body
    Write-Host "Request $i`: status=$($response.status)"
} -ThrottleLimit 15

# Circuit transitions: CLOSED → OPEN
# Once OPEN: requests return immediately with status=DEGRADED (no 2s wait)
```

> **Note:** `-Parallel` requires PowerShell 7+. On Windows PowerShell 5, open 15 separate terminal tabs or use `Start-Job`.

---

### Experiment 7: Recovery (Circuit Half-Open)

Observe recovery after the wait duration expires.

```powershell
# After circuit opens, restore normal mode
Invoke-RestMethod -Method POST -Uri "http://localhost:8080/fraud/mode?mode=normal" | ConvertTo-Json -Depth 5

# Wait 30 seconds (waitDurationInOpenState)
Start-Sleep -Seconds 30

# Submit probe request — circuit should be HALF_OPEN, then transition to CLOSED
Invoke-RestMethod -Method POST `
  -Uri http://localhost:8080/payments `
  -ContentType "application/json" `
  -Body '{"paymentId":"PAY-RECOVER-001","accountId":"ACC-RECOVER","amount":100.00,"currency":"USD"}' |
  ConvertTo-Json -Depth 5

# Expected: status=APPROVED, circuit transitions to CLOSED
$cb = Invoke-RestMethod -Uri http://localhost:8080/actuator/circuitbreakers
Write-Host "Circuit state: $($cb.circuitBreakers.fraudService.state)"
# → CLOSED
```

---

## Validated Results

The following results were captured during local execution of the demo with the Fraud Service
switched to slow mode (3000ms latency). They confirm the core failure mode described in this
artifact and serve as a reproducible reference for the research findings.

---

### 1. Infrastructure Health Remains Healthy

```powershell
curl.exe "http://localhost:8080/actuator/health/readiness"
```

**Observed result:**

```json
{"status":"UP"}
```

**Observation:**
The service reports ready from the perspective of Kubernetes readiness probes throughout the
entire period of downstream degradation. No automated remediation — pod restart, traffic
rerouting, or autoscaling — is triggered by this signal alone.

---

### 2. Transaction Path Degrades Under Downstream Latency

```powershell
curl.exe "http://localhost:8080/payments/status"
```

**Observed result:**

```json
{
  "component": "PaymentService",
  "fraudServiceInstance": "fraudService",
  "circuitBreaker": {
    "state": "OPEN",
    "failureRate": "100.0%",
    "slowCallRate": "100.0%",
    "bufferedCalls": 5,
    "failedCalls": 5,
    "successfulCalls": 0
  },
  "threadPoolBulkhead": {
    "coreThreadPoolSize": 5,
    "maxThreadPoolSize": 10,
    "activeThreadCount": 5,
    "queueDepth": 0,
    "queueCapacity": 20,
    "remainingQueueCapacity": 20
  },
  "transactionPathHealthy": false,
  "note": "DEGRADED: Infrastructure may report healthy while transaction path is impaired"
}
```

**Observation:**
While the Kubernetes readiness probe target (`/actuator/health/readiness`) reports `UP`, the
transaction path is fully degraded. The circuit breaker has transitioned to `OPEN` after all
five calls in the sliding window exceeded the slow-call duration threshold and were recorded
as failures. No payment authorization is possible in this state. The bulkhead thread pool
reflects that threads were occupied during the degradation window but the queue has since
drained — consistent with fail-fast behavior once the circuit opened.

---

### Core Finding

These two results, observed simultaneously from a running instance, demonstrate the central
reliability gap this artifact is designed to make concrete:

**Infrastructure health and transaction reliability are distinct measurements that can diverge
silently under downstream latency conditions.**

Specifically:

- The Kubernetes readiness probe (`/actuator/health/readiness`) remained `UP` throughout the
  degradation event. From the perspective of the cluster control plane, the pod was healthy
  and eligible to receive traffic.
- Business transactions were simultaneously non-functional. With the circuit breaker in the
  `OPEN` state and a 100% failure rate recorded across all buffered calls, no payment
  authorization request could complete successfully.
- CPU utilization remained near zero during the event. Threads were parked waiting on the
  downstream Fraud Service rather than executing, producing no signal in CPU-based alerting
  or autoscaling policies.
- Standard infrastructure monitoring — node metrics, JVM heap, GC activity, disk I/O — would
  have shown a system in normal operation. The failure was invisible to these layers.

This constitutes a reproducible demonstration of **latency amplification as a fault propagation
vector** in cloud-native financial systems. The gap between infrastructure observability and
transaction observability represents operational risk: degraded conditions can persist
undetected until user-facing error rates or manual inspection reveal the failure. Resilience4j
instrumentation (ThreadPoolBulkhead, CircuitBreaker, TimeLimiter) combined with
transaction-level Micrometer metrics provides the visibility layer necessary to close this gap.

---

## Metrics Reference

Accessible at `/actuator/prometheus` for Prometheus scraping.

### Custom Payment Metrics

| Metric | Type | Tags | Description |
|--------|------|------|-------------|
| `payment.requests.active` | Gauge | — | In-flight payment requests |
| `payment.requests.latency` | Timer | — | End-to-end request duration (p50, p95, p99) |
| `payment.requests.total` | Counter | `status=APPROVED\|REJECTED\|DEGRADED` | Decisions by outcome |
| `payment.fraud.latency.ms` | DistributionSummary | — | Fraud check duration distribution |
| `payment.degraded.responses.total` | Gauge | — | Cumulative DEGRADED responses |

### Resilience4j Auto-Exported Metrics

| Metric | Description |
|--------|-------------|
| `resilience4j_circuitbreaker_state` | Circuit breaker state (0=CLOSED, 1=OPEN, 2=HALF_OPEN) |
| `resilience4j_circuitbreaker_failure_rate` | Current failure rate percentage |
| `resilience4j_circuitbreaker_slow_call_rate` | Current slow call rate percentage |
| `resilience4j_bulkhead_thread_pool_size` | Current bulkhead thread count |
| `resilience4j_bulkhead_queue_depth` | Current bulkhead queue depth |
| `resilience4j_timelimiter_calls_total` | TimeLimiter outcomes by kind |

### Recommended Alerting Rules (Prometheus/Alertmanager)

```yaml
# Alert on DEGRADED payment rate > 5% of total
- alert: PaymentFaultPropagation
  expr: |
    rate(payment_requests_total{status="DEGRADED"}[5m]) /
    rate(payment_requests_total[5m]) > 0.05
  for: 1m
  labels:
    severity: critical
  annotations:
    summary: "Payment service fault propagation detected"
    description: "{{ $value | humanizePercentage }} of payments are DEGRADED"

# Alert on fraud check latency p99 > 1s
- alert: FraudServiceLatencyDegradation
  expr: histogram_quantile(0.99, rate(payment_fraud_latency_ms_bucket[5m])) > 1000
  for: 2m
  labels:
    severity: warning
  annotations:
    summary: "Fraud service latency degradation"

# Alert on circuit breaker open
- alert: FraudServiceCircuitOpen
  expr: resilience4j_circuitbreaker_state{name="fraudService"} == 1
  for: 30s
  labels:
    severity: critical
  annotations:
    summary: "Fraud service circuit breaker OPEN"
```

---

## Why Kubernetes Stays Green

This is the central observability gap this demo illustrates.

### Kubernetes Readiness Probe

```yaml
# Typical Kubernetes deployment configuration
readinessProbe:
  httpGet:
    path: /actuator/health/readiness
    port: 8080
  initialDelaySeconds: 30
  periodSeconds: 10
  failureThreshold: 3
```

Spring Boot's `/actuator/health/readiness` checks:
- ✅ ApplicationContext started
- ✅ JVM heap within bounds
- ✅ Disk space available
- ✅ Datasource connectivity (if configured)

It does **not** check:
- ❌ Fraud Service HTTP reachability
- ❌ CircuitBreaker state
- ❌ ThreadPoolBulkhead utilization
- ❌ Payment request p99 latency

**Result:** Kubernetes never restarts the pod. Load balancer never removes it from rotation. All pods continue receiving traffic. All traffic degrades.

### CPU Remains Low

Thread blocking (waiting for Fraud Service response) does not consume CPU cycles. The JVM thread is parked by the OS scheduler. CPU utilization may be indistinguishable from idle:

```
Normal mode:  50ms × ~10 concurrent = 500ms CPU-equivalent / second  → normal CPU
Slow mode:  3000ms × ~10 concurrent = 30s  CPU-equivalent / second  → BUT threads are blocked
                                                                         → actual CPU ≈ 0%
```

CPU-based autoscaling will not trigger. Infrastructure teams see a quiet system. Only transaction-level metrics reveal the failure.

### The Health Endpoint Paradox

```powershell
# This reports UP throughout the entire degradation:
Invoke-RestMethod -Uri http://localhost:8080/actuator/health | ConvertTo-Json -Depth 5
# { "status": "UP" }

# But this reveals the truth:
Invoke-RestMethod -Uri http://localhost:8080/payments/status | ConvertTo-Json -Depth 5
# { "transactionPathHealthy": false,
#   "circuitBreaker": { "state": "OPEN", "failureRate": "100.0%" },
#   "note": "DEGRADED: Infrastructure may report healthy while transaction path is impaired" }
```

The `transactionPath` health indicator is registered as a custom `HealthIndicator`. When it reports DOWN, the aggregate `/actuator/health` will also report DOWN — but only if that indicator is included in the health group that the readiness probe targets. This is a deliberate architectural choice with trade-offs documented in the indicator itself.

---

## Key Takeaways

### 1. Infrastructure Health ≠ Transaction Reliability

Standard infrastructure metrics (CPU, memory, GC, disk) measure resource consumption, not business transaction outcomes. A system can be simultaneously:
- **Infrastructure:** healthy (CPU low, memory stable, GC normal)
- **Transactions:** failing (timeouts, circuit open, payments degraded)

### 2. Latency is Contagious

A downstream service with 3000ms latency does not isolate its impact to its own SLA. It propagates latency into every upstream service that calls it synchronously. Without fault isolation, the effective SLA of Payment Service becomes `max(payment SLA, fraud SLA)`.

### 3. Thread Pools Are Finite, Invisible Resources

Thread pool exhaustion is a distributed systems reliability concern that appears in no standard infrastructure dashboard. The mechanism:
1. Slow downstream → threads occupied longer
2. Higher concurrency → more threads occupied simultaneously
3. Thread pool full → new requests queue or fail
4. From the outside: the service appears to hang

### 4. Bulkhead Isolation is Non-Negotiable

The ThreadPoolBulkhead converts "threads block indefinitely" into "bulkhead-specific threads block; caller gets an exception immediately when bulkhead is full." This:
- Bounds the blast radius of a slow dependency
- Preserves Tomcat thread pool capacity for other endpoints
- Makes the failure explicit (BulkheadFullException → 503) rather than invisible (silent hang)

### 5. Circuit Breakers Prevent Pile-On

Without a circuit breaker, every request attempts to call the degraded Fraud Service and waits. The circuit breaker:
- Detects the pattern of failures/slowness
- Opens the circuit: subsequent calls fail immediately without touching the dependency
- Gives the dependency time to recover
- Probes recovery before closing (HALF_OPEN)

### 6. Observability Must Include Transaction Metrics

The minimum viable observability stack for a payment service:
- ✅ `payment.requests.latency` p99 (not just p50)
- ✅ `payment.requests.total{status="DEGRADED"}` rate
- ✅ `resilience4j_circuitbreaker_state`
- ✅ `resilience4j_bulkhead_queue_depth`

Without these, you are flying blind during the most dangerous failure modes.

---

## References

1. Nygard, M. T. (2018). *Release It! Design and Deploy Production-Ready Software* (2nd ed.). Pragmatic Bookshelf. [Circuit Breaker, Bulkhead patterns]

2. Newman, S. (2021). *Building Microservices* (2nd ed.). O'Reilly Media. [Downstream dependency management]

3. Kleppmann, M. (2017). *Designing Data-Intensive Applications*. O'Reilly Media. [Fault tolerance, timeouts]

4. Resilience4j Documentation. https://resilience4j.readme.io/docs

5. Micrometer Documentation. https://micrometer.io/docs

6. Spring Boot Actuator Reference. https://docs.spring.io/spring-boot/docs/current/reference/html/actuator.html

7. Kubernetes Health Probes. https://kubernetes.io/docs/tasks/configure-pod-container/configure-liveness-readiness-startup-probes/

---

## License

This project is published as a research artifact. See repository root LICENSE for terms.

---

*Part of the [distributed-financial-systems-research](https://github.com/your-org/distributed-financial-systems-research) repository.*