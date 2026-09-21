package com.example.bitcomputer.jwt;

import com.example.bitcomputer.entity.Role;
import com.example.bitcomputer.observability.MetricCapture;
import com.example.bitcomputer.serviceImpl.TokenBlacklistService;
import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.common.Attributes;
import jakarta.servlet.FilterChain;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.security.core.context.SecurityContextHolder;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Redis 가 죽었을 때 블랙리스트 조회가 API 장애로 번지지 않는지 본다.
 *
 * <p>OncePerRequestFilter.doFilter() 의 "이미 처리했는가" 디스패치 분기는 이 테스트의
 * 관심사가 아니다 - doFilterInternal 을 같은 패키지에서 바로 불러 필터가 실제로
 * 구현하는 결정(503 단락·통과·인증)만 검증한다. shouldNotFilter 는 예외다 - 토큰 처리
 * 자체를 건너뛰는지가 검증 대상이므로 별도로 직접 부른다.
 */
class JwtAuthenticationFilterTest {

    private static final String TOKEN = "test-token";

    private final JwtTokenProvider jwtTokenProvider = mock(JwtTokenProvider.class);
    private final TokenBlacklistService tokenBlacklistService = mock(TokenBlacklistService.class);
    private final JwtAuthenticationFilter filter =
            new JwtAuthenticationFilter(jwtTokenProvider, tokenBlacklistService);

    @AfterEach
    void clearSecurityContext() {
        SecurityContextHolder.clearContext();
    }

    private HttpServletRequest requestWithBearerToken(String token) {
        HttpServletRequest request = mock(HttpServletRequest.class);
        when(request.getCookies()).thenReturn(null);
        when(request.getHeader("Authorization")).thenReturn(token == null ? null : "Bearer " + token);
        return request;
    }

    @Test
    void redisConnectionFailureDuringBlacklistCheckShortCircuitsWith503() throws Exception {
        HttpServletRequest request = requestWithBearerToken(TOKEN);
        HttpServletResponse response = mock(HttpServletResponse.class);
        FilterChain chain = mock(FilterChain.class);

        when(jwtTokenProvider.validateToken(TOKEN)).thenReturn(true);
        when(tokenBlacklistService.isBlacklisted(TOKEN))
                .thenThrow(new RedisConnectionFailureException("connection refused"));

        try (MetricCapture capture = new MetricCapture()) {
            filter.doFilterInternal(request, response, chain);

            verify(response).setStatus(HttpServletResponse.SC_SERVICE_UNAVAILABLE);
            verify(chain, never()).doFilter(any(), any());
            assertThat(SecurityContextHolder.getContext().getAuthentication())
                    .as("Redis 장애로 조회를 못 했으면 인증을 SecurityContext 에 싣지 않아야 한다")
                    .isNull();
            assertThat(capture.sum("emr.redis.lookup_failed",
                    Attributes.of(AttributeKey.stringKey("operation"), "token_blacklist_check")))
                    .isEqualTo(1);
        }
    }

    @Test
    void redisQueryTimeoutDuringBlacklistCheckAlsoShortCircuitsWith503() throws Exception {
        HttpServletRequest request = requestWithBearerToken(TOKEN);
        HttpServletResponse response = mock(HttpServletResponse.class);
        FilterChain chain = mock(FilterChain.class);

        when(jwtTokenProvider.validateToken(TOKEN)).thenReturn(true);
        when(tokenBlacklistService.isBlacklisted(TOKEN))
                .thenThrow(new QueryTimeoutException("command timed out"));

        filter.doFilterInternal(request, response, chain);

        verify(response).setStatus(HttpServletResponse.SC_SERVICE_UNAVAILABLE);
        verify(chain, never()).doFilter(any(), any());
        assertThat(SecurityContextHolder.getContext().getAuthentication()).isNull();
    }

    @Test
    void unrelatedRuntimeExceptionFromBlacklistCheckIsNotTurnedInto503() {
        HttpServletRequest request = requestWithBearerToken(TOKEN);
        HttpServletResponse response = mock(HttpServletResponse.class);
        FilterChain chain = mock(FilterChain.class);

        when(jwtTokenProvider.validateToken(TOKEN)).thenReturn(true);
        when(tokenBlacklistService.isBlacklisted(TOKEN))
                .thenThrow(new IllegalStateException("Redis 와 무관한 버그"));

        // Redis 데이터 접근 예외가 아닌 RuntimeException 까지 503 으로 삼키면 안 된다 -
        // 필터 밖으로 그대로 전파돼야(원래 동작대로) 진짜 버그가 가려지지 않는다.
        org.junit.jupiter.api.Assertions.assertThrows(IllegalStateException.class,
                () -> filter.doFilterInternal(request, response, chain));
        verify(response, never()).setStatus(HttpServletResponse.SC_SERVICE_UNAVAILABLE);
    }

