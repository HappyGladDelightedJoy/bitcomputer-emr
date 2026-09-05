# 진단서 생성 비동기화 — RabbitMQ job + 폴링

기준 2026-09-04. 브랜치 `feat/certificate-async-job`.

## 0. 왜

진단서 생성(`POST /api/agent/document/generate`)은 Spring 이 certificate-api 를 동기 HTTP 로
기다린다. LLM 45초 x 3회 + 재시도 + NLI 30초 = 최대 약 210초. 로컬 compose 에서는 브라우저
타임아웃 200초로 버텼지만, prod 는 브라우저와 Spring 사이에 CloudFront(origin 응답 타임아웃
기본 30초, 최대 60초)와 ALB(idle 기본 60초)가 선다. **긴 요청이 프록시에서 끊긴다.**

처방 검증은 이미 같은 문제를 job + RabbitMQ + 폴링으로 풀어 놓았다(`validation_job`,
`validation.prescription.*` 큐, `GET /api/validation-jobs/{jobId}`). 진단서도 같은 모양으로 간다.

## 1. 흐름

```
브라우저  POST /api/agent/document/generate         → 202 {jobId, historyId, status: PENDING}
Spring    certificate_job 행 저장 → certificate.document.request 발행
cert-api  워커가 소비 → RUNNING 발행 → LLM 생성(+NLI) → DONE{result} 또는 FAILED{error} 발행 → ack
Spring    certificate.document.result 소비 → 행 갱신
브라우저  GET /api/certificate-jobs/{jobId}  2초 간격, 최대 90회 → DONE 이면 result 사용
브라우저  POST /api/agent/document/save (certificateJobId 포함)
```

큐는 durable, exchange 없음(default, routing_key = 큐 이름). 검증 job 과 동일.

## 2. Spring (`apps/api`)

### 2.1 엔티티 `certificate_job`

| 컬럼 | 타입 | 비고 |
|---|---|---|
| `id` | PK | |
| `job_id` | varchar(64) unique | UUID |
| `history_id` | int **nullable** | `generate-test` 는 null |
| `requested_by` | varchar(64) | username. 폴링 소유권 검사 |
| `certificate_type` | varchar(16) | GENERAL / MILITARY |
| `diagnosis_kind` | varchar(64) | |
| `purpose` | varchar(255) | |
| `status` | varchar(32), enum STRING | `CertificateJobStatus` PENDING / RUNNING / DONE / FAILED |
| `request_payload_json` | TEXT | 큐에 실은 페이로드 그대로 |
| `medical_certificate` | TEXT | DONE 결과 본문 |
| `llm_status` | varchar(20) | real / stub / fallback. `resolveCertificateLlmStatus` 로 fail-closed |
| `verification_json` | TEXT | DONE 결과 verification |
| `last_error` | TEXT | FAILED 사유 |
| `created_at` `started_at` `completed_at` `updated_at` | datetime | Asia/Seoul, `@PrePersist`/`@PreUpdate` (ValidationJob 과 동일) |

`ddl-auto=update` 라 테이블은 기동 시 생긴다. 별도 마이그레이션 없음.

### 2.2 시작

- `POST /api/agent/document/generate` (`@Audited CERTIFICATE_GENERATE`), `POST /generate-test`
- 기존 검증·페이로드 조립(`AgentDocumentServiceImpl.generateCertificate` 의 앞부분)은 그대로.
  `CertificateAgentRequest` 를 만드는 지점까지 실행하고, **HTTP 호출 대신** 행 저장 + 발행.
- 응답 **202** `CertificateJobStartResponseDTO {jobId, historyId (nullable), status}`.
- 400 `IllegalArgumentException`, 404 `EntityNotFoundException`, 503 `aiFeatures` 꺼짐 — AgentController 와 동일.
- **JWT 재발급 제거.** 프론트는 generate 응답의 토큰을 읽지 않는다(`MedicalCertificate.tsx` 는
  `medicalCertificate` 만 씀, 인증은 쿠키). `GenerateCertificateResponseDTO` 는 `/save` 응답에만 남는다.

### 2.3 발행 페이로드 (`certificate.document.request`)

```json
{
  "jobId": "uuid",
  "historyId": 123,
  "request": { ...CertificateAgentRequest 를 snake_case 로 직렬화한 것 그대로... }
}
```

`request` 는 certificate-api 의 `CertificateGenerateRequest` 와 1:1. 워커는 이 객체를 기존
`generate_certificate()` 에 넘긴다 — 프롬프트·검증 코드 재사용.

### 2.4 결과 소비 (`certificate.document.result`)

