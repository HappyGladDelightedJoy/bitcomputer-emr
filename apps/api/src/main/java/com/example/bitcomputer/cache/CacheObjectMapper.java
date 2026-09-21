package com.example.bitcomputer.cache;

import com.fasterxml.jackson.annotation.JsonTypeInfo;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.jsontype.BasicPolymorphicTypeValidator;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;

/**
 * GenericJackson2JsonRedisSerializer 에 넘길 ObjectMapper. 기본(무인자) 생성자를 쓰지
 * 않는다 - LocalDate/LocalDateTime 에서 실패한다(이번 대상 DTO 에는 날짜 필드가 없지만
 * 기본값은 안전하게 둔다). 다형 타입 정보(default typing)를 명시적으로 켠다 - 안 켜면
 * Cache.get() 이 돌려주는 값이 원래 DTO 타입이 아니라 LinkedHashMap 이 되어 캐시
 * 적중이 ClassCastException 으로 깨진다.
 */
public final class CacheObjectMapper {

    private CacheObjectMapper() {}

    public static ObjectMapper build() {
        ObjectMapper mapper = new ObjectMapper();
        mapper.registerModule(new JavaTimeModule());
        mapper.activateDefaultTyping(
                BasicPolymorphicTypeValidator.builder().allowIfBaseType(Object.class).build(),
                ObjectMapper.DefaultTyping.NON_FINAL,
                JsonTypeInfo.As.PROPERTY);
        return mapper;
    }
}
