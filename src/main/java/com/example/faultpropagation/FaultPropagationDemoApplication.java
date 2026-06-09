package com.example.faultpropagation;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

/**
 * Fault Propagation Demo — Spring Boot entry point.
 *
 * <p>Research artifact demonstrating how a slow downstream dependency (Fraud Service)
 * creates transaction reliability problems in a Payment Service, even when all
 * infrastructure health indicators remain green.
 *
 * <p>Key patterns demonstrated:
 * <ul>
 *   <li>Thread-pool exhaustion under latency amplification</li>
 *   <li>Resilience4j ThreadPoolBulkhead as a fault-isolation boundary</li>
 *   <li>CircuitBreaker state transitions under sustained degradation</li>
 *   <li>TimeLimiter preventing unbounded thread occupation</li>
 *   <li>Why /actuator/health reports UP while user experience degrades</li>
 * </ul>
 *
 * @see <a href="https://github.com/your-org/distributed-financial-systems-research">Research Repository</a>
 */
@SpringBootApplication
public class FaultPropagationDemoApplication {

    public static void main(String[] args) {
        SpringApplication.run(FaultPropagationDemoApplication.class, args);
    }
}
