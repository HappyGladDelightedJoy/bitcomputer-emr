-- OTel Collector 의 sql_query 수신기가 쓰는 읽기 전용 계정과 뷰를 만든다.
--
-- 마스터 사용자로 실행한다. 몇 번을 돌려도 같은 상태로 수렴한다.
-- **비밀번호를 바꿀 때는 이 파일을 돌리지 않는다.** 아래 ALTER USER 가 옛 비밀번호를
-- 바로 무효로 만들어 떠 있는 수집기가 끊긴다. README.md 3절의 이중 비밀번호 절차를 따른다.
--
-- **비밀번호는 이 파일에 없다.** 실행하는 쪽이 세션 변수 한 줄을 앞에 붙여 흘려 넣는다:
--
--   { printf "SET @reader_password = '%s';\n" "$READER_PASSWORD"; \
--     cat scripts/observability/create-reader.sql; } | mysql ... bitcomputer
--
-- 값은 emr-platform/prod/observability-db 의 password 다. 절차 전체는 README.md.
-- **mysql 프롬프트에 직접 치지 않는다.** SSM 셸 세션 로깅이 켜져 있으면 친 글자가
-- 그대로 CloudWatch Logs 에 남는다.
--
-- 파이프로 넣으면 첫 오류에서 멈춘다. 반면 SOURCE 는 오류가 나도 다음 문장으로
-- 넘어가므로, 비밀번호를 쓰는 문장마다 따로 막아 둔다.
--
-- **뷰는 bitcomputer 가 아니라 emr_observability 스키마에 둔다.** 수집 계정이 앱
-- 스키마를 아예 보지 못하고, bitcomputer 덤프에 DEFINER 가 박힌 객체가 섞이지 않는다.
--
-- **시각 컬럼은 Asia/Seoul 벽시계 값이다.** 엔티티가 LocalDateTime.now(Asia/Seoul)
-- 로 채우고, JVM(TZ=UTC)과 JDBC(serverTimezone=UTC)가 변환 없이 그대로 넣는다.
-- 뷰가 9시간을 빼 UTC 로 내보내므로 수집 쿼리는 UTC_TIMESTAMP() 와만 비교한다.
-- 한국은 서머타임이 없어 고정 9시간이 맞다.
SET NAMES utf8mb4;

-- ---------- 0. 비밀번호 확인 ----------
-- 비었거나 32자보다 짧으면 준비된 문장이 문법 오류로 끝난다. 오류 문구에 아래
-- 이름이 그대로 찍힌다.
SET @reader_password_guard = IF(COALESCE(CHAR_LENGTH(@reader_password), 0) >= 32, NULL,
  'reader_password_is_not_set_or_shorter_than_32_chars');
SET @stmt = COALESCE(@reader_password_guard, 'DO 0');
PREPARE stmt FROM @stmt;
EXECUTE stmt;
DEALLOCATE PREPARE stmt;

-- ---------- 1. 뷰 ----------
-- 상태와 시각만 내보낸다. job_id·patient_id·history_id·requested_by·
-- request_payload_json·medical_certificate·verification_json·last_error 등은
-- 뷰에 없다 - 수집 계정이 읽을 수 있는 것은 여기 적힌 네 컬럼뿐이다.
-- 예외는 integrity_checks 로, 검사 이름과 건수만 준다.
CREATE DATABASE IF NOT EXISTS emr_observability CHARACTER SET utf8mb4;

CREATE OR REPLACE ALGORITHM = MERGE SQL SECURITY DEFINER
VIEW emr_observability.validation_job_state AS
SELECT
  status,
  created_at   - INTERVAL 9 HOUR AS created_at_utc,
  started_at   - INTERVAL 9 HOUR AS started_at_utc,
  completed_at - INTERVAL 9 HOUR AS completed_at_utc
FROM bitcomputer.validation_job;

CREATE OR REPLACE ALGORITHM = MERGE SQL SECURITY DEFINER
VIEW emr_observability.certificate_job_state AS
SELECT
  status,
  created_at   - INTERVAL 9 HOUR AS created_at_utc,
  started_at   - INTERVAL 9 HOUR AS started_at_utc,
  completed_at - INTERVAL 9 HOUR AS completed_at_utc
FROM bitcomputer.certificate_job;

