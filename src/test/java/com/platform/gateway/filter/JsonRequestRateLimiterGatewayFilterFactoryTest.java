package com.platform.gateway.filter;

import org.junit.jupiter.api.Test;
import org.springframework.cloud.gateway.filter.GatewayFilter;
import org.springframework.cloud.gateway.filter.factory.RequestRateLimiterGatewayFilterFactory;
import org.springframework.cloud.gateway.filter.ratelimit.RateLimiter;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.web.server.MockServerWebExchange;
import reactor.core.publisher.Mono;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;

/** 거부 응답이 플랫폼 오류 계약(429 {"error": 한국어})인지, 허용·키 전달은 원본 RequestRateLimiter와 같은지. */
class JsonRequestRateLimiterGatewayFilterFactoryTest {

    private static final Map<String, String> HEADERS = Map.of(
            "X-RateLimit-Remaining", "0",
            "X-RateLimit-Replenish-Rate", "1",
            "X-RateLimit-Burst-Capacity", "60",
            "X-RateLimit-Requested-Tokens", "6");

    @Test
    void deniedRequestGets429WithErrorContractAndRetryAfter() {
        FakeLimiter limiter = new FakeLimiter(false);
        MockServerWebExchange exchange = exchange();
        AtomicBoolean passed = new AtomicBoolean();

        filter(limiter, "wiki-export").filter(exchange, e -> {
            passed.set(true);
            return Mono.empty();
        }).block();

        assertThat(passed).isFalse();
        assertThat(exchange.getResponse().getStatusCode()).isEqualTo(HttpStatus.TOO_MANY_REQUESTS);
        assertThat(exchange.getResponse().getHeaders().getContentType())
                .isEqualTo(new MediaType(MediaType.APPLICATION_JSON, java.nio.charset.StandardCharsets.UTF_8));
        assertThat(exchange.getResponse().getHeaders().getFirst(HttpHeaders.RETRY_AFTER)).isEqualTo("6");
        assertThat(exchange.getResponse().getHeaders().getFirst("X-RateLimit-Remaining")).isEqualTo("0");
        assertThat(exchange.getResponse().getBodyAsString().block())
                .isEqualTo("{\"error\":\"" + JsonRequestRateLimiterGatewayFilterFactory.MESSAGE + "\"}");
        assertThat(limiter.calls).containsExactly("wiki-export|user:alice");
    }

    @Test
    void allowedRequestPassesThroughWithRateLimitHeaders() {
        MockServerWebExchange exchange = exchange();
        AtomicBoolean passed = new AtomicBoolean();

        filter(new FakeLimiter(true), "wiki").filter(exchange, e -> {
            passed.set(true);
            return Mono.empty();
        }).block();

        assertThat(passed).isTrue();
        assertThat(exchange.getResponse().getStatusCode()).isNull();
        assertThat(exchange.getResponse().getHeaders().getFirst("X-RateLimit-Burst-Capacity")).isEqualTo("60");
    }

    @Test
    void retryAfterIsTimeToRefillOneRequestRoundedUp() {
        assertThat(JsonRequestRateLimiterGatewayFilterFactory.retryAfterSeconds(HEADERS)).isEqualTo(6);
        assertThat(JsonRequestRateLimiterGatewayFilterFactory.retryAfterSeconds(Map.of(
                "X-RateLimit-Replenish-Rate", "30", "X-RateLimit-Requested-Tokens", "1"))).isEqualTo(1);
        assertThat(JsonRequestRateLimiterGatewayFilterFactory.retryAfterSeconds(Map.of())).isEqualTo(1);
        assertThat(JsonRequestRateLimiterGatewayFilterFactory.retryAfterSeconds(Map.of(
                "X-RateLimit-Replenish-Rate", "x"))).isEqualTo(1);
    }

    private static MockServerWebExchange exchange() {
        return MockServerWebExchange.from(MockServerHttpRequest.get("/api/wiki/pages/7/export.pdf").build());
    }

    private static GatewayFilter filter(FakeLimiter limiter, String routeId) {
        JsonRequestRateLimiterGatewayFilterFactory factory =
                new JsonRequestRateLimiterGatewayFilterFactory(limiter, exchange -> Mono.just("user:alice"));
        RequestRateLimiterGatewayFilterFactory.Config config = factory.newConfig();
        config.setRouteId(routeId);
        return factory.apply(config);
    }

    /** 허용/거부를 고정하고 (routeId, key)를 기록하는 리미터 — Redis 없이 필터만 본다. */
    static final class FakeLimiter implements RateLimiter<Object> {
        final boolean allow;
        final List<String> calls = new ArrayList<>();

        FakeLimiter(boolean allow) {
            this.allow = allow;
        }

        @Override
        public Mono<Response> isAllowed(String routeId, String id) {
            calls.add(routeId + "|" + id);
            return Mono.just(new Response(allow, HEADERS));
        }

        @Override
        public Map<String, Object> getConfig() {
            return Map.of();
        }

        @Override
        public Class<Object> getConfigClass() {
            return Object.class;
        }

        @Override
        public Object newConfig() {
            return new Object();
        }
    }
}