`CertificateJobResultConsumer` — `ValidationJobResultConsumer` 복제.

```json
{"jobId": "...", "status": "RUNNING"}
{"jobId": "...", "status": "DONE", "result": {"medicalCertificate": "...", "llmStatus": "real|stub", "verification": {...}}}
{"jobId": "...", "status": "FAILED", "error": "..."}
```

- RUNNING → `started_at`
- DONE → 본문·`llm_status`(fail-closed 변환)·verification·`completed_at`. 본문이 비면 기존
  `buildDefaultCertificateTemplate` 로 대체하고 `llm_status = fallback` (동기 시절과 같은 규칙).
- FAILED → `last_error`, `completed_at`
- 모르는 jobId 는 경고 로그 후 무시.
- 이미 DONE/FAILED 인 행에 늦게 온 RUNNING 은 무시(순서 역전 방지).

### 2.5 폴링

`GET /api/certificate-jobs/{jobId}` → `CertificateJobDTO`

```json
{"jobId", "historyId", "status", "result": {"medicalCertificate", "llmStatus", "verification"} | null, "lastError", "createdAt", "startedAt", "completedAt"}
```

`requested_by != 현재 username` 이면 404 (존재 자체를 숨긴다). `@JsonInclude(NON_NULL)`.

### 2.6 저장

`POST /api/agent/document/save` 에 multipart 필드 `certificateJobId`(선택) 추가. 있으면 그 job 의
`llm_status` 를 `medical_certificate.llm_status` 에 쓴다. 없으면 `fallback`.
**`lastAgentLlmStatusByHistoryId` 메모리 맵 삭제.** (레플리카 2개·재기동에서 이미 깨져 있던 결합.)

### 2.7 고아 정리

`CertificateJobSweeper` `@Scheduled(fixedDelay = 60s)`: `status IN (PENDING, RUNNING)` 이고
`created_at < now - 10분` 인 행을 `FAILED`, `last_error = "timeout"`. `@EnableScheduling` 은 이미 켜져
있다. 프로퍼티 `certificate.job.stale-minutes` 기본 10.

### 2.8 설정

```
certificate.rabbitmq.request-queue=certificate.document.request
certificate.rabbitmq.result-queue=certificate.document.result
certificate.job.stale-minutes=10
```

`CertificateRabbitConfig`: 큐 빈 2개. RabbitTemplate·컨버터·리스너 팩토리는 `ValidationRabbitConfig`
것을 공유(중복 빈 금지). `features.ai.enabled` 게이트 동일.

## 3. certificate-api (`services/prescription`)

- `requirements.txt` 에 `pika`(validation-agent 와 같은 버전).
- 새 모듈 `certificate_worker.py` = `services/validation-agent/app/rabbit_worker.py` 구조 복제:
  - `start_certificate_worker_in_background()` 데몬 스레드. `certificate_api.py` 의 startup 훅에서
    `CERTIFICATE_RABBITMQ_ENABLED` (기본 **false**) 가 true 일 때만 시작. prescription-api 는 같은
    이미지지만 이 env 가 없으니 워커를 띄우지 않는다.
  - 접속: `RABBITMQ_HOST/PORT/USERNAME/PASSWORD/SSL_ENABLED`, heartbeat 60, blocked_connection_timeout 30.
  - 큐: `CERTIFICATE_RABBITMQ_REQUEST_QUEUE` / `RESULT_QUEUE` (기본값 위와 동일), durable, prefetch 1.
  - 처리 순서(검증 워커 계약 그대로): RUNNING 발행 → 워커 스레드에서 `generate_certificate(req)`
    → 연결 스레드가 heartbeat 펌프 → DONE 또는 FAILED 발행 → ack. 발행·ack 는 연결 스레드에서만.
  - malformed body → FAILED 발행 + ack (재전달 루프 방지).
- 예산: `CERTIFICATE_JOB_BUDGET_SECONDS` 기본 110 (브로커 close 문턱 120 미만). `generate_certificate`
  에 `budget_seconds` 인자를 추가해 게이트웨이 timeout 을 `min(LLM_GATEWAY_TIMEOUT_SECONDS, 잔여)`,
  NLI timeout 을 `min(NLI_TIMEOUT, 잔여)` 로 잘라 준다. 잔여가 없으면 FAILED(`budget_exhausted`).
  검증 에이전트처럼 강등할 규칙 경로가 없으므로 실패로 보고한다.
- `POST /api/ai/document/generate` HTTP 엔드포인트는 남긴다(eval 스크립트·로컬 디버그).

## 4. 프론트 (`apps/web`)