-- 정합성 대조. 위반 건수만 내보낸다 - 어떤 행이 위반인지(식별자)는 뷰 밖으로 나가지 않는다.
-- 7행 고정. FK 로 이미 막힌 관계(history->patient, history_diagnose->history,
-- waiting->patient)는 검사하지 않는다. 집계가 있어 MERGE 가 아니라 TEMPTABLE 이다.
-- 시각 비교는 벽시계(Asia/Seoul) 컬럼과 UTC_TIMESTAMP() + 9시간으로 한다.
CREATE OR REPLACE ALGORITHM = TEMPTABLE SQL SECURITY DEFINER
VIEW emr_observability.integrity_checks AS
SELECT 'validation_done_without_result' AS check_name, COUNT(*) AS violation_count
FROM bitcomputer.validation_job j
LEFT JOIN bitcomputer.validation_result r ON r.id = j.result_id
WHERE j.status = 'DONE' AND r.id IS NULL
UNION ALL
SELECT 'validation_result_orphan', COUNT(*)
FROM bitcomputer.validation_result r
WHERE r.event_id = 0
  AND NOT EXISTS (SELECT 1 FROM bitcomputer.validation_job j WHERE j.result_id = r.id)
UNION ALL
SELECT 'job_history_missing',
       (SELECT COUNT(*) FROM bitcomputer.validation_job j
        WHERE NOT EXISTS (SELECT 1 FROM bitcomputer.history h WHERE h.id = j.history_id))
     + (SELECT COUNT(*) FROM bitcomputer.certificate_job c
        WHERE c.history_id IS NOT NULL
          AND NOT EXISTS (SELECT 1 FROM bitcomputer.history h WHERE h.id = c.history_id))
UNION ALL
SELECT 'prescription_duplicate_code', COUNT(*)
FROM (SELECT history_id, code FROM bitcomputer.history_diagnose
      GROUP BY history_id, code HAVING COUNT(*) > 1) d
UNION ALL
SELECT 'disease_duplicate_code', COUNT(*)
FROM (SELECT history_id, code FROM bitcomputer.history_disease
      GROUP BY history_id, code HAVING COUNT(*) > 1) d
UNION ALL
SELECT 'validation_stuck', COUNT(*)
FROM bitcomputer.validation_job
WHERE status IN ('PENDING', 'RUNNING')
  AND COALESCE(started_at, created_at) < UTC_TIMESTAMP() + INTERVAL 9 HOUR - INTERVAL 30 MINUTE
UNION ALL
SELECT 'certificate_done_without_text', COUNT(*)
FROM bitcomputer.certificate_job
WHERE status = 'DONE' AND (medical_certificate IS NULL OR TRIM(medical_certificate) = '');

-- ---------- 2. 계정 ----------
-- 호스트는 % 다. 네트워크 경계는 RDS 보안 그룹(앱 서브넷 CIDR)이 맡는다.
-- REQUIRE SSL 이라 평문 접속은 비밀번호가 맞아도 거부된다.
SET @stmt = COALESCE(@reader_password_guard, CONCAT(
  'CREATE USER IF NOT EXISTS ''otel_job_reader''@''%'' IDENTIFIED BY ', QUOTE(@reader_password),
  ' REQUIRE SSL'));
PREPARE stmt FROM @stmt;
EXECUTE stmt;
DEALLOCATE PREPARE stmt;

-- 이미 있던 계정이면 위 문장은 경고만 내고 지나간다. 비밀번호와 속성은 여기서 맞춘다.
SET @stmt = COALESCE(@reader_password_guard, CONCAT(
  'ALTER USER ''otel_job_reader''@''%'' IDENTIFIED BY ', QUOTE(@reader_password),
  ' REQUIRE SSL WITH MAX_USER_CONNECTIONS 5 PASSWORD EXPIRE NEVER ACCOUNT UNLOCK'));
PREPARE stmt FROM @stmt;
EXECUTE stmt;
DEALLOCATE PREPARE stmt;

SET @reader_password = NULL, @reader_password_guard = NULL, @stmt = NULL;

-- ---------- 3. 권한 ----------
-- 스키마 단위(emr_observability.*)로 주지 않는다. 나중에 같은 스키마에 생기는
-- 객체가 자동으로 열리면 안 된다.
REVOKE ALL PRIVILEGES, GRANT OPTION FROM 'otel_job_reader'@'%';
GRANT SELECT ON emr_observability.validation_job_state  TO 'otel_job_reader'@'%';
GRANT SELECT ON emr_observability.certificate_job_state TO 'otel_job_reader'@'%';
GRANT SELECT ON emr_observability.integrity_checks      TO 'otel_job_reader'@'%';

-- USAGE 한 줄과 SELECT 세 줄이어야 한다.
SHOW GRANTS FOR 'otel_job_reader'@'%';