    @Test
    void requestWithoutTokenPassesThroughEvenWhenRedisIsDown() throws Exception {
        HttpServletRequest request = requestWithBearerToken(null);
        HttpServletResponse response = mock(HttpServletResponse.class);
        FilterChain chain = mock(FilterChain.class);

        filter.doFilterInternal(request, response, chain);

        verify(chain).doFilter(request, response);
        verify(response, never()).setStatus(HttpServletResponse.SC_SERVICE_UNAVAILABLE);
        verify(tokenBlacklistService, never()).isBlacklisted(any());
        assertThat(SecurityContextHolder.getContext().getAuthentication()).isNull();
    }

    @Test
    void blacklistedTokenIsNotAuthenticatedButChainStillContinues() throws Exception {
        // 로그아웃 무효화가 실제로 걸리는지 - 이 필터가 존재하는 이유다. isBlacklisted 가
        // true 를 돌려주면 SecurityContext 에 인증을 싣지 않아야 하고(로그아웃된 토큰이
        // 인증된 것처럼 취급되면 안 된다), 503 도 아니다(Redis 는 정상 응답했다) -
        // filterChain.doFilter 로 계속 진행해 SecurityConfig 의 인가 규칙이 401 로
        // 마무리 짓게 둔다.
        HttpServletRequest request = requestWithBearerToken(TOKEN);
        HttpServletResponse response = mock(HttpServletResponse.class);
        FilterChain chain = mock(FilterChain.class);

        when(jwtTokenProvider.validateToken(TOKEN)).thenReturn(true);
        when(tokenBlacklistService.isBlacklisted(TOKEN)).thenReturn(true);

        filter.doFilterInternal(request, response, chain);

        verify(chain).doFilter(request, response);
        verify(response, never()).setStatus(HttpServletResponse.SC_SERVICE_UNAVAILABLE);
        assertThat(SecurityContextHolder.getContext().getAuthentication())
                .as("블랙리스트에 있는(로그아웃된) 토큰은 인증을 싣지 않아야 한다")
                .isNull();
    }

    @Test
    void validTokenNotBlacklistedAuthenticatesAndPassesThrough() throws Exception {
        HttpServletRequest request = requestWithBearerToken(TOKEN);
        HttpServletResponse response = mock(HttpServletResponse.class);
        FilterChain chain = mock(FilterChain.class);

        when(jwtTokenProvider.validateToken(TOKEN)).thenReturn(true);
        when(tokenBlacklistService.isBlacklisted(TOKEN)).thenReturn(false);
        when(jwtTokenProvider.extractUsername(TOKEN)).thenReturn("dr.kim");
        when(jwtTokenProvider.extractRole(TOKEN)).thenReturn(Role.DOCTOR);

        filter.doFilterInternal(request, response, chain);

        verify(chain).doFilter(request, response);
        assertThat(SecurityContextHolder.getContext().getAuthentication()).isNotNull();
        assertThat(SecurityContextHolder.getContext().getAuthentication().getName()).isEqualTo("dr.kim");
    }

    @Test
    void shouldNotFilterSkipsLoginAndRegister() {
        // 로그인·회원가입은 resolveToken·블랙리스트 조회를 아예 타지 않아야 한다 - 그래야
        // 아직 만료되지 않은 access_token 쿠키를 든 브라우저가 Redis 장애 중에도
        // /api/user/login 으로 재로그인할 수 있다(로그인은 Redis 를 쓰지 않는다).
        for (String path : List.of("/api/user/login", "/api/user/register")) {
            HttpServletRequest request = mock(HttpServletRequest.class);
            when(request.getServletPath()).thenReturn(path);

            assertThat(filter.shouldNotFilter(request))
                    .as(path + " 는 토큰 처리를 건너뛰어야 한다")
                    .isTrue();
        }
    }

    @Test
    void shouldNotFilterStillProcessesActuatorHealthAndOtherPaths() {
        // /actuator/health 는 SecurityConfig 에서 permitAll 이지만 일부러 건너뛰지
        // 않는다 - CsrfTest 가 이 경로를 유효한 토큰 쿠키로 호출해 "인증된 요청"
        // 취급되는 것에 기대어 CSRF 쿠키 회전 회귀를 재현한다(JwtAuthenticationFilter
        // 주석 참고).
        for (String path : List.of("/actuator/health", "/api/patients/1")) {
            HttpServletRequest request = mock(HttpServletRequest.class);
            when(request.getServletPath()).thenReturn(path);

            assertThat(filter.shouldNotFilter(request)).as(path).isFalse();
        }
    }
}
