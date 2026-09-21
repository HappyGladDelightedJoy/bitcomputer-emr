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
 *
 * <p>구분자는 눈에 보이는 문자여야 한다. 예전 구분자(NUL, U+0000)는 운영 중
 * {@code redis-cli} 로 키를 조회하면 셸에서 문자가 깨져 키가 아예 없는 것처럼 보였고,
 * 실제로 오진으로 이어졌다. 아래 두 축을 같이 고정한다: (1) 키에 제어문자가 없다,
 * (2) 구분자가 검색어에 들어와도 서로 다른 입력이 같은 키로 뭉개지지 않는다.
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

    @Test
    void keyContainsNoControlCharactersSoRedisCliCanShowIt() {
        // 운영 오진의 원인이었던 부분이다 - NUL 같은 제어문자가 섞이면 redis-cli 출력이
        // 셸에서 깨져 키가 없는 것처럼 보인다. 한글·빈 값이 섞인 최악의 경우로 확인한다.
        String key = CacheKeys.search("감기", null, "", 0, 50);

        assertThat(key.chars().filter(Character::isISOControl).count())
                .as("키에 제어문자가 있으면 redis-cli 로 읽을 수 없다: %s", key)
                .isZero();
        assertThat(key).contains(CacheKeys.SEPARATOR);
    }

    @Test
    void separatorIsAVisiblePrintableCharacter() {
        assertThat(CacheKeys.SEPARATOR).hasSize(1);
        assertThat(Character.isISOControl(CacheKeys.SEPARATOR.charAt(0))).isFalse();
    }

    @Test
    void separatorInsideAnArgumentDoesNotCollideWithAFieldBoundary() {
        // 구분자를 눈에 보이는 문자로 바꾼 대가로, 검색어에 그 문자가 들어올 수 있게 됐다.
        // 이스케이프가 없으면 아래 두 입력이 같은 키가 되어, 서로 다른 조회가 한 캐시
        // 항목을 공유한다(= 다른 조건의 결과를 돌려준다).
        String sep = CacheKeys.SEPARATOR;
        assertThat(CacheKeys.search("a" + sep + "b", "c", null, 0, 50))
                .isNotEqualTo(CacheKeys.search("a", "b" + sep + "c", null, 0, 50));
    }

    @Test
    void escapeCharacterInsideAnArgumentDoesNotCollideEither() {
        // 이스케이프 문자 자체가 검색어에 들어와도 같은 문제가 난다 - 백슬래시를 먼저
        // 이중화해야 구분자 이스케이프와 구분된다.
        String sep = CacheKeys.SEPARATOR;
        assertThat(CacheKeys.search("a\\", "b", null, 0, 50))
                .isNotEqualTo(CacheKeys.search("a", "\\b", null, 0, 50));
        assertThat(CacheKeys.search("a\\" + sep + "b", "c", null, 0, 50))
                .isNotEqualTo(CacheKeys.search("a\\", "b" + sep + "c", null, 0, 50));
    }

    @Test
    void escapingIsReversibleSoDistinctInputsStayDistinct() {
        // 전수는 못 하니, 구분자·이스케이프 문자가 섞인 조합을 만들어 전부 서로 다른
        // 키가 나오는지 본다(단사성). 같은 키가 둘 나오면 즉시 실패한다.
        String sep = CacheKeys.SEPARATOR;
        String[] values = {"", "a", sep, "\\", sep + sep, "\\" + sep, sep + "\\", "a" + sep + "b", "a\\b"};

        java.util.Map<String, String> seen = new java.util.HashMap<>();
        for (String first : values) {
            for (String second : values) {
                String key = CacheKeys.search(first, second, null, 0, 50);
                String input = "[" + first + "][" + second + "]";
                String previous = seen.put(key, input);
                assertThat(previous)
                        .as("서로 다른 입력 %s 와 %s 가 같은 키 %s 를 만든다", previous, input, key)
                        .isNull();
            }
        }
    }
}
