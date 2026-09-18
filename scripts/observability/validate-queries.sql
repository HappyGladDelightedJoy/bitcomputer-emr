-- OTel Collector sql_query 수신기가 60초마다 던지는 쿼리 원문이다.
--
-- **gitops envs/prod/observability/cluster-values.yaml 의 queries[].sql 과 글자
-- 그대로 같아야 한다.** 한쪽만 고치면 대시보드는 계속 그려지는데 값이 틀린다.
-- 옮길 때는 주석 줄과 끝의 세미콜론만 뺀다.
--
-- 수집 계정으로 돌려 권한과 TLS 까지 함께 확인한다(README 참고).
--
-- **쿼리마다 행 수가 고정이다(8, 4, 4, 정합성 7).** 해당 상태의 job 이 없어도 0 을 담은
-- 행이 나온다. 행이 빠지면 Datadog 에서 시계열이 끊겨 "0" 과 "수집 실패" 가
-- 구별되지 않는다. 어느 컬럼에도 NULL 이 없다 - 수신기는 NULL 을 만나면 경고를
-- 남기고 값 컬럼이면 그 데이터 포인트를 버린다.
--
-- 상태 문자열을 조인 키로 쓰지 않는다. 드라이버의 접속 collation 과 컬럼 collation
-- 이 어긋나면 쿼리째 실패할 수 있어서, 비교는 컬럼 대 리터럴로만 한다.

-- ---------- 1. emr.async_job.count ----------
-- job 종류 x 상태별 행 수. 테이블을 한 번씩만 훑고 상태 목록과 곱해 8행을 만든다.
SELECT j.job_type, s.job_status,
       CASE s.job_status
         WHEN 'pending' THEN j.pending
         WHEN 'running' THEN j.running
         WHEN 'done'    THEN j.done
         WHEN 'failed'  THEN j.failed
         ELSE 0
       END AS job_count
FROM (
  SELECT 'validation' AS job_type,
         COUNT(CASE WHEN status = 'PENDING' THEN 1 END) AS pending,
         COUNT(CASE WHEN status = 'RUNNING' THEN 1 END) AS running,
         COUNT(CASE WHEN status = 'DONE'    THEN 1 END) AS done,
         COUNT(CASE WHEN status = 'FAILED'  THEN 1 END) AS failed
  FROM emr_observability.validation_job_state
  UNION ALL
  SELECT 'certificate',
         COUNT(CASE WHEN status = 'PENDING' THEN 1 END),
         COUNT(CASE WHEN status = 'RUNNING' THEN 1 END),
         COUNT(CASE WHEN status = 'DONE'    THEN 1 END),
         COUNT(CASE WHEN status = 'FAILED'  THEN 1 END)
  FROM emr_observability.certificate_job_state
) AS j
CROSS JOIN (
  SELECT 'pending' AS job_status
  UNION ALL SELECT 'running'
  UNION ALL SELECT 'done'
  UNION ALL SELECT 'failed'
) AS s
ORDER BY j.job_type, s.job_status;

-- ---------- 2. emr.async_job.oldest_age ----------
-- 가장 오래 머문 job 의 나이(초). pending 은 생성부터, running 은 시작부터 잰다.
-- 해당 job 이 없으면 0 이다.
--
-- **음수를 0 으로 자르지 않는다.** -32400 부근이 나오면 "시각은 Asia/Seoul 벽시계"
-- 라는 전제가 깨진 것이다 - 잘라 버리면 그 신호가 사라진다.
SELECT 'validation' AS job_type, 'pending' AS job_status,
       COALESCE(TIMESTAMPDIFF(SECOND, MIN(created_at_utc), UTC_TIMESTAMP()), 0) AS oldest_age_seconds
FROM emr_observability.validation_job_state
WHERE status = 'PENDING'
UNION ALL
SELECT 'validation', 'running',
       COALESCE(TIMESTAMPDIFF(SECOND, MIN(COALESCE(started_at_utc, created_at_utc)), UTC_TIMESTAMP()), 0)
FROM emr_observability.validation_job_state
WHERE status = 'RUNNING'
UNION ALL
SELECT 'certificate', 'pending',
       COALESCE(TIMESTAMPDIFF(SECOND, MIN(created_at_utc), UTC_TIMESTAMP()), 0)
FROM emr_observability.certificate_job_state
WHERE status = 'PENDING'
UNION ALL
SELECT 'certificate', 'running',
       COALESCE(TIMESTAMPDIFF(SECOND, MIN(COALESCE(started_at_utc, created_at_utc)), UTC_TIMESTAMP()), 0)
FROM emr_observability.certificate_job_state
WHERE status = 'RUNNING'
ORDER BY job_type, job_status;

-- ---------- 3. emr.async_job.finished_5m ----------
-- 최근 5분 동안 끝난 job 수. 누적 카운터가 아니라 5분 창의 게이지다 - 60초마다
-- 재므로 한 건이 약 다섯 번 잡힌다.
SELECT 'validation' AS job_type, 'done' AS job_status, COUNT(*) AS finished_count
FROM emr_observability.validation_job_state
WHERE status = 'DONE' AND completed_at_utc >= UTC_TIMESTAMP() - INTERVAL 5 MINUTE
UNION ALL
SELECT 'validation', 'failed', COUNT(*)
FROM emr_observability.validation_job_state
WHERE status = 'FAILED' AND completed_at_utc >= UTC_TIMESTAMP() - INTERVAL 5 MINUTE
UNION ALL
SELECT 'certificate', 'done', COUNT(*)
FROM emr_observability.certificate_job_state
WHERE status = 'DONE' AND completed_at_utc >= UTC_TIMESTAMP() - INTERVAL 5 MINUTE
UNION ALL
SELECT 'certificate', 'failed', COUNT(*)
FROM emr_observability.certificate_job_state
WHERE status = 'FAILED' AND completed_at_utc >= UTC_TIMESTAMP() - INTERVAL 5 MINUTE
ORDER BY job_type, job_status;

-- ---------- 4. emr.integrity.violations ----------
-- 5분마다(수신기 sql_query/integrity). 검사 이름별 위반 건수 7행.
SELECT check_name, violation_count
FROM emr_observability.integrity_checks
ORDER BY check_name;
