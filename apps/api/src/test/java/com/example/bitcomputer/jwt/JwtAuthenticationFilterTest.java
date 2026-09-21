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

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Redis 가 죽었을 때 블랙리스트 조회가 API 장애로 번지지 않는지 본다.
 *
 * <p>OncePerRequestFilter.doFilter() 의 "이미 처리했는가" 디스패치 분기(shouldNotFilter 등)는
 * 이 테스트의 관심사가 아니다 - doFilterInternal 을 같은 패키지에서 바로 불러 필터가
 * 실제로 구현하는 결정(503 단락·통과·인증)만 검증한다.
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
}
