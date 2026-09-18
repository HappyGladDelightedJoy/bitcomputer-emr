# 비동기 job 상태 수집 (OTel Collector sql_query)

클러스터 수집기(gitops `platform-otel-cluster`)가 60초마다 RDS 를 읽어 처방 검증
job(`validation_job`)과 진단서 job(`certificate_job`)의 상태를 메트릭으로 보낸다.
이 디렉터리는 그 수집이 쓰는 **DB 쪽 준비물과 쿼리 원문**이다.

| 파일 | 누가 쓰나 | 언제 |
|---|---|---|
| `create-reader.sql` | 운영자(RDS 마스터 사용자) | 처음 한 번, 그리고 뷰를 바꿀 때(비밀번호 교체는 3절) |
| `validate-queries.sql` | gitops 수집기 설정의 원본, 운영자 검증 | 쿼리를 바꿀 때마다 |

## 1. 계약

한쪽만 바꾸면 수집이 조용히 멈추거나 값이 틀린다.

| 항목 | 값 | 맞춰야 하는 곳 |
|---|---|---|
| 스키마 | `emr_observability` (뷰 셋만 있다) | gitops `envs/prod/observability/cluster-values.yaml` 의 `database` |
| 뷰 | `validation_job_state`, `certificate_job_state` — 컬럼 `status` `created_at_utc` `started_at_utc` `completed_at_utc`, `integrity_checks` — 컬럼 `check_name` `violation_count` | 같은 파일의 `queries[].sql` |
| 계정 | `otel_job_reader`@`%`, `REQUIRE SSL`, 동시 접속 5 | 같은 파일의 `additional_params.tls: "true"` |
| 시크릿 | `emr-platform/prod/observability-db` = `{"username":"otel_job_reader","password":"<64자 16진수>"}` | infra `modules/60-observability/40-secrets.tf`(빈 컨테이너), gitops ExternalSecret `otel-db-reader` |
| 앱 시간대 | 엔티티가 `LocalDateTime.now(Asia/Seoul)`, 파드 `TZ=UTC`, JDBC `serverTimezone=UTC` | 뷰가 9시간을 뺀다. 셋 중 하나가 바뀌면 뷰도 바뀐다 |

메트릭 셋. 모두 gauge·int 이고 속성은 `job_type`(`validation`·`certificate`)과
`job_status` 다. 해당 job 이 없어도 0 을 담은 행이 나온다.

| 메트릭 | 값 컬럼 | 단위 | `job_status` | 행 |
|---|---|---|---|---|
| `emr.async_job.count` | `job_count` | `{job}` | pending · running · done · failed | 8 |
| `emr.async_job.oldest_age` | `oldest_age_seconds` | `s` | pending · running | 4 |
| `emr.async_job.finished_5m` | `finished_count` | `{job}` | done · failed | 4 |
| `emr.integrity.violations` | `violation_count` | `{row}` | 속성 `check`(7개) | 7 |

## 2. prod 에 적용

### 2.1 비밀번호를 만들어 시크릿에 넣는다

```bash
python -c "import secrets; print(secrets.token_hex(32))"
```

콘솔에서 `emr-platform/prod/observability-db` 의 값을 위 JSON 으로 저장한다.

**16진수만 쓴다.** 이 값은 MySQL DSN, 수집기 YAML 의 `${env:...}` 치환,
셸 `printf` 를 차례로 지난다. 특수문자가 하나라도 있으면 어느 단계에서 깨지는지
찾기 어렵다.

### 2.2 RDS 로 가는 터널을 연다

```bash
aws ssm start-session --region ap-northeast-2 --target <bastion-instance-id> \
  --document-name AWS-StartPortForwardingSessionToRemoteHost \
  --parameters host=<rds_address>,portNumber=3306,localPortNumber=13306
```

**Bastion 셸에서 mysql 을 열지 않는다.** 셸 세션 로깅이 켜져 있으면 친 글자가
CloudWatch Logs 에 남는다. 포트 포워딩은 스트림 내용을 기록하지 않는다.

RDS CA 는 로컬에서 받는다.

```bash
curl -fsSLo global-bundle.pem https://truststore.pki.rds.amazonaws.com/global/global-bundle.pem
```

### 2.3 계정과 뷰를 만든다

다른 터미널에서, 이 레포 루트에서 실행한다. `RDS_SECRET_ARN` 은 infra 의
`terraform -chdir=environments/prod output -raw rds_master_user_secret_arn` 값이다.

```bash
secret() {
  aws secretsmanager get-secret-value --region ap-northeast-2 --secret-id "$1" \
    --query SecretString --output text \
    | python -c "import json,sys; print(json.load(sys.stdin)['$2'])"
}

{ printf "SET @reader_password = '%s';\n" "$(secret emr-platform/prod/observability-db password)"
  cat scripts/observability/create-reader.sql; } \
| MYSQL_PWD="$(secret "$RDS_SECRET_ARN" password)" mysql -h 127.0.0.1 -P 13306 -u emr_admin \
    --ssl-mode=VERIFY_CA --ssl-ca=global-bundle.pem --default-character-set=utf8mb4 bitcomputer
```

