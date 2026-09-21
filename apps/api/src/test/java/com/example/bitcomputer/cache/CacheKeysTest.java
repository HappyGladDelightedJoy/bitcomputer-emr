package com.example.bitcomputer.cache;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * @Cacheable(key = "T(...).search(...)") 에서 쓰는 키 생성기.
 *
 * SimpleKeyGenerator 가 만드는 SimpleKey 를 그대로 두면 Redis 쪽 키 직렬화
 * (ConversionService) 가 String 이 아닌 객체를 String 으로 바꾸지 못해 죽는다.
 * 그래서 여기서 항상 String 을 만든다 - 이 테스트는 그 결과가 인자에 대해
 * 결정적(deterministic)이고, null 이 섞여도 죽지 않는지를 고정한다.
 */
class CacheKeysTest {

    @Test
    void searchKeyIsDeterministicForSameArgs() {
        String a = CacheKeys.search("감기", "A01", "name", 0, 50);
        String b = CacheKeys.search("감기", "A01", "name", 0, 50);
        assertThat(a).isEqualTo(b);
    }

    @Test
    void searchKeyDiffersWhenAnyArgDiffers() {
        String base = CacheKeys.search("감기", "A01", "name", 0, 50);
        assertThat(CacheKeys.search("몸살", "A01", "name", 0, 50)).isNotEqualTo(base);
        assertThat(CacheKeys.search("감기", "A02", "name", 0, 50)).isNotEqualTo(base);
        assertThat(CacheKeys.search("감기", "A01", "other", 0, 50)).isNotEqualTo(base);
        assertThat(CacheKeys.search("감기", "A01", "name", 1, 50)).isNotEqualTo(base);
        assertThat(CacheKeys.search("감기", "A01", "name", 0, 200)).isNotEqualTo(base);
    }

    @Test
    void searchKeyHandlesAllNullStringArgs() {
        // ViewDataBase.tsx 는 화면 진입 시 query 자체를 보내지 않는다 - 이게 가장 무거운
        // 기본 목록 조회이므로 반드시 키가 만들어지고 캐시돼야 한다.
        String key = CacheKeys.search(null, null, null, 0, 50);
        assertThat(key).isNotNull();
        assertThat(CacheKeys.search(null, null, null, 0, 50)).isEqualTo(key);
    }

    @Test
    void searchKeyTreatsNullAndBlankTheSameAsResolveSearchValueDoes() {
        // DiagnoseServiceImpl/DiseaseServiceImpl 의 resolveSearchValue 는 null 과
        // 빈 문자열을 같은 값으로 취급해 같은 DB 쿼리를 만든다. 캐시 키도 같아야
        // 같은 요청이 서로 다른 키로 흩어져 적중률을 갉아먹지 않는다.
        assertThat(CacheKeys.search(null, null, null, 0, 50))
                .isEqualTo(CacheKeys.search("", "", "", 0, 50));
    }

    @Test
    void idKeyIsDeterministic() {
        assertThat(CacheKeys.id(42)).isEqualTo(CacheKeys.id(42));
        assertThat(CacheKeys.id(1)).isNotEqualTo(CacheKeys.id(2));
    }

    @Test
    void idKeyIsAStringNotAnIntegerBox() {
        // ConversionService 가 SimpleKey/Integer 를 String 으로 못 바꿔 죽는 문제를
        // 피하려고 존재하는 메서드다 - 반환 타입이 실제로 String 이어야 의미가 있다.
        Object key = CacheKeys.id(7);
        assertThat(key).isInstanceOf(String.class);
    }
}
