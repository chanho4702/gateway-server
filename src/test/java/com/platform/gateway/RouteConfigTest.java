package com.platform.gateway;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.cloud.gateway.filter.ratelimit.RedisRateLimiter;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.cloud.gateway.route.RouteLocator;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest
class RouteConfigTest {

    @Autowired
    RouteLocator routeLocator;

    @Autowired
    RedisRateLimiter redisRateLimiter;

    @Test
    void allExpectedRoutesAreConfigured() {
        List<String> ids = routeLocator.getRoutes()
                .map(r -> r.getId())
                .collectList()
                .block();
        assertThat(ids).contains(
                "board", "auth-oauth2", "auth-login", "auth-api", "auth-jwks", "auth-me",
                "org", "wiki-collaboration-bootstrap", "wiki-collaboration", "wiki", "alm", "search", "agent");
    }

    @Test
    void routesResolveViaServiceDiscoveryByDefault() {
        // env 미주입 시 기본값이 lb:// — 유레카 레지스트리에서 인스턴스를 찾는다.
        // (BOARD_SERVICE_URI/AUTH_SERVER_URI env는 테스트 스텁 주입·유레카 없는 환경용 시임으로 유지)
        List<org.springframework.cloud.gateway.route.Route> routes =
                routeLocator.getRoutes().collectList().block();
        var board = routes.stream().filter(r -> r.getId().equals("board")).findFirst().orElseThrow();
        assertThat(board.getUri()).hasScheme("lb").hasHost("board-service");
        for (String id : List.of("auth-oauth2", "auth-login", "auth-api", "auth-jwks", "auth-me")) {
            var route = routes.stream().filter(r -> r.getId().equals(id)).findFirst().orElseThrow();
            assertThat(route.getUri()).as("route %s", id).hasScheme("lb").hasHost("auth-server");
        }
    }

    /** 공개 웹훅 수신 경로(alm-backend V44)는 IP당 제한이 걸리고, 일반 alm 라우트보다 먼저 매칭된다 */
    @Test
    void almWebhookRouteIsRateLimitedAndPrecedesAlm() {
        List<org.springframework.cloud.gateway.route.Route> routes =
                routeLocator.getRoutes().collectList().block();
        List<String> ids = routes.stream().map(r -> r.getId()).toList();
        assertThat(ids).contains("alm-webhook");
        assertThat(ids.indexOf("alm-webhook")).isLessThan(ids.indexOf("alm"));
        var webhook = routes.stream().filter(r -> r.getId().equals("alm-webhook")).findFirst().orElseThrow();
        assertThat(webhook.getUri()).hasScheme("lb").hasHost("alm-backend");
        assertThat(webhook.getFilters().toString()).contains("RequestRateLimiter").doesNotContain("Retry");
    }

    @Test
    void authRoutesHaveRateLimiterFilter() {
        List<org.springframework.cloud.gateway.route.Route> routes =
                routeLocator.getRoutes().collectList().block();
        for (String id : List.of("auth-api", "auth-oauth2", "auth-login")) {
            var route = routes.stream().filter(r -> r.getId().equals(id)).findFirst().orElseThrow();
            assertThat(route.getFilters().toString())
                    .as("route %s에 RequestRateLimiter 필터", id)
                    .contains("RequestRateLimiter");
        }
    }

    /**
     * 제품 서비스 3개도 기본값이 lb:// 여야 한다 — docker 프로필만 *_SERVICE_URI(DNS 직결)로
     * 갈아끼우고 dev/기본은 Eureka를 탄다. 기본값이 굳어버리면 dev 오프셋 클러스터가
     * 도커 컨테이너 이름을 찾다 UnknownHostException으로 죽는다.
     */
    @Test
    void productRoutesResolveViaServiceDiscoveryByDefault() {
        var routes = routeLocator.getRoutes().collectList().block();
        record Expect(String id, String host) {}
        for (Expect e : List.of(new Expect("org", "org-service"),
                new Expect("wiki", "wiki-backend"),
                new Expect("alm", "alm-backend"),
                new Expect("agent", "agent-service"))) {
            var route = routes.stream().filter(r -> r.getId().equals(e.id())).findFirst().orElseThrow();
            assertThat(route.getUri()).as("route %s", e.id()).hasScheme("lb").hasHost(e.host());
        }
    }