마지막에 `GRANT USAGE` 한 줄과 `GRANT SELECT` 세 줄이 찍혀야 한다.

`VERIFY_IDENTITY` 가 아니라 `VERIFY_CA` 인 이유: 터널이라 접속 호스트가
127.0.0.1 이어서 인증서 이름과 맞지 않는다. 수집기는 RDS 주소로 바로 붙으므로
이름까지 검증한다.

### 2.4 수집 계정으로 확인한다

```bash
MYSQL_PWD="$(secret emr-platform/prod/observability-db password)" \
  mysql -h 127.0.0.1 -P 13306 -u otel_job_reader \
    --ssl-mode=VERIFY_CA --ssl-ca=global-bundle.pem -N -B emr_observability \
  < scripts/observability/validate-queries.sql
```

- 첫 세 쿼리 16행(8 + 4 + 4), 정합성 쿼리 7행. 정합성 값이 0 이 아니면 곧바로 고치지 말고 건수를 기록해 기준선으로 삼는다.
- `oldest_age_seconds` 가 -32400 부근이면 시간대 전제가 깨졌다. 뷰를 먼저 고친다.
- 검증 job 을 하나 만든 직후 아래 값이 0 이상 수십 초여야 한다.

  ```sql
  SELECT TIMESTAMPDIFF(SECOND, MAX(created_at_utc), UTC_TIMESTAMP()) FROM validation_job_state;
  ```

- 거부도 확인한다. 둘 다 실패해야 맞다.
  - `--ssl-mode=DISABLED` 로 접속 → `ERROR 1045`
  - `SELECT patient_id FROM bitcomputer.validation_job LIMIT 1` → `ERROR 1142`

**`validation` 의 `pending` 나이가 처음부터 크면** 예전에 발행이 실패해 남은 행이다.
진단서 job 은 Spring 스위퍼가 10분 뒤 FAILED 로 정리하지만 검증 job 에는 스위퍼가
없다. 경보를 걸기 전에 그 행을 어떻게 할지 먼저 정한다.

## 3. 비밀번호를 바꿀 때

**곧바로 재시작하지 않는다.** 값이 파드까지 가는 길이 두 번 늦는다.

- gitops ExternalSecret `otel-db-reader` 는 `refreshInterval: 1h` 라, Secrets Manager 를
  바꿔도 쿠버네티스 Secret 은 다음 주기까지 옛 값이다.
- 수집기는 그 Secret 을 환경변수로 받아 파드가 뜰 때 한 번만 읽는다.

Secret 이 갱신되기 전에 재시작하면 새 파드가 옛 비밀번호로 뜨고, 그 뒤 Secret 이 바뀌어도
다음 재시작까지 수집이 계속 빈다. 그래서 강제 동기화 → 확인 → 재시작 → 수집 확인 순서로
가고, 그동안 수집이 끊기지 않게 MySQL 이중 비밀번호로 옛 값을 살려 둔다.

**`create-reader.sql` 을 다시 돌리지 않는다.** 그 파일의 `ALTER USER` 는 옛 비밀번호를
그 자리에서 무효로 만들어, 떠 있는 수집기가 재시작 전에 끊긴다.

### 3.1 새 비밀번호를 걸고 옛 비밀번호를 남긴다

바꾸기 전에 Secrets Manager 값의 지문을 적어 둔다. 바꾼 뒤 지문이 달라져야 한다 - 같으면 다른
시크릿이나 속성을 고친 것이다.

```bash
printf '%s' "$(secret emr-platform/prod/observability-db password)" | sha256sum
```

2.1 대로 새 값을 `emr-platform/prod/observability-db` 에 넣는다. 2.2 로 터널을 열고,
2.3 과 같은 터미널(`secret`·`RDS_SECRET_ARN`)에서 실행한다.

```bash
{ printf "SET @reader_password = '%s';\n" "$(secret emr-platform/prod/observability-db password)"
  cat <<'SQL'
-- 비었거나 32자보다 짧으면 준비된 문장이 문법 오류로 끝난다.
SET @stmt = IF(CHAR_LENGTH(@reader_password) >= 32,
  CONCAT('ALTER USER ''otel_job_reader''@''%'' IDENTIFIED BY ', QUOTE(@reader_password),
    ' RETAIN CURRENT PASSWORD'),
  'reader_password_is_not_set_or_shorter_than_32_chars');
PREPARE stmt FROM @stmt;
EXECUTE stmt;
DEALLOCATE PREPARE stmt;
SET @reader_password = NULL, @stmt = NULL;
SQL
} | MYSQL_PWD="$(secret "$RDS_SECRET_ARN" password)" mysql -h 127.0.0.1 -P 13306 -u emr_admin \
    --ssl-mode=VERIFY_CA --ssl-ca=global-bundle.pem bitcomputer
```

2.4 를 돌려 새 비밀번호로 16행(정합성 쿼리까지 23행)이 나오는지 본다.

### 3.2 ExternalSecret 을 강제로 동기화한다

