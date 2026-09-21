package com.example.bitcomputer.jwt;

import com.example.bitcomputer.config.CookieFactory;
import com.example.bitcomputer.entity.Role;
import com.example.bitcomputer.observability.BusinessSpan;
import com.example.bitcomputer.observability.RedisMetrics;
import com.example.bitcomputer.observability.SafeDiagnostic;
import com.example.bitcomputer.serviceImpl.TokenBlacklistService;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.util.List;
import java.util.Set;

/**
 * 요청의 access token 을 검증해 SecurityContext 를 채운다.
 *
 * 경로별 허용 여부는 SecurityConfig 가 결정한다. 이 필터는 인증 정보를 싣기만
 * 하고, 토큰이 없거나 잘못됐으면 컨텍스트를 비운 채 통과시킨다.
 */
@Component
public class JwtAuthenticationFilter extends OncePerRequestFilter {

    private static final Logger log = LoggerFactory.getLogger(JwtAuthenticationFilter.class);

    // 로그인·회원가입 경로. resolveToken 은 경로를 모른 채 쿠키부터 보므로, 여기서
    // 걸러 주지 않으면 아직 만료되지 않은 access_token 쿠키를 든 브라우저가 Redis
    // 장애 중 /api/user/login 을 쳐도 503 이 난다 - 로그인은 Redis 를 전혀 쓰지
    // 않는데도 재로그인 탈출구가 막힌다(이 필터가 503 으로 막으려는 바로 그 로그인
    // 무한 루프를 다른 경로로 다시 만드는 셈이다).
    //
    // /actuator/health 는 일부러 넣지 않았다 - CsrfTest.secondConsecutiveAuthenticatedRequestKeepsCsrfCookieAlive
    // 가 정확히 "/actuator/health 를 유효한 토큰 쿠키로 호출하면 이 필터가 SecurityContext 를
    // 채운다"에 기대어 SessionManagementFilter 의 CSRF 쿠키 회전 회귀를 재현한다 - 이 경로에서
    // 토큰 처리를 건너뛰면 그 회귀 테스트가 깨진다. SecurityConfig 의 permitAll 매처와 이
    // 목록이 따로 관리되어 둘이 벌어질 수 있다는 점은 알고 있다 - 지금은 이 필터가 실제로
    // 문제를 일으키는 좁은 범위(로그인·회원가입)만 다룬다.
    private static final Set<String> PATHS_WITHOUT_TOKEN_PROCESSING =
            Set.of("/api/user/login", "/api/user/register");

    private final JwtTokenProvider jwtTokenProvider;
    private final TokenBlacklistService tokenBlacklistService;

    public JwtAuthenticationFilter(JwtTokenProvider jwtTokenProvider,
                                   TokenBlacklistService tokenBlacklistService) {
        this.jwtTokenProvider = jwtTokenProvider;
        this.tokenBlacklistService = tokenBlacklistService;
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        return PATHS_WITHOUT_TOKEN_PROCESSING.contains(request.getServletPath());
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request,
                                    HttpServletResponse response,
                                    FilterChain filterChain) throws ServletException, IOException {

        String token = resolveToken(request);

        if (token != null && jwtTokenProvider.validateToken(token)) {
            boolean blacklisted;
            try {
                blacklisted = tokenBlacklistService.isBlacklisted(token);
            } catch (DataAccessException e) {
                // Redis 장애로 블랙리스트 조회 자체가 불가능하다. 두 가지를 다 피해야 한다:
                //   - 통과(fail-open, SecurityContext 에 인증을 싣고 계속 진행): 로그아웃한
                //     (블랙리스트에 있어야 할) 토큰이 그대로 인증돼 버린다 - 진짜 보안 구멍이다.
                //   - filterChain.doFilter 로 계속 진행하되 인증은 싣지 않기: 이건 구멍이 아니다 -
                //     SecurityConfig 의 anyRequest().hasAnyRole(...) 에 걸려 미인증 요청으로
                //     401 이 난다. 문제는 그 401 자체다: apps/web 의 interceptors.ts 가 401 을
                //     "로그아웃"으로 보고 /login 으로 하드 리다이렉트하는데, 로그인 경로는 Redis 를
                //     안 쓰므로 성공하고, 곧바로 다음 요청이 같은 이유로 다시 401 이 되어 로그인
                //     무한 루프가 된다.
                // 그래서 "다시 시도 가능한 일시 장애"인 503 으로 단락시키고, 이 요청은 더 진행하지
                // 않는다(filterChain.doFilter 를 부르지 않는다) - 401 도, 그로 인한 로그인 무한
                // 루프도 만들지 않기 위해서다.
                RedisMetrics.lookupFailed("token_blacklist_check");
                log.warn("Redis 블랙리스트 조회 실패로 인증을 503 으로 단락 - {}",
                        SafeDiagnostic.error(e)
                                .dependency(SafeDiagnostic.Dependency.REDIS)
                                .stage(SafeDiagnostic.Stage.CONNECT));
                BusinessSpan.failure("REDIS_UNAVAILABLE");
                response.setStatus(HttpServletResponse.SC_SERVICE_UNAVAILABLE);
                return;
            }

            if (!blacklisted) {
                String username = jwtTokenProvider.extractUsername(token);
                Role role = jwtTokenProvider.extractRole(token);

                var authority = new SimpleGrantedAuthority("ROLE_" + role.name());
                var authentication = new UsernamePasswordAuthenticationToken(
                        username, null, List.of(authority));
                SecurityContextHolder.getContext().setAuthentication(authentication);
                // username 은 스팬에 싣지 않는다. 역할만으로 권한 문제를 가른다.
                BusinessSpan.actorRole(role.name());
            }
        }

        filterChain.doFilter(request, response);
    }

    /** 쿠키를 우선 보고, 없으면 Authorization 헤더를 본다(도구·테스트 편의). */
    private String resolveToken(HttpServletRequest request) {
        Cookie[] cookies = request.getCookies();
        if (cookies != null) {
            for (Cookie cookie : cookies) {
                if (CookieFactory.ACCESS_TOKEN_COOKIE.equals(cookie.getName())) {
                    return cookie.getValue();
                }
            }
        }
        String header = request.getHeader("Authorization");
        if (header != null && header.startsWith("Bearer ")) {
            return header.substring(7);
        }
        return null;
    }
}
