package com.example.bitcomputer.serviceImpl;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.data.redis.core.ValueOperations;

import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

/**
 * Redis 키에 토큰 원문이 실리지 않는지 본다. 키는 Lettuce 스팬의 db.statement 로 그대로 나간다.
 */
class TokenBlacklistServiceTest {

    // sub 에 patient_id 가 든 대기 토큰 모양. 서명 자리는 'signature' 를 base64 로 적은 것이라 가짜다.
    // 이 값을 바꾸면 .gitleaks.toml 의 allowlist 정규식도 같이 바꾼다.
    private static final String TOKEN = "eyJhbGciOiJIUzUxMiJ9.eyJzdWIiOiIxMjM0In0.c2lnbmF0dXJl";
    // printf '%s' "$TOKEN" | sha256sum
    private static final String HASHED_KEY =
            "blacklist:b7b550c8a7eaa2afb80a051de6fcee2a80a37f7f502974b85871d1d176f74efa";
    private static final String LEGACY_KEY = "blacklist:" + TOKEN;

    private RedisTemplate<String, Object> redisTemplate;
    private ValueOperations<String, Object> valueOperations;
    private TokenBlacklistService service;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        redisTemplate = mock(RedisTemplate.class);
        valueOperations = mock(ValueOperations.class);
        when(redisTemplate.opsForValue()).thenReturn(valueOperations);
        service = new TokenBlacklistService(redisTemplate);
    }

    @Test
    @DisplayName("블랙리스트 등록은 SHA-256 키 하나만 같은 TTL 로 쓰고 원문 키는 쓰지 않는다")
    void blacklistWritesOnlyTheHashedKey() {
        service.blacklistToken(TOKEN, 1234L);

        ArgumentCaptor<String> key = ArgumentCaptor.forClass(String.class);
        verify(valueOperations).set(key.capture(), eq("blacklisted"), eq(1234L), eq(TimeUnit.SECONDS));
        assertThat(key.getValue()).isEqualTo(HASHED_KEY);
        assertThat(key.getValue()).doesNotContain(TOKEN).doesNotContain("eyJ");
        verifyNoMoreInteractions(valueOperations);
    }

    @Test
    @DisplayName("해시 키가 있으면 옛 원문 키는 조회하지 않는다")
    void hashedHitSkipsTheLegacyLookup() {
        when(redisTemplate.hasKey(HASHED_KEY)).thenReturn(true);

        assertThat(service.isBlacklisted(TOKEN)).isTrue();
        verify(redisTemplate, never()).hasKey(LEGACY_KEY);
    }

    @Test
    @DisplayName("전환 기간에는 해시 키 다음에 옛 원문 키를 본다")
    void legacyKeyIsCheckedAfterTheHashedKey() {
        when(redisTemplate.hasKey(HASHED_KEY)).thenReturn(false);
        when(redisTemplate.hasKey(LEGACY_KEY)).thenReturn(true);

        assertThat(service.isBlacklisted(TOKEN)).isTrue();
        InOrder order = inOrder(redisTemplate);
        order.verify(redisTemplate).hasKey(HASHED_KEY);
        order.verify(redisTemplate).hasKey(LEGACY_KEY);
    }

    @Test
    @DisplayName("둘 다 없으면 블랙리스트가 아니다")
    void notBlacklistedWhenNeitherKeyExists() {
        when(redisTemplate.hasKey(anyString())).thenReturn(false);

        assertThat(service.isBlacklisted(TOKEN)).isFalse();
    }

    @Test
    @DisplayName("키는 소문자 16진수 64자이고 토큰마다 다르다")
    void keyIsLowercaseHexOfTheToken() {
        assertThat(TokenBlacklistService.key(TOKEN)).isEqualTo(HASHED_KEY);
        assertThat(TokenBlacklistService.key(TOKEN + "x"))
                .matches("^blacklist:[0-9a-f]{64}$")
                .isNotEqualTo(HASHED_KEY);
    }
}
