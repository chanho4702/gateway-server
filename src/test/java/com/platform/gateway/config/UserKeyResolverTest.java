package com.platform.gateway.config;

import org.junit.jupiter.api.Test;
import org.springframework.cloud.gateway.filter.ratelimit.KeyResolver;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.web.server.MockServerWebExchange;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Mono;

import java.net.InetSocketAddress;
import java.security.Principal;
import java.time.Instant;

import static org.assertj.core.api.Assertions.assertThat;

/** 위키 라우트 rate limit 키(WIKI-4) — 사용자 sub, PAT는 따로, 인증 없으면 XFF 실 IP. */
class UserKeyResolverTest {

    private final KeyResolver resolver = new RateLimitConfig().userKeyResolver();

    @Test
    void sessionJwtIsKeyedBySubject() {
        assertThat(resolve(jwt("member-7", null), "10.0.0.1")).isEqualTo("user:member-7");
    }

    @Test
    void patJwtGetsItsOwnBucket() {
        // 같은 사람의 스크립트(PAT)가 한도를 다 써도 브라우저 세션 버킷은 남는다
        assertThat(resolve(jwt("member-7", "PAT"), "10.0.0.1")).isEqualTo("pat:member-7");
    }

    @Test
    void usersBehindSameNatDoNotShareBucket() {
        assertThat(resolve(jwt("alice", null), "203.0.113.9"))
                .isNotEqualTo(resolve(jwt("bob", null), "203.0.113.9"));
    }

    @Test
    void fallsBackToClientIpWithoutPrincipal() {
        MockServerWebExchange exchange = MockServerWebExchange.from(MockServerHttpRequest.get("/api/wiki/spaces")
                .header("X-Forwarded-For", "1.2.3.4, 203.0.113.9")
                .remoteAddress(new InetSocketAddress("172.18.0.5", 40000)).build());

        assertThat(resolver.resolve(exchange).block()).isEqualTo("ip:203.0.113.9");
    }

    @Test
    void fallsBackToClientIpWhenSubjectMissing() {
        assertThat(resolve(jwt(null, null), "10.9.8.7")).isEqualTo("ip:10.9.8.7");
    }

    private String resolve(Principal principal, String clientIp) {
        ServerWebExchange exchange = MockServerWebExchange.from(MockServerHttpRequest.get("/api/wiki/spaces")
                        .remoteAddress(new InetSocketAddress(clientIp, 40000)).build())
                .mutate().principal(Mono.just(principal)).build();
        return resolver.resolve(exchange).block();
    }

    private static JwtAuthenticationToken jwt(String subject, String provider) {
        Jwt.Builder builder = Jwt.withTokenValue("t").header("alg", "none")
                .issuedAt(Instant.now()).expiresAt(Instant.now().plusSeconds(60));
        if (subject != null) {
            builder.subject(subject);
        }
        if (provider != null) {
            builder.claim("provider", provider);
        }
        return new JwtAuthenticationToken(builder.build());
    }
}
