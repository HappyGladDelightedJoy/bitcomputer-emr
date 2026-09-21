package com.example.bitcomputer.cache;

/**
 * 읽기 캐시(@Cacheable) 이름. 문자열을 여기저기 흩어 쓰지 않으려고 모아 둔다.
 * PHI 가 없는 기준 데이터(진단명·상병명·부서)만 대상이다 - 환자·진료 캐시는
 * 다음 PR 이다.
 */
public final class CacheNames {
    public static final String DIAGNOSES = "diagnoses";
    public static final String DIAGNOSE = "diagnose";
    public static final String DISEASES = "diseases";
    public static final String DISEASE = "disease";
    public static final String DEPTS = "depts";

    private CacheNames() {}
}
