# 원문을 내보내지 않는 장애 진단 로그

GitOps #40은 앱 로그 body/message/stack_trace를 전부 제거했다. 덕분에 원문을 내보내지는
않지만 메시지 안에만 있던 SQL 오류 번호·작업 ID·스택도 사라졌다. 이 변경은 원문을 다시
열지 않고 앱이 `diagnostic` 객체를 만들어 내보내도록 한다. GitOps의 동일 버전 계약을
보존하는 Collector 설정과 함께 사용한다.

## Datadog에서 확인할 수 있는 정보

| 상황 | 안전한 필드 | 제외하는 내용 |
|---|---|---|
| DB 제약 위반 | `code=DB_CONSTRAINT`, `sql_state`, `sql_error_code`, `dependency=rds`, `stage=save` | SQL 문·파라미터·중복 값·환자 ID |
| Java/Python 예외 | `error_type`, `stack`, `code_file`, `code_function`, `code_line` | 예외 메시지·지역 변수·소스 코드 줄·절대 파일 경로 |
| MQ 재연결 | `code=MQ_CONNECTION_RETRY`, 타입·프레임, `retry_delay_ms=5000` | 호스트 주소·접속 문자열·계정·비밀번호 |
| 진단서/검증 작업 | UUID `job_id`, `stage`, `attempt`, `retry_count`, `elapsed_ms`, 완료/실패 코드 | 환자/진료 ID·작업 본문·임상 결과 |
| AI 호출 실패 | 인증 실패/제한/타임아웃/연결 실패 코드, `http_status`, `attempt`, 공개된 타입만 허용하는 `provider_code` | 제공자 응답 본문 `failureDetail`, 프롬프트 |
| Java 기동 실패 | 타입·프레임, `stage=startup`, 허용 목록의 누락 `config_key` | 설정 값·환경 변수 덤프 |

`schema=emr.diagnostic.v1`이 계약 버전이다. Java는 `SafeDiagnostic` 인자 또는 실제
Throwable의 타입/프레임에서, Python은 `JsonLogFormatter`와 `diagnostic()`에서 이 객체를
만든다. 메시지가 JSON이라고 그 안의 `diagnostic` 객체를 신뢰하지 않는다. `job_id`는
UUID만, 오류 코드·dependency·stage는 등록된 값만 허용한다. cause는 최대 8개, 각
스택은 16개 프레임, 최종 문자열은 8,192자로 제한한다. 스택의 예외 메시지는 읽어 내보내지
않고 Python 소스 줄도 읽지 않는다. Java WARN/ERROR 및 명시적 진단 로그는 로깅 지점도 기록한다.

업무 응답, 저장 데이터, MQ 발행→결과→ack 순서·재시도 정책은 바꾸지 않는다.
`retry_count=0`은 현재 워커가 처리 실패를 재시도하지 않고 FAILED 결과를 발행한 뒤 ack하는
동작을 뜻한다. Worker의 `JOB_COMPLETED/stage=run`은 처리 함수의 완료이고, 결과 발행·DB 저장 완료를
보장하지 않는다. Java 결과 소비자의 `JOB_COMPLETED/stage=save`와 구분해서 조회한다.
재연결 로그의 5초 지연과 작업 처리 재시도는 다른 의미다. `attempt`는 기존
`x-delivery-count`/redelivered 판정값이며 RabbitMQ가 총 이력을 주지 않으면 정확한 누적 횟수가 아니다.

## 적용과 조회

1. GitOps의 safe diagnostic 보존 필터를 먼저 반영한다. 구형 이미지 로그에는 계약 객체가
   없으므로 지금처럼 원문은 차단된다.
2. 이 EMR 변경을 병합해 이미지를 게시하고 생성된 GitOps 이미지 갱신 PR을 검토·병합한다.
   기존 이미지 태그에 코드를 덮어쓰지 않는다. 앱 6개 Deployment 롤아웃 후 새 로그를 확인한다.
3. Datadog Logs에서 `env:prod @diagnostic.code:DB_CONSTRAINT` 또는
   `@diagnostic.job_id:<UUID>`로 찾는다. `service`, 버전, Pod, 시간과 함께 조사한다.
4. Collector는 `diagnostic.error_type/stack`을 Datadog `error.kind/error.stack`으로 옮기고
   `error.message`에는 원문 대신 고정 오류 코드를 넣는다. 기존 Trace ID·Span ID가 있으면
   같은 요청의 Trace에서 로그로 이동한다. Trace가 없는 기동·백그라운드 로그에 ID를 만들지는 않는다.

이 변경은 원문 자동 익명화 기능이 아니다. 원문 없이 이유를 알 수 없는 새 오류는 고정 오류 코드와
검증된 필드를 추가해야 한다. `frontend`, `flask-radiology`, `ArangoDB`는 이 계약을 만들지 않으므로
그 원문 로그는 계속 차단한다. Java agent의 원문 exception.message/stacktrace와 HTTP URL을
지우는 Gateway 보호도 유지한다. 모든 내부 상태를 복원하거나 모든 요청에 Trace를 만드는 변경은 아니다.

## 검증

- Java 실제 Spring Boot logstash encoder: 중복 JSON 키 없음, SQL/cause/파일/줄 번호 보존,
  민감 메시지 제거, UUID와 설정 키 제한.
- Python 실제 formatter: 소스 줄 문자열·예외 메시지·이전 핸들러의 캐시된 예외 제거,
  외부 JSON의 진단 필드 위조 거부, UUID/숫자/enum 제한, 기존 Trace 연결 유지.
- 기존 서비스 테스트로 HTTP 응답·MQ 순서·기존 감사 로깅 계약 회귀 검사.
- GitOps 실제 Collector 0.160.0 변환 테스트: 원문 제거와 진단 정보 보존을 함께 검사.

로컬/CI 검증은 AWS나 Datadog으로 데이터를 보내지 않는다. 배포 뒤 합성 테스트 환자로
실제 수신, 로그 보존/인덱싱, Trace 연결을 확인해야 한다.