    /**
     * search는 다른 제품 라우트와 달리 대상이 SEARCH_MODE에서 파생된다. 기본 모드가 lite이므로
     * <b>기본 대상은 search-service가 아니라 위키</b>다 — 검색을 끈 설치가 기본값이고, 켜는 쪽이
     * SEARCH_MODE=opensearch를 명시한다(설계 §2.2). 다른 모드는 {@code SearchModeRouteTest}가 본다.
     */
    @Test
    void searchRouteDefaultsToWikiLiteSearch() {
        var routes = routeLocator.getRoutes().collectList().block();
        var search = routes.stream().filter(r -> r.getId().equals("search")).findFirst().orElseThrow();
        assertThat(search.getUri()).hasScheme("lb").hasHost("wiki-backend");
    }

    @Test
    void collaborationWebSocketRoutePrecedesWikiRestCatchAll() {
        var routes = routeLocator.getRoutes().collectList().block();
        var bootstrap = routes.stream()
                .filter(r -> r.getId().equals("wiki-collaboration-bootstrap"))
                .findFirst().orElseThrow();
        var collaboration = routes.stream()
                .filter(r -> r.getId().equals("wiki-collaboration")).findFirst().orElseThrow();
        var wiki = routes.stream().filter(r -> r.getId().equals("wiki")).findFirst().orElseThrow();

        assertThat(collaboration.getUri())
                .hasScheme("ws")
                .hasHost("localhost")
                .hasPort(19150);
        assertThat(collaboration.getOrder()).isLessThan(wiki.getOrder());
        assertThat(bootstrap.getUri())
                .hasScheme("http")
                .hasHost("localhost")
                .hasPort(19150);
        assertThat(bootstrap.getOrder()).isLessThan(collaboration.getOrder());
        assertThat(bootstrap.getPredicate().toString())
                .contains("/api/wiki/collaboration/pages/*/bootstrap");
    }

    /**
     * search 라우트만 StripPrefix=2를 갖는다(설계 §8). search-service의 컨트롤러 경로는
     * /graphql·/admin/reindex이고 /api/search 접두사를 갖지 않으므로, 이 필터가 빠지면
     * 외부 /api/search/graphql이 서비스의 존재하지 않는 /api/search/graphql로 그대로 넘어가 404가 된다.
     * org/wiki는 반대로 접두사를 갖고 있어 붙이면 안 된다.
     */
    @Test
    void searchRouteStripsApiSearchPrefix() {
        var routes = routeLocator.getRoutes().collectList().block();
        var search = routes.stream().filter(r -> r.getId().equals("search")).findFirst().orElseThrow();
        assertThat(search.getFilters().toString())
                .as("search 라우트의 StripPrefix parts=2")
                .contains("StripPrefix parts = 2");

        for (String id : List.of("org", "wiki", "alm", "agent")) {
            var route = routes.stream().filter(r -> r.getId().equals(id)).findFirst().orElseThrow();
            assertThat(route.getFilters().toString())
                    .as("route %s는 접두사를 떼지 않는다", id)
                    .doesNotContain("StripPrefix");
        }
    }

    /** 검색은 한 요청이 색인 전체를 훑을 수 있어 비용이 크다 — rate limiter 보호가 필수(설계 §8). */
    @Test
    void searchRouteHasRateLimiterFilter() {
        var routes = routeLocator.getRoutes().collectList().block();
        var search = routes.stream().filter(r -> r.getId().equals("search")).findFirst().orElseThrow();
        assertThat(search.getFilters().toString()).contains("RequestRateLimiter");
    }

    /**
     * 장시간 라우트(P-10)는 일반 라우트보다 먼저 매칭돼야 하고(선언 순서 = 매칭 순서), 대상은 일반 라우트와 같아야 한다 —
     * 다르면 docker에서 PDF·첨부만 엉뚱한 노드/주소로 간다.
     */
    @Test
    void longRunningRoutesPrecedeAndMirrorTheirProductRoute() {
        List<org.springframework.cloud.gateway.route.Route> routes =
                routeLocator.getRoutes().collectList().block();
        List<String> ids = routes.stream().map(r -> r.getId()).toList();
        for (String[] pair : new String[][]{{"wiki-export", "wiki"}, {"wiki-long", "wiki"}, {"alm-long", "alm"}}) {
            var longRoute = routes.get(ids.indexOf(pair[0]));
            var product = routes.get(ids.indexOf(pair[1]));
            assertThat(ids.indexOf(pair[0])).as(pair[0] + "가 " + pair[1] + "보다 먼저").isLessThan(ids.indexOf(pair[1]));
            assertThat(longRoute.getUri()).isEqualTo(product.getUri());
            assertThat(longRoute.getMetadata().get("response-timeout")).isEqualTo(60000);
        }
    }

