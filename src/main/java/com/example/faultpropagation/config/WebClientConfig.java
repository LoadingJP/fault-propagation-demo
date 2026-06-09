package com.example.faultpropagation.config;

import io.netty.channel.ChannelOption;
import io.netty.handler.timeout.ReadTimeoutHandler;
import io.netty.handler.timeout.WriteTimeoutHandler;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.client.reactive.ReactorClientHttpConnector;
import org.springframework.web.reactive.function.client.ExchangeFilterFunction;
import org.springframework.web.reactive.function.client.WebClient;
import reactor.core.publisher.Mono;
import reactor.netty.http.client.HttpClient;

import java.time.Duration;
import java.util.concurrent.TimeUnit;

/**
 * WebClient configuration with explicit connection and read timeout settings.
 *
 * <h2>Timeout Layering</h2>
 * Three independent timeout mechanisms are configured:
 * <ol>
 *   <li>TCP connect timeout (1s) — fails fast if the target host is unreachable</li>
 *   <li>Netty read timeout (5s) — closes the connection if no bytes arrive</li>
 *   <li>Resilience4j TimeLimiter (2s) — cancels the CompletableFuture; does NOT close the connection</li>
 * </ol>
 * The TimeLimiter is narrower than the Netty timeout intentionally: Resilience4j can
 * cancel the caller's future and open the circuit without waiting for the TCP layer.
 */
@Configuration
public class WebClientConfig {

    @Bean
    public WebClient.Builder webClientBuilder() {
        HttpClient httpClient = HttpClient.create()
                .option(ChannelOption.CONNECT_TIMEOUT_MILLIS, 1_000)
                .responseTimeout(Duration.ofSeconds(5))
                .doOnConnected(conn -> conn
                        .addHandlerLast(new ReadTimeoutHandler(5, TimeUnit.SECONDS))
                        .addHandlerLast(new WriteTimeoutHandler(2, TimeUnit.SECONDS)));

        return WebClient.builder()
                .clientConnector(new ReactorClientHttpConnector(httpClient))
                .filter(logRequest())
                .filter(logResponse());
    }

    private ExchangeFilterFunction logRequest() {
        return ExchangeFilterFunction.ofRequestProcessor(request -> {
            // Trace-level logging only — avoid log flooding under load
            return Mono.just(request);
        });
    }

    private ExchangeFilterFunction logResponse() {
        return ExchangeFilterFunction.ofResponseProcessor(response -> Mono.just(response));
    }
}
