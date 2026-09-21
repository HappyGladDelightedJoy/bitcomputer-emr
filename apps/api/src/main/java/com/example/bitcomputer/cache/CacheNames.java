package com.example.bitcomputer.cache;

import java.util.Set;

/**
 * 읽기 캐시(@Cacheable) 이름. 문자열을 여기저기 흩어 쓰지 않으려고 모아 둔다.
 *
 * <p>두 묶음이다.
 * <ul>
 *   <li>{@link #REFERENCE} - PHI 가 없는 기준 데이터(진단명·상병명·부서). TTL 600초.</li>
 *   <li>{@link #PHI} - 환자·진료 데이터. 값에 환자 식별 정보가 들어간다(특히
 *       {@link #PATIENTS_ALL} 값에는 전 환자의 주민등록번호가 포함된다). 스테일 허용
 *       범위가 훨씬 좁으므로 TTL 을 짧게 잡는다.</li>
 * </ul>
 *
 * <p>캐시하지 않는 것: {@code createPatient}(= POST /api/patients/get_patient_id, 읽기가
 * 아니라 upsert 다), {@code get_role}(권한 판정 결과), {@code historyId -> employeeId}
 * 소유자 정보(권한 판정 입력값).
 */
public final class CacheNames {
    public static final String DIAGNOSES = "diagnoses";
    public static final String DIAGNOSE = "diagnose";
    public static final String DISEASES = "diseases";
    public static final String DISEASE = "disease";
    public static final String DEPTS = "depts";

    /** PatientServiceImpl.getAllPatients() - 키는 'all' 하나. 값에 주민등록번호가 들어간다. */
    public static final String PATIENTS_ALL = "patients-all";

    /** PatientServiceImpl.searchPatientById(id) - 키는 환자 id. */
    public static final String PATIENT = "patient";

    /** 환자 한 명의 진료 기록 <b>전체</b> 목록 - 키는 환자 id(기간은 키에 넣지 않는다). */
    public static final String HISTORY_LIST = "historyList";

    /** 진료 기록 하나에 달린 상병 목록 - 키는 historyId(소유자 검사는 캐시 밖에 있다). */
    public static final String HISTORY_DISEASES = "historyDiseases";

    /** 진료 기록 하나에 달린 처방 목록 - 키는 historyId(소유자 검사는 캐시 밖에 있다). */
    public static final String HISTORY_DIAGNOSES = "historyDiagnoses";

    public static final Set<String> REFERENCE = Set.of(DIAGNOSES, DIAGNOSE, DISEASES, DISEASE, DEPTS);

    public static final Set<String> PHI =
            Set.of(PATIENTS_ALL, PATIENT, HISTORY_LIST, HISTORY_DISEASES, HISTORY_DIAGNOSES);

    private CacheNames() {}
}
