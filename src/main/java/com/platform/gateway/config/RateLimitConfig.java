package com.platform.gateway.config;

import org.springframework.cloud.gateway.filter.ratelimit.KeyResolver;
import org.springframework.cloud.gateway.support.ipresolver.XForwardedRemoteAddressResolver;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Primary;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import reactor.core.publisher.Mono;

import java.net.InetSocketAddress;
import java.security.Principal;

@Configuration
public class RateLimitConfig {

    // nginx 1홉 뒤 — X-Forwarded-For의 맨 오른쪽(nginx가 append한 실 클라이언트 IP)만 신뢰.
    // getRemoteAddress()를 그대로 쓰면 nginx/도커 NAT IP 하나로 고정돼 전 클라이언트가
    // 단일 rate-limit 버킷을 공유한다(정상 사용자 상호 차단 + 브루트포스 격리 불가).
    // trusted-proxies(application.yml)가 XFF를 온전히 통과시키므로 여기서 실 IP를 뽑는다.
    // 클라이언트가 XFF를 위조해도 신뢰 홉이 1개라 nginx가 붙인 값만 채택 → 위조 무력.
    private final XForwardedRemoteAddressResolver clientIpResolver =
            XForwardedRemoteAddressResolver.maxTrustedIndex(1);

    /**
     * 실 클라이언트 IP 기준 rate limit 키. XFF 부재 시(직결 스모크 등) remoteAddress로 폴백.
     * {@code @Primary} — KeyResolver 빈이 둘이라 key-resolver를 지정하지 않은 RateLimiter 필터의 기본값을 이것으로 고정한다
     * (userKeyResolver 도입 전과 같은 동작).
     */
    @Bean
    @Primary
    public KeyResolver ipKeyResolver() {
        return exchange -> {
            InetSocketAddress addr = clientIpResolver.resolve(exchange);
            String ip = (addr != null && addr.getAddress() != null)
                    ? addr.getAddress().getHostAddress()
                    : "unknown";
            return Mono.just(ip);
        };
    }

    /**
     * 사용자 기준 rate limit 키(WIKI-4) — 인증된 요청은 JWT {@code sub}로, 없으면 {@code ip:<실 IP>}로 폴백.
     *
     * <p>라우트 필터는 Security 체인 <i>뒤</i>에 돌므로 여기 닿은 요청의 principal은 이미 서명·만료·issuer·audience가
     * 검증된 JWT다(PAT도 PatExchangeWebFilter가 JWT로 바꾼 뒤라 같은 경로). IP 키와 달리 사무실 NAT 뒤 여러 사람이
     * 한 버킷을 나눠 쓰지 않고, 한 사람이 IP를 바꿔도 같은 버킷이다.
     *
     * <p>PAT로 교환된 JWT({@code provider=PAT})는 {@code pat:} 접두사로 브라우저 세션({@code user:})과 버킷을 가른다 —
     * 같은 사람의 스크립트가 한도를 다 써도 그 사람의 위키 화면은 막히지 않는다.
     */
    @Bean
    public KeyResolver userKeyResolver() {
        KeyResolver ipFallback = ipKeyResolver();
        return exchange -> exchange.getPrincipal()
                .flatMap(principal -> Mono.justOrEmpty(userKey(principal)))
                .switchIfEmpty(Mono.defer(() -> ipFallback.resolve(exchange).map(ip -> "ip:" + ip)));
    }

    /** JWT 인증이 아니거나 sub가 비면 null — 호출부가 IP로 폴백한다. */
    static String userKey(Principal principal) {
        if (!(principal instanceof JwtAuthenticationToken authentication)) {
            return null;
        }
        Jwt jwt = authentication.getToken();
        String subject = jwt.getSubject();
        if (subject == null || subject.isBlank()) {
            return null;
        }
        String provider = jwt.getClaimAsString("provider");
        return ("PAT".equalsIgnoreCase(provider) ? "pat:" : "user:") + subject;
    }
}
