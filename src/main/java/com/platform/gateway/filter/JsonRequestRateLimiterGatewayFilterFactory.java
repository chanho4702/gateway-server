package com.platform.gateway.filter;

import org.springframework.cloud.gateway.filter.GatewayFilter;
import org.springframework.cloud.gateway.filter.GatewayFilterChain;
import org.springframework.cloud.gateway.filter.factory.RequestRateLimiterGatewayFilterFactory;
import org.springframework.cloud.gateway.filter.ratelimit.KeyResolver;
import org.springframework.cloud.gateway.filter.ratelimit.RateLimiter;
import org.springframework.cloud.gateway.route.Route;
import org.springframework.cloud.gateway.support.GatewayToStringStyler;
import org.springframework.cloud.gateway.support.ServerWebExchangeUtils;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.server.reactive.ServerHttpResponse;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Mono;

import java.nio.charset.StandardCharsets;
import java.util.Map;

/**
 * {@code RequestRateLimiter}와 같은 토큰 버킷(같은 {@code RedisRateLimiter} 빈, 같은 {@code redis-rate-limiter.*} 인자,
 * 같은 {@code key-resolver})인데, 거부 응답만 플랫폼 오류 계약 {@code 429 {"error": 한국어 문장}}으로 낸다.
 *
 * <p>기본 {@code RequestRateLimiter}는 본문 없는 429를 낸다. 인증 경로(브라우저 리다이렉트 흐름)는 그래도 되지만,
 * 위키 화면은 {@code error}를 그대로 사용자에게 보여 주므로 빈 본문이면 "알 수 없는 오류"가 된다(WIKI-4).
 * 응답에는 {@code Retry-After}(초)도 붙인다 — 토큰 1회분이 다시 차는 시간이다.
 *
 * <p>나머지 동작은 원본과 같다: Redis 부재 시 fail-open(통과), {@code X-RateLimit-*} 헤더, 빈 키 처리
 * ({@code deny-empty-key}). 라우트별 설정은 {@code AbstractRateLimiter}가 필터 이름과 무관하게
 * {@code redis-rate-limiter.*} 인자를 라우트 id로 바인딩하므로 yml에서 이름만 바꾸면 된다.
 */
@Component
public class JsonRequestRateLimiterGatewayFilterFactory extends RequestRateLimiterGatewayFilterFactory {

    /** 공용 오류 계약(common-starter)과 같은 한국어 문장. */
    public static final String MESSAGE = "요청이 너무 많습니다. 잠시 후 다시 시도해 주세요.";
    private static final byte[] BODY = ("{\"error\":\"" + MESSAGE + "\"}").getBytes(StandardCharsets.UTF_8);
    private static final String REPLENISH_RATE_HEADER = "X-RateLimit-Replenish-Rate";
    private static final String REQUESTED_TOKENS_HEADER = "X-RateLimit-Requested-Tokens";

    public JsonRequestRateLimiterGatewayFilterFactory(RateLimiter<?> defaultRateLimiter, KeyResolver defaultKeyResolver) {
        super(defaultRateLimiter, defaultKeyResolver);
    }

    @Override
    @SuppressWarnings("unchecked")
    public GatewayFilter apply(Config config) {
        KeyResolver resolver = config.getKeyResolver() != null ? config.getKeyResolver() : getDefaultKeyResolver();
        RateLimiter<Object> limiter = (RateLimiter<Object>) (config.getRateLimiter() != null
                ? config.getRateLimiter() : getDefaultRateLimiter());
        boolean denyEmpty = config.getDenyEmptyKey() != null ? config.getDenyEmptyKey() : isDenyEmptyKey();

        GatewayFilter filter = (exchange, chain) -> resolver.resolve(exchange).defaultIfEmpty("").flatMap(key -> {
            if (key.isEmpty()) {
                // 우리 키 리졸버는 빈 값을 내지 않는다(최후 폴백이 IP 또는 "unknown"). 원본 기본값(deny)을 따른다.
                if (denyEmpty) {
                    exchange.getResponse().setStatusCode(HttpStatus.FORBIDDEN);
                    return exchange.getResponse().setComplete();
                }
                return chain.filter(exchange);
            }
            return limiter.isAllowed(routeId(config, exchange), key).flatMap(response -> {
                HttpHeaders headers = exchange.getResponse().getHeaders();
                response.getHeaders().forEach(headers::add);
                if (response.isAllowed()) {
                    return chain.filter(exchange);
                }
                return tooManyRequests(exchange, response.getHeaders());
            });
        });
        return new GatewayFilter() {
            @Override
            public Mono<Void> filter(ServerWebExchange exchange, GatewayFilterChain chain) {
                return filter.filter(exchange, chain);
            }

            @Override
            public String toString() {
                return GatewayToStringStyler.filterToStringCreator(JsonRequestRateLimiterGatewayFilterFactory.this)
                        .append("routeId", config.getRouteId())
                        .toString();
            }
        };
    }

    private static String routeId(Config config, ServerWebExchange exchange) {
        if (config.getRouteId() != null) {
            return config.getRouteId();
        }
        Route route = exchange.getAttribute(ServerWebExchangeUtils.GATEWAY_ROUTE_ATTR);
        return route == null ? "unknown" : route.getId();
    }

    private static Mono<Void> tooManyRequests(ServerWebExchange exchange, Map<String, String> limiterHeaders) {
        ServerHttpResponse response = exchange.getResponse();
        response.setStatusCode(HttpStatus.TOO_MANY_REQUESTS);
        response.getHeaders().setContentType(new MediaType(MediaType.APPLICATION_JSON, StandardCharsets.UTF_8));
        response.getHeaders().set(HttpHeaders.RETRY_AFTER, Long.toString(retryAfterSeconds(limiterHeaders)));
        return response.writeWith(Mono.just(response.bufferFactory().wrap(BODY)));
    }

    /** 토큰 1회분(requestedTokens)이 replenishRate로 다시 차는 시간, 올림·최소 1초. 헤더가 없으면 1초. */
    static long retryAfterSeconds(Map<String, String> limiterHeaders) {
        try {
            long rate = Long.parseLong(limiterHeaders.getOrDefault(REPLENISH_RATE_HEADER, "0"));
            long tokens = Long.parseLong(limiterHeaders.getOrDefault(REQUESTED_TOKENS_HEADER, "1"));
            if (rate <= 0) {
                return 1;
            }
            return Math.max(1, (tokens + rate - 1) / rate);
        } catch (NumberFormatException e) {
            return 1;
        }
    }
}
