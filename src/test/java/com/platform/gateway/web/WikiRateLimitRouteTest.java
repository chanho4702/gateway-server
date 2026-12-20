package com.platform.gateway.web;

import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.JWTParser;
import com.platform.gateway.filter.JsonRequestRateLimiterGatewayFilterFactory;
import com.platform.gateway.security.TestJwt;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.cloud.gateway.filter.ratelimit.RateLimiter;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.security.oauth2.jwt.BadJwtException;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.ReactiveJwtDecoder;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.reactive.server.WebTestClient;
import reactor.core.publisher.Mono;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 위키 라우트 rate limit(WIKI-4)을 실제 필터 체인으로 본다 — Security 뒤 라우트 필터에서 principal(JWT sub)이
 * 키가 되는지, 경로마다 다른 버킷(wiki·wiki-long·wiki-export)으로 가는지, 거부가 다운스트림에 닿지 않고
 * 429 {"error": 한국어}인지, 공동 편집 bootstrap은 제한을 타지 않는지.
 *
 * <p>Redis 대신 (routeId, key)를 기록하는 리미터를 {@code @Primary}로 꽂는다 — sub가 {@code blocked}면 거부.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import(WikiRateLimitRouteTest.Config.class)
class WikiRateLimitRouteTest {

    static HttpServer wiki;
    static final AtomicInteger downstreamHits = new AtomicInteger();
    static final List<String> limiterCalls = new CopyOnWriteArrayList<>();