3.1 과 같은 터미널(`secret`)에서 실행한다. 값은 화면에 찍지 않고 지문만 비교한다.

```bash
kubectl -n observability annotate externalsecret otel-db-reader force-sync=$(date +%s) --overwrite
kubectl -n observability get externalsecret otel-db-reader \
  -o jsonpath='{.status.refreshTime}{"  "}{.status.conditions[?(@.type=="Ready")].status}{"\n"}'
# 쿠버네티스 Secret 의 값과 Secrets Manager 의 값
kubectl -n observability get secret otel-db-reader -o jsonpath='{.data.OTEL_DB_PASSWORD}' | base64 -d | sha256sum
printf '%s' "$(secret emr-platform/prod/observability-db password)" | sha256sum
```

- `refreshTime` 이 annotate 한 시각 뒤이고 `Ready` 가 `True` 여야 한다. 아니면 몇 초 뒤
  다시 본다.
- 두 지문이 같아야 한다. **다르면 재시작하지 않는다** - 새 파드도 옛 값을 받는다. 몇 초 뒤
  다시 보고, 그래도 다르면 ExternalSecret 의 `Ready` 조건 메시지부터 본다.
- "Secret 이 바뀌었나" 로 판정하지 않는다. 3.1 을 하는 사이 ESO 주기 갱신이 먼저 돌았으면
  바뀐 것이 안 보여도 Secret 은 이미 새 값이다.

### 3.3 수집기를 재시작하고 수집을 확인한다

```bash
kubectl -n observability rollout restart deploy/otel-cluster
kubectl -n observability rollout status deploy/otel-cluster --timeout=5m
# 수집 주기(60초)를 두어 번 넘긴 뒤
kubectl -n observability logs deploy/otel-cluster --since=3m | grep sql_query
```

- 로그에 `sql_query` 오류(`Error 1045` 등)가 없어야 한다.
- Datadog 에서 `emr.async_job.count` 가 재시작 뒤 시각에도 들어와야 한다.

실패하면 3.4 로 가지 않는다. 옛 비밀번호가 아직 통하므로, 원인을 보는 동안에는 Secrets
Manager 를 이전 값으로 되돌리고 3.2 → 3.3 을 다시 밟으면 수집이 돌아온다.

### 3.4 옛 비밀번호를 버린다

터널이 닫혔으면 2.2 로 다시 연다.

```bash
MYSQL_PWD="$(secret "$RDS_SECRET_ARN" password)" mysql -h 127.0.0.1 -P 13306 -u emr_admin \
  --ssl-mode=VERIFY_CA --ssl-ca=global-bundle.pem \
  -e "ALTER USER 'otel_job_reader'@'%' DISCARD OLD PASSWORD"
```

이 단계를 빼먹으면 옛 비밀번호가 계속 통한다. 값이 새서 바꾸는 경우라면 미루지 않는다.

## 4. 쿼리나 엔티티를 바꿀 때

- **`validate-queries.sql` 과 gitops `cluster-values.yaml` 의 `queries[].sql` 은 글자
  그대로 같아야 한다.** 옮길 때 주석 줄과 끝의 세미콜론만 뺀다.
- job 상태 enum 에 값이 늘면 세 쿼리의 상태 목록을 함께 늘린다. 안 늘리면 그
  상태의 job 은 어디에도 세지지 않는다.
- 엔티티의 컬럼 이름이 바뀌면 `create-reader.sql` 의 뷰를 고치고 prod 에 다시 돌린다.
  CI `compose e2e` 가 이 파일들을 실제 Spring 이 만든 테이블에 돌려 어긋남을 잡는다.
- job 테이블에는 status·시각 인덱스가 없어 매 수집이 전체를 훑는다. 행이 수십만을
  넘으면 인덱스를 엔티티 쪽에서 먼저 검토한다.

## 5. 로컬에서 확인

compose 스택이 한 번 떠서 Spring 이 테이블을 만든 뒤, `infra` 에서:

```bash
PW=$(python -c "import secrets; print(secrets.token_hex(32))")
{ printf "SET @reader_password = '%s';\n" "$PW"; cat ../scripts/observability/create-reader.sql; } \
  | docker compose --env-file .env exec -T mysql \
      sh -c 'MYSQL_PWD="$MYSQL_ROOT_PASSWORD" mysql -uroot --default-character-set=utf8mb4 bitcomputer'
docker compose --env-file .env exec -T -e MYSQL_PWD="$PW" mysql \
  mysql -h 127.0.0.1 -u otel_job_reader --ssl-mode=REQUIRED -N -B emr_observability \
  < ../scripts/observability/validate-queries.sql
```

mysql:8.4 이미지는 자체 서명 인증서를 만들어 두므로 로컬에서도 `REQUIRE SSL` 이 그대로 통한다.

## 6. 되돌리기

```sql
DROP USER IF EXISTS 'otel_job_reader'@'%';
DROP DATABASE IF EXISTS emr_observability;
```

`emr_observability` 에는 뷰 셋뿐이다(job 상태 둘, 정합성 대조 하나). `bitcomputer` 에는 아무것도 만들지 않았다.