    /** board 외 제품 라우트에도 CircuitBreaker(fallback 계약 503)가 있어야 한다(P-10). */
    @Test
    void productRoutesHaveCircuitBreaker() {
        List<org.springframework.cloud.gateway.route.Route> routes =
                routeLocator.getRoutes().collectList().block();
        for (String id : List.of("board", "org", "wiki", "wiki-export", "wiki-long", "alm", "alm-long", "agent", "agent-office-stream", "migration", "search")) {
            var route = routes.stream().filter(r -> r.getId().equals(id)).findFirst().orElseThrow();
            assertThat(route.getFilters().toString()).as("route %s에 CircuitBreaker", id).contains("CircuitBreaker");
        }
    }

    /**
     * 위키 세 라우트(WIKI-4)는 사용자 키 rate limit이 <b>첫 필터</b>다 — 거부가 CB 실패로 세이거나 Retry로 되풀이되지 않게.
     * 내보내기·가져오기(wiki-export)는 첨부(wiki-long)·일반(wiki)보다 먼저 매칭돼야 낮은 한도가 먹는다.
     */
    @Test
    void wikiRoutesAreUserRateLimitedFirstAndExportPrecedes() {
        var routes = routeLocator.getRoutes().collectList().block();
        List<String> ids = routes.stream().map(r -> r.getId()).toList();
        assertThat(ids.indexOf("wiki-export")).isLessThan(ids.indexOf("wiki-long"));
        assertThat(ids.indexOf("wiki-long")).isLessThan(ids.indexOf("wiki"));
        for (String id : List.of("wiki", "wiki-long", "wiki-export")) {
            var route = routes.get(ids.indexOf(id));
            assertThat(route.getFilters().get(0).toString()).as("route %s 첫 필터", id)
                    .contains("JsonRequestRateLimiter");
        }
        var export = routes.get(ids.indexOf("wiki-export"));
        assertThat(export.getPredicate().toString())
                .contains("/api/wiki/pages/*/export.pdf", "/api/wiki/pages/*/export.docx",
                        "/api/wiki/spaces/*/import/markdown")
                .doesNotContain("attachments");
    }

    /** 공동 편집 WebSocket·bootstrap은 제한하지 않는다 — 연결은 wiki 라우트에서 받은 1회 ticket으로만 열린다. */
    @Test
    void collaborationRoutesAreNotRateLimited() {
        var routes = routeLocator.getRoutes().collectList().block();
        for (String id : List.of("wiki-collaboration", "wiki-collaboration-bootstrap")) {
            var route = routes.stream().filter(r -> r.getId().equals(id)).findFirst().orElseThrow();
            assertThat(route.getFilters().toString()).as("route %s", id).doesNotContain("RateLimiter");
        }
    }

    /** 위키 한도 기본값 — 일반은 넉넉하게, 내보내기는 6토큰씩(연달아 10건, 이후 6초에 1건). */
    @Test
    void wikiRateLimitDefaultsAreBound() {
        routeLocator.getRoutes().collectList().block(); // 라우트 생성 시 FilterArgsEvent로 바인딩된다
        record Expect(String id, int rate, long burst, int tokens) {}
        for (Expect e : List.of(new Expect("wiki", 30, 300, 1),
                new Expect("wiki-long", 10, 100, 1),
                new Expect("wiki-export", 1, 60, 6))) {
            RedisRateLimiter.Config config = redisRateLimiter.getConfig().get(e.id());
            assertThat(config).as("route %s 설정", e.id()).isNotNull();
            assertThat(config.getReplenishRate()).as("%s replenishRate", e.id()).isEqualTo(e.rate());
            assertThat(config.getBurstCapacity()).as("%s burstCapacity", e.id()).isEqualTo(e.burst());
            assertThat(config.getRequestedTokens()).as("%s requestedTokens", e.id()).isEqualTo(e.tokens());
        }
    }
}