    @BeforeAll
    static void startWiki() throws IOException {
        wiki = HttpServer.create(new InetSocketAddress(0), 0);
        wiki.createContext("/", exchange -> {
            downstreamHits.incrementAndGet();
            exchange.getRequestBody().readAllBytes();
            byte[] body = "{}".getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        wiki.start();
    }

    @AfterAll
    static void stopWiki() {
        wiki.stop(0);
    }

    @DynamicPropertySource
    static void routeToStub(DynamicPropertyRegistry registry) {
        registry.add("WIKI_SERVICE_URI", () -> "http://localhost:" + wiki.getAddress().getPort());
        registry.add("COLLABORATION_SERVICE_HTTP_URI", () -> "http://localhost:" + wiki.getAddress().getPort());
    }

    @LocalServerPort
    int port;

    @BeforeEach
    void reset() {
        downstreamHits.set(0);
        limiterCalls.clear();
    }

    private WebTestClient as(String subject) {
        return WebTestClient.bindToServer()
                .baseUrl("http://localhost:" + port)
                .responseTimeout(Duration.ofSeconds(30))
                .defaultHeader("Authorization", "Bearer " + TestJwt.session(subject))
                .build();
    }

    @Test
    void ordinaryWikiRequestIsKeyedByUserOnWikiBucket() {
        as("alice").get().uri("/api/wiki/spaces").exchange().expectStatus().isOk();

        assertThat(limiterCalls).containsExactly("wiki|user:alice");
        assertThat(downstreamHits).hasValue(1);
    }

    @Test
    void exportAndAttachmentsUseTheirOwnBuckets() {
        as("alice").get().uri("/api/wiki/pages/7/export.pdf").exchange().expectStatus().isOk();
        as("alice").get().uri("/api/wiki/pages/7/export.docx").exchange().expectStatus().isOk();
        as("alice").post().uri("/api/wiki/spaces/3/import/markdown").bodyValue("x").exchange().expectStatus().isOk();
        as("alice").get().uri("/api/wiki/pages/7/attachments").exchange().expectStatus().isOk();

        assertThat(limiterCalls).containsExactly(
                "wiki-export|user:alice", "wiki-export|user:alice", "wiki-export|user:alice", "wiki-long|user:alice");
    }

    @Test
    void deniedRequestIs429ErrorContractAndNeverReachesWiki() {
        as("blocked").get().uri("/api/wiki/spaces").exchange()
                .expectStatus().isEqualTo(429)
                .expectHeader().exists("Retry-After")
                .expectBody().jsonPath("$.error").isEqualTo(JsonRequestRateLimiterGatewayFilterFactory.MESSAGE);

        assertThat(downstreamHits).hasValue(0);
    }

    @Test
    void oneUsersLimitDoesNotBlockAnother() {
        as("blocked").get().uri("/api/wiki/spaces").exchange().expectStatus().isEqualTo(429);
        as("bob").get().uri("/api/wiki/spaces").exchange().expectStatus().isOk();
    }

    /** 교차 오리진 프론트가 Retry-After를 읽을 수 있어야 한다 — 비단순 헤더라 CORS 노출 목록에 있어야 보인다(Codex P2). */
    @Test
    void deniedRequestExposesRetryAfterToAllowedOrigin() {
        as("blocked").get().uri("/api/wiki/spaces").header("Origin", "http://localhost:5173").exchange()
                .expectStatus().isEqualTo(429)
                .expectHeader().valueEquals("Access-Control-Allow-Origin", "http://localhost:5173")
                .expectHeader().value("Access-Control-Expose-Headers",
                        v -> assertThat(v).contains("Retry-After", "X-Next-Cursor", "X-Truncated"));
    }

    /**
     * lite 모드의 search 라우트(StripPrefix=2 → wiki-backend)로 위키 API를 우회하지 못한다(Codex P1) —
     * /api/search/api/wiki/** 는 어느 라우트에도 안 맞아 404, 다운스트림에 닿지 않는다. 검색 계약 경로는 그대로 닿는다.
     */
    @Test
    void searchRouteCannotBeUsedToBypassWikiLimits() {
        as("alice").get().uri("/api/search/api/wiki/pages/7/export.pdf").exchange().expectStatus().isNotFound();
        as("alice").get().uri("/api/search/api/wiki/spaces").exchange().expectStatus().isNotFound();
        assertThat(downstreamHits).hasValue(0);

        // 검색 계약 경로는 search 라우트에 맞는다(404가 아님). 테스트에서 search 대상은 스텁이 아니라 503(fallback)일 수 있다.
        as("alice").post().uri("/api/search/graphql").bodyValue("{}").exchange()
                .expectStatus().value(status -> assertThat(status).isNotEqualTo(404));
        as("alice").get().uri("/api/search/admin/reindex/status").exchange()
                .expectStatus().value(status -> assertThat(status).isNotEqualTo(404));
    }

    /** 공동 편집 bootstrap(1회 ticket, JWT 없음)은 제한을 타지 않는다 — ticket 발급(wiki 라우트)이 이미 제한 대상이다. */
    @Test
    void collaborationBootstrapIsNotRateLimited() {
        WebTestClient.bindToServer().baseUrl("http://localhost:" + port).build()
                .post().uri("/api/wiki/collaboration/pages/7/bootstrap").bodyValue("{}").exchange()
                .expectStatus().isOk();

        assertThat(limiterCalls).isEmpty();
    }

    @TestConfiguration
    static class Config {

        @Bean
        @Primary
        RecordingLimiter recordingLimiter() {
            return new RecordingLimiter();
        }

        /** 서명은 보지 않고 클레임만 읽는 디코더 — sub가 그대로 principal이 되는지 보는 게 목적이다. */
        @Bean
        @Primary
        ReactiveJwtDecoder claimsOnlyJwtDecoder() {
            return token -> {
                try {
                    JWTClaimsSet claims = JWTParser.parse(token).getJWTClaimsSet();
                    Jwt.Builder jwt = Jwt.withTokenValue(token).header("alg", "none")
                            .subject(claims.getSubject())
                            .issuedAt(Instant.now()).expiresAt(Instant.now().plusSeconds(300));
                    if (claims.getClaim("provider") != null) {
                        jwt.claim("provider", claims.getClaim("provider"));
                    }
                    return Mono.just(jwt.build());
                } catch (Exception e) {
                    return Mono.error(new BadJwtException("parse", e));
                }
            };
        }
    }

    static final class RecordingLimiter implements RateLimiter<Object> {
        @Override
        public Mono<Response> isAllowed(String routeId, String id) {
            limiterCalls.add(routeId + "|" + id);
            return Mono.just(new Response(!id.equals("user:blocked"), Map.of(
                    "X-RateLimit-Replenish-Rate", "30", "X-RateLimit-Requested-Tokens", "1")));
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