- `services/agent.ts`
  - `generateDocumentCertificateByHistory` / `generateDocumentCertificate` **시그니처·반환 모양 유지**.
    내부에서 202 를 받아 `pollCertificateJob(jobId, signal)` 을 돌리고
    `{medicalCertificate, llmStatus, verification, certificateJobId}` 를 resolve.
    FAILED 면 `Error(lastError)` throw.
  - `getCertificateJob(jobId)` → `GET /api/certificate-jobs/{jobId}`, 요청 timeout 10초.
  - 폴링: 2초 x 90회. `AbortSignal` 받아 언마운트 시 중단. 상수 `CERTIFICATE_POLL_INTERVAL_MS=2000`,
    `CERTIFICATE_POLL_MAX_ATTEMPTS=90`. `DOCUMENT_API_TIMEOUT_MS` 는 삭제(테스트 수정).
- `components/MedicalCertificate.tsx`
  - `handleAiGenerate` 는 그대로 동작. 응답의 `certificateJobId` 를 state 에 두고 `handleSaveToDatabase`
    의 폼에 넣는다.
  - 언마운트 시 `AbortController.abort()`.
- `app/evaluation/page.tsx` 는 같은 서비스 함수를 쓰므로 무변경.

## 5. 인프라·설정

- compose: certificate-api 에 `CERTIFICATE_RABBITMQ_ENABLED=true` + `RABBITMQ_*` + 큐 이름, `depends_on rabbitmq`.
  prescription-api 는 그대로.
- Helm 차트(gitops): `values.yaml` 의 certificate-api 에 같은 env. `RABBITMQ_SSL_ENABLED=true`(AmazonMQ).
  차트 변경은 별도 PR(chart-v0.2.0).
- AmazonMQ: 큐는 앱이 선언한다. 인프라 변경 없음.
- `Docs/03-api-endpoints.md` §7 을 §6 형식으로 재작성. `Docs/01` 컨테이너 표에 certificate-api 의
  RabbitMQ 소비 추가.

## 6. 실패 모드

| 상황 | 결과 |
|---|---|
| LLM 게이트웨이 timeout | 워커가 FAILED(`gateway_timeout`) 발행. 프론트 오류 표시, 재시도는 새 job |
| 워커 예외 | FAILED 발행 + ack. DLQ 없음(검증과 동일, 알려진 한계) |
| certificate-api 파드 없음 | 요청이 큐에 쌓임. 10분 뒤 스위퍼가 FAILED. 파드가 뜨면 오래된 메시지도 처리하지만 행이 이미 FAILED 라 결과는 무시 |
| Spring 파드 재기동 | 행은 DB, 메시지는 큐. 영향 없음 |
| 사용자가 페이지 이탈 | 폴링 중단. job 은 끝까지 돌고 행에 결과 남음(조회 UI 없음, 범위 밖) |
| 브로커 다운 | 시작 요청 500. 프론트 오류 표시 |

## 7. 테스트

- Java
  - `AgentDocumentServiceImplCertificateTest` → 시작 시 행 저장 + `rabbitTemplate.convertAndSend` 호출,
    save 가 job 의 `llm_status` 를 쓰는지(`certificateJobId` 있음/없음).
  - `CertificateJobResultConsumerTest`: RUNNING/DONE/FAILED/빈 본문/모르는 jobId/역전 순서.
  - `CertificateJobControllerTest`: 202 응답 모양, 타인 job 404.
  - `CertificateJobSweeperTest`: 10분 경계.
- Python `services/prescription/tests/test_certificate_worker.py`(validation 워커 테스트 복제):
  발행이 ack 보다 먼저, 연결 스레드에서만 발행·ack, malformed body, 예산 기본값 < 120, 예산 소진 시 FAILED,
  `CERTIFICATE_RABBITMQ_ENABLED` 기본 false.
- Web
  - `agent.test.ts`: 202 → 폴링 → DONE 이 예전 모양으로 resolve, FAILED throw, 90회 초과 throw, abort.
  - `MedicalCertificate.test.tsx` 16개 무변경 통과 + `certificateJobId` 가 save 폼에 실리는지 1개.
- e2e `tests/e2e/test_core_flow.py`: `generate` 202 → 폴링 → DONE(`LLM_PROVIDER=stub`). CI compose up 에
  `certificate-api llm-gateway` 추가.

## 8. 범위 밖

DLQ·재시도, job 목록 조회 UI, 처방 검증 워커의 같은 한계 수정, X-ray 경로(60초 안이라 동기 유지),
`/evaluate`(죽은 경로).
