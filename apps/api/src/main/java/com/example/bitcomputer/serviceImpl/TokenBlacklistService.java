package com.example.bitcomputer.serviceImpl;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Set;
import java.util.concurrent.TimeUnit;

/**
 * 로그아웃한 access token 을 만료 때까지 Redis 에 표시한다.
 *
 * <p>키에 토큰 원문을 넣지 않고 SHA-256 16진수(소문자)를 넣는다. OTel 에이전트의 Lettuce 계측이
 * 명령 인자를 스팬 {@code db.statement} 에 싣는데, sanitizer 가 EXISTS 의 키를 지우지 않는다.
 * 원문이면 아직 유효한 토큰(대기 토큰은 sub 에 patient_id)이 APM 으로 그대로 나간다.
 */
@Service
public class TokenBlacklistService {

    private final RedisTemplate<String, Object> redisTemplate;
    private static final String BLACKLIST_PREFIX = "blacklist:";

    public TokenBlacklistService(RedisTemplate<String, Object> redisTemplate) {
        this.redisTemplate = redisTemplate;
    }

    public void blacklistToken(String token, long expirationTimeInSeconds) {
        redisTemplate.opsForValue().set(key(token), "blacklisted", expirationTimeInSeconds, TimeUnit.SECONDS);
    }

    public boolean isBlacklisted(String token) {
        if (Boolean.TRUE.equals(redisTemplate.hasKey(key(token)))) {
            return true;
        }
        // 전환 기간에만 옛 원문 키를 본다. 배포 전에 로그아웃한 토큰의 키는 TTL 이 토큰의 남은
        // 수명이라 access token 유효기간(28800초)이 지나면 모두 사라진다. 그 뒤 이 조회를 지운다.
        // 그동안 이 EXISTS 의 db.statement 는 gateway redact 가 redis 스팬에서 지운다.
        return Boolean.TRUE.equals(redisTemplate.hasKey(BLACKLIST_PREFIX + token));
    }

    public void clearBlacklist() {
        // 해시 키와 옛 원문 키가 둘 다 이 패턴에 걸린다.
        Set<String> keys = redisTemplate.keys(BLACKLIST_PREFIX + "*");
        if (keys != null && !keys.isEmpty()) {
            redisTemplate.delete(keys);
        }
    }

    static String key(String token) {
        return BLACKLIST_PREFIX + sha256Hex(token);
    }

    private static String sha256Hex(String token) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(token.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException e) {
            // Java 플랫폼은 SHA-256 을 반드시 제공하므로 여기 오지 않는다.
            throw new IllegalStateException("SHA-256 을 쓸 수 없다", e);
        }
    }
}
