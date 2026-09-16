# AI 서비스와 에이전트 설계

BitComputer의 AI 기능은 하나의 모델에 몰려 있지 않고, 기능별 Python 서비스로 분리되어 있다. Spring Boot는 이 서비스들을 호출하거나 RabbitMQ로 작업을 위임한다.

## 1. AI 서비스 요약

| 서비스(소스 경로) | 기술 | 주요 역할 | LLM |
|---|---|---|---|
| `xray-rag`(`services/xray-rag`) | FastAPI, ArangoDB, vector search | X-ray 유사 사례 검색, 상병 후보 추론, 히트맵 생성 | 없음 |
| `radiology-legacy`(`services/radiology-legacy`) | Flask, PyTorch | 기존 X-ray 이상 탐지 | 없음 |
| `llm-gateway`(`services/llm-gateway`) | FastAPI, httpx | 단일 LLM 진입점. 상류 제공자 선택·재시도·비용 계측 | 상류 자체 (기본 OpenAI) |
| `certificate-api`(`services/prescription`) | FastAPI, LangChain | 진단서 의사소견 생성 | llm-gateway 경유 |
| `prescription-api`(`services/prescription`) | FastAPI, ArangoDB, LangChain | 그래프 조회가 순위를 정하고 모델이 사유·용법을 쓴다 | llm-gateway 경유 |
| `validation-agent`(`services/validation-agent`) | FastAPI, RabbitMQ, 고정 파이프라인 | 상병/처방/X-ray 검증 및 추천 후보 조합 | 모델 호출 없음 |

## 2. XrayGraphRAG

### 2.1 역할

XrayGraphRAG는 X-ray 이미지를 직접 질병 분류 모델로 판정하는 것이 아니라, 재구성 오차 패턴과 임베딩을 이용해 유사한 X-ray case를 찾고 그래프 근거로 상병 후보를 추론한다.

```mermaid
flowchart TD
  A[업로드 X-ray] --> B[전처리]
  B --> C[재구성 모델 / mock fallback]
  C --> D[오차맵 생성]
  D --> E[ROI 통계 / heatmap]
  D --> F[임베딩 생성]
  F --> G[ArangoDB 벡터 검색]
  G --> H[유사 case 수집]
  H --> I[그래프 traversal]
  I --> J[질병 후보 점수화]
  J --> K[설명 템플릿 생성]
  K --> L[predictedDiseases + heatmapUrl]
```

### 2.2 주요 출력

- `predictedDiseases`: 질병 후보 배열
- `score`: 유사 사례 기반 점수
- `reason`: 후보 추론 근거
- `heatmapUrl`: 재구성 오차 또는 ROI 기반 시각 자료
- `warning`: 의료 진단이 아니라 후보 추론이라는 경고

### 2.3 설계 특성

- LLM 없이 동작한다.
- ArangoDB의 벡터 인덱스와 그래프 traversal을 사용한다.
- `view=PA` 또는 `view=AP`가 적재 데이터와 맞아야 유사 case가 잘 나온다.
- `support_devices`, `no_finding` 같은 태그는 프론트 표시 단계에서 상병 후보에서 제외한다.

## 3. Flask Radiology

Flask Radiology는 기존 영상판독 엔진이다. 파일 경로 기반으로 이미지를 읽고 SQUID/Discriminator 계열 이상 탐지를 수행한다.

```mermaid
flowchart TD
  A[Spring 요청 detailImageAddress] --> B[이미지 파일 탐색]
  B --> C{파일 존재?}
  C -->|아니오| D[404]
  C -->|예| E[전처리]
  E --> F[마스크 적용 옵션]
  F --> G[SQUID / Discriminator]
  G --> H[이상 점수 계산]
  H --> I[오버레이 이미지 저장]
  I --> J[분석 결과 반환]
```

현재 기본 Docker 설정은 `RADIOLOGY_ENGINE=xray`이므로 Spring은 XrayGraphRAG를 우선 사용한다. Flask 엔진은 비교/백업 성격으로 유지된다.

## 4. Prescription API

Prescription API는 ArangoDB 그래프 질의 결과와 게이트웨이 경유 모델을 결합해 처방 후보를
만든다. **순위는 조회가 정하고 모델은 설명만 쓴다**(PR #13, 설계 §3.1). 응답 항목의
`name` 과 `prescription_code` 는 조회가 확정한 slate 에서 그대로 오고, 모델 출력에서
가져오는 것은 순위별 `reason` 과 `dosage` 뿐이다. **조회가 뒷받침하지 않는 순위를 모델
문장으로 채우지 않는다** — 그 자리를 무엇으로 처리하는지(자리표시자 행이냐, 애초에
그 순위를 내지 않느냐)는 `services/prescription/ranking.py` 를 본다.

```mermaid
flowchart TD
  A[추천 요청] --> B[방문/환자 컨텍스트 확인]
  B --> C[ArangoDB 처방 그래프 조회 top_rx]
  C --> D[상병 코드 기반 코호트 처방 빈도 조회]
  D --> E[confidence score 조회]
  E --> R[약제 코드 필터 + confidence 내림차순 정렬<br/>ranking.build_ranked_slate]
  R --> F[프롬프트 구성 - 확정된 slate 를 함께 실어 보낸다]
  F --> G[llm-gateway 호출]
  G --> H[JSON 파싱]
  H --> I[slate 로 항목 조립<br/>모델에서는 reason·dosage 만 취한다]
  I --> V[verification 대조 + 신기능 금기 관문]
  V --> O[PrescriptionRecommendResponse]
```

관련 순수 모듈: `ranking.py`(순위), `medication_codes.py`(약제 코드 판별),
`feedback_adjustment.py`(피드백 보정 산술), `renal_gate.py`(신기능 금기 관문),
`verification.py`(응답이 조회 근거를 벗어나지 않았는지 대조).

### 4.1 입력 컨텍스트

- 환자/방문 ID
- 상병 코드 목록
- 증상 또는 검증 사유
- 기존 처방 또는 후보 처방

### 4.2 피드백

추천 결과에 대해 프론트에서 `accepted`, `rejected`, `missed` 피드백을 보낼 수 있다. Spring은 MySQL에 저장하고, Prescription API는 ArangoDB 피드백 그래프에 반영한다.

### 4.3 호출 주체 (2026-08-30 결정)

`POST /api/agent/prescription/recommend` 를 호출하는 주체는 **validation-agent 하나뿐이다**
(`services/validation-agent/app/tools.py` 의 `prescription_finder`).

Spring 에도 같은 엔드포인트를 부르는 동기 경로(`AgentServiceImpl.callAgentAndMap` →
`PrescriptionAgentClient.recommend`)가 있었으나, 웹이 실제로 쓰는 경로가
`recommendPrescription` → RabbitMQ validation job → `ValidationAgentResponse` 로 옮겨 간 뒤로
호출자가 하나도 남지 않은 죽은 코드였다. 되살리는 대신 **삭제**했다.

- 근거: 동기 경로를 되살리면 검증 루프를 거치지 않는 두 번째 추천 경로가 생겨
  "AI 추천은 검증 루프를 반드시 거친다"는 현재 설계와 충돌한다. Python → Python 직통
  호출이 한 홉 더 짧기도 하다.
- 같이 삭제된 것: `PrescriptionAgentRequest`, `PrescriptionAgentResponse`,
  `PrescriptionRecommendResponseDTO`, `RecommendedPrescriptionItemDTO`,
  `AgentServiceImpl` 의 프롬프트 조립 헬퍼(`buildAgentRequest`, `buildTopRx`,
  `buildHistoryText`, `applyExampleContextIfRequested`, `findDiagnoseMaster` 등),
  `ai.prescription-agent.path` / `.fetch-top-rx-from-arango` / `.arango-top-rx-limit` /
  `.fetch-cohort-rx-from-arango` / `.arango-cohort-rx-limit` / `.example-context-path` 설정.
- 같이 삭제된 테스트: `PrescriptionAgentResponseTest`(대상 DTO 가 사라졌다),
  `PythonProvenanceFieldsSurviveJavaDtoTest` 의 `prescription_api.py` 경계 한 쌍.
  그 경계의 출처·검증 신호는 이제 `ValidationAgentResponse` 의
  `prescriptionLlmStatus` / `prescriptionVerification` 로 건너오므로 같은 목록의 첫 경계가 덮는다.
- 남긴 것: `PrescriptionAgentClient.saveFeedbackToGraph` 와 `ai.prescription-agent.base-url` /
  `.feedback-path` — 피드백 적재는 여전히 Spring 이 담당한다.
- 부수 효과: `PrescriptionRecommendRequestDTO` 의 `use_example_context` / `arango_patient_id` 는
  이제 읽는 코드가 없다. 필드는 요청 호환성을 위해 남겼지만 **무시된다**.

### 4.4 그래프 조회 결과 노출 (F-M6)

`used_arango_top_rx` / `arango_top_rx_count` / `used_cohort_rx` / `cohort_rx_count` 는
예전에는 Spring 로그 한 줄로만 남고 사라졌다. 그래프가 빈손이면 추천은 모델의 일반지식에만
기대게 되는데, 화면에서는 그 차이가 보이지 않았다. E78(고지혈증)은 PR #9 의 약제 코드 필터
이후 실제로 약제 후보가 0건이라 가정이 아니라 실재하는 상태다.

```
prescription_api /recommend   used_arango_top_rx, arango_top_rx_count, ...
  → prescription_finder       graphLookup {status, usedArangoTopRx, arangoTopRxCount,
                                           usedCohortRx, cohortRxCount, foundNothing, evidence[]}
  → run_validation_agent      validation.graphLookup + checks[] 의 GRAPH_LOOKUP 한 줄
  → RabbitMQ result           ValidationJob.result (Map 그대로 통과, Java DTO 변경 없음)
  → Diagnosis.tsx             검증 모달의 그래프 배지 + 근거 문장
```

**세 상태를 구분한다** (설계 문서 §3.2, GC-3 fail-closed). "확인함·0건", "확인 못 함",
"근거 있음"은 셋 다 다르다.

| 상태 | `graphLookup` | `checks` | 화면 |
|---|---|---|---|
| 근거 있음 | `status=LOADED`, `foundNothing=false` | 없음 | 표시 없음 |
| 확인함·0건 | `status=LOADED`, `foundNothing=true` | `GRAPH_LOOKUP` / `NO_DATA` | "그래프 근거 0건" |
| 조회 실패 | `status=FAILED`, `foundNothing=false` | `GRAPH_LOOKUP` / `UNKNOWN` | "그래프 근거 미확인" |
| 단계 미실행 | `null` | 없음 | "그래프 근거 미확인" |

`foundNothing` 은 **조회에 성공한 경우에만** 의미가 있다. 조회 실패나 예산 초과로 5단계를
건너뛴 경우를 0건으로 접으면 모르는 것을 아는 것처럼 말하게 된다.

- 회귀 테스트: `services/validation-agent/tests/test_graph_lookup_visibility.py`,
  `apps/web/src/utils/__tests__/graphLookupNotice.test.ts`

### 4.5 신기능 금기 관문 배선

`services/prescription/renal_gate.py` 가 내는 판정을 화면까지 잇는다. 관문 자체는 PR #14 가
만들었고, 여기서는 그 결과가 Java·웹까지 살아서 가는 경로와 표시 규칙만 정한다.

```
prescription_api /recommend   renalGate {status, renalStatus, renalEvidence,
                                         items[], undeterminedReason}
  → prescription_finder       recommendationRenalGate (원본 그대로, 요약하지 않음)
  → run_validation_agent      최상위 prescriptionRenalGate
  → ValidationAgentResponse   prescriptionRenalGate (Java DTO)
  → Diagnosis.tsx             추천 목록 위 배너 + 행별 배지
```

`prescriptionVerification` / `prescriptionLlmStatus` 와 정확히 같은 자리, 같은 원칙이다 —
prescription_api 자신의 판정이므로 validation-agent 자신의 판정(`verification`, `llmStatus`)과
병합하지 않는다.

**축이 둘이고, 합치면 이 관문이 무의미해진다.**

| 축 | 값 | 뜻 |
|---|---|---|
| `renalStatus` | `impaired` / `suspected` / `undetermined` | 환자 상태. 자유텍스트 노트 파싱 결과 |
| `status`, `items[].outcome` | `warn` / `clear` / `unknown` | 판정. 그 약이 신배설 금기 표 안에 있는가 |

노트 파싱 실패는 item outcome 이 아니라 **`renalStatus="undetermined"`** 로 나타난다. 그래서
`renalStatus=undetermined` 인데 항목이 전부 `clear` 인 조합이 실재하고, 그때의 `clear` 는
"금기 없음"을 뜻하지 않는다. 화면이 `renalStatus` 를 빼고 outcome 만 렌더하면 정확히 그
오독이 생긴다.

- `clear` 를 환자 근거로 내는 경로는 파이썬에 없다. 자유텍스트가 "신장 정상"이라고 말해
  주지 않기 때문이다. **완전히 깨끗한 상태가 없으므로** 관문 결과가 있으면 배너를 항상
  띄운다 — `llmStatus`/`verification` 처럼 "정상이면 무표시" 하지 않고 tone 으로만 가른다.
- `items[].evidence` 는 표의 좁은 범위를 문장으로 들고 다닌다(예: "신배설 금기 표(11개
  성분)에 없는 성분입니다 — 이 표의 범위 안에서 해당 없음"). 버리고 outcome 만 렌더하면
  그 한정이 사라져 "안전함"으로 읽힌다. 배너가 evidence 원문을 그대로 보여준다.
- 관문 결과가 없으면(`null`) "관문 미확인"이다. `clear` 로 접지 않는다(GC-3).
- **스왑된 rank 는 관문 판정도 무효다.** 그 판정은 지금 화면의 약이 아니라 스왑되기 전
  약을 대조한 결과다 — 검증 축이 이미 지키는 규칙과 같고, 빠뜨리면 금기 약으로 바꿔 넣어도
  옛 `clear` 가 그대로 남는다.
- 회귀 테스트: `services/validation-agent/tests/test_renal_gate_relay.py`,
  `apps/api/.../ValidationAgentResponseTest`,
  `apps/web/src/utils/__tests__/renalGateNotice.test.ts`,
  `apps/web/src/components/__tests__/Diagnosis.test.tsx`

## 5. Certificate API

Certificate API는 Spring이 MySQL에서 모은 환자/진료/상병/처방 데이터를 받아 진단서 소견 문장을 생성한다.

```mermaid
flowchart TD
  A[Spring: 진료 데이터 집계] --> B[Certificate API 요청]
  B --> C[진단서 종류 확인<br/>GENERAL / MILITARY]
  C --> D[프롬프트 생성]
  D --> E[llm-gateway 호출]
  E --> F[소견 텍스트 반환]
  F --> G[Spring 응답]
  G --> H[Front-End 미리보기 / 적용]
```

### 5.1 프롬프트 핵심

- 일반진단서: `치료 내용 및 향후 치료에 대한 소견`
- 병무용 진단서: 증상/질병 소견을 포함하되 치료 내용과 향후 치료/경과 관찰 필요성을 함께 작성
- 환자명, 날짜, 제목, 상병 목록, 처방 목록 같은 행정 항목은 출력하지 않는다.
- 진단 구분이 `임상적 추정`이면 확정 표현을 피한다.
- 진단 구분이 `최종 진단`이면 확정 진단에 근거한 치료 경과와 향후 계획을 중심으로 작성한다.

## 6. ValidationAgent

ValidationAgent는 처방 추천 버튼을 계기로 실행되는 검증 에이전트다. Spring이 만든 job 메시지를 RabbitMQ에서 소비하고, 정해진 순서로 도구를 호출한 뒤 검증 결과를 JSON으로 반환한다.

### 6.1 전체 파이프라인

도구 선택은 모델이 하지 않는다. 실행 순서는 도메인이 정한 고정 순서다. 이전에는
매 단계 게이트웨이에 "다음에 어떤 도구를 부를까" 를 물었으나, 측정 결과 그 결정은
하드코딩 순서를 재생산했을 뿐이고 관측값이 다음 행동을 바꾼 사례가 없었다
(`.superpowers/sdd/agent-architecture-review.md` §5,
`.superpowers/sdd/react-loop-removal-report.md`). 결정 호출 4회가 0회가 됐다.

**이 파이프라인은 현재 모델을 한 번도 부르지 않는다.** 남아 있던 두 자리(PubMed
질의 생성과 근거 요약)가 PubMed 제거와 함께 사라졌기 때문이다. 판정은 전부
결정론적 규칙(`finalize.rule_based_finalize`)이 만든다.

```mermaid
flowchart TD
  A[ValidationAgentRequest] --> B[초기 State 구성 + 전역 예산 시작]
  B --> C[1. X-ray Result Loader]
  C --> D[2. Disease Validator]
  D --> E[3. Prescription Validator]
  E --> H[4. Prescription Finder]
  H --> I[5. 규칙 기반 최종 판정]
  I --> K[verification 대조]
  K --> L[ValidationAgentResponse]
```

각 단계 앞에서 전역 예산(`VALIDATION_JOB_BUDGET_SECONDS`, 기본 110초)을 확인한다.
소진되면 남은 단계를 건너뛰고 지금까지 모은 관측값으로 규칙 기반 판정을 내되,
건너뛴 단계를 `reasoningTrace` 에 `BUDGET_EXCEEDED` 로 남긴다.

### 6.2 도구 목록

| 도구 | 역할 | 입력 | 출력 |
|---|---|---|---|
| `X-ray Result Loader` | Spring이 전달한 X-ray 결과를 검증 컨텍스트로 로드 | `xrayInference` | X-ray 상태 |
| `Disease Validator` | 저장 상병과 X-ray 추론/증상 일관성 확인 | 저장 상병, 증상, X-ray 결과 | `MATCH`, `MISMATCH`, `PARTIAL_MATCH` 등 |
| `Prescription Validator` | 저장 처방 또는 후보 처방이 상병/증상과 검토 가능한지 확인 | 상병, 증상, 처방 | `APPROPRIATE`, `QUESTIONABLE`, `INSUFFICIENT_DATA` 등 |
| `Prescription Finder` | 기존 처방 RAG에서 후보 처방 조회 | 환자 ID, 상병, 증상/검증 사유 | 후보 처방 배열 |

### 6.3 모델 호출과 `llmStatus`

이 파이프라인은 모델을 부르지 않는다. 그래서 `llmStatus` 는 정상 실행에서 언제나
`rule` 이다.

`rule` 과 `fallback` 은 다른 사실이다.

| 값 | 뜻 |
|---|---|
| `real` | 모델 호출이 성사됐다 |
| `stub` | 스텁 응답을 받았다 |
| `fallback` | **불렀는데 실패**해 결정론적 대체물로 내려갔다 |
| `rule` | **애초에 부르지 않았다.** 판정이 규칙에서 나왔다 |

둘을 합쳐 두면 화면이 설계대로 도는 결정론적 판정을 매번 장애로 표시하게 되고,
매번 뜨는 경고는 곧 아무도 읽지 않아 `prescription-api` 의 진짜 `fallback` 을
가린다. 그래서 웹은 `rule` 을 경고가 아닌 사실 표시로 그린다 — 다만 표시 자체는
지운 적이 없다. "모델이 만든 것이 아니다" 는 여전히 화면에 남아야 한다(GC-3).

응답 필드의 기본값은 `fallback` 그대로다. 필드가 누락된 응답은 "부르지 않았음이
확인됐다" 가 아니라 "모른다" 이고, 그때는 더 보수적인 쪽으로 틀려야 한다.

`LLM_MODEL` 기본값은 `openai.gpt-5.6-luna`다. ValidationAgent 가 지금 이 값을 쓰지
않더라도 게이트웨이 배선은 그대로 둔다 — `prescription-api` 와 `certificate-api` 가
같은 게이트웨이를 쓰고, `resolve_llm_status` 는 "이번 실행에서 모델이 돌았는가" 를
답하는 유일한 경로라 아무도 부르지 않는 지금 `rule` 을 내는 것 자체가 지켜야 할
동작이다. 자격증명은 `services/llm-gateway` 가 갖고 있으며, 호출 서비스는 게이트웨이
base URL(`LLM_GATEWAY_BASE_URL`)만 안다.

### 6.4 결과 구조

대표 필드:

- `overallStatus`: `PASS`, `WARNING`, `CRITICAL`, `NEEDS_REVIEW`
- `summary`: 검증 요약
- `reason`: 전체 상태의 핵심 이유
- `recommendedPrescriptions`, `candidatePrescriptions`
- `checks`: 검증 항목별 결과
- `suspectedIssues`: 의심 문제 목록
- `reasoningTrace`: 파이프라인 단계별 기록. 각 항목은 `thought`/`action`/`actionInput`/`observation`/`source` 를 갖는다. `source` 는 그 단계가 실제로 쓴 내용의 출처다 — `rule`(결정론적), `llm`(모델이 생성), `stub`, `fallback`
- `llmStatus`: 이 실행에서 실제로 성사된 모델 호출에서만 도출한다. 게이트웨이가 설정돼 있다는 사실은 근거가 되지 않는다. 이 파이프라인은 모델을 부르지 않으므로 정상값은 `rule` 이다 (§6.3)
- `validation.graphLookup`: ArangoDB 처방 그래프 조회 결과. 후보 조회 단계를 돌지 않았으면 `null` 이고, 그 "확인 못 함"은 "0건"과 다른 상태다 (§4.4)
- `prescriptionRenalGate`: prescription_api 의 신기능 금기 관문. 최상위 별도 필드다 — `verification`(이 에이전트 자신의 판정)과 병합하지 않는다 (§4.5)

## 7. AI 서비스 간 관계

```mermaid
flowchart LR
  Spring[Spring Boot] --> Xray[XrayGraphRAG]
  Spring --> Cert[Certificate API]
  Spring -- 피드백 적재만 --> Rx[Prescription API]
  Spring --> RMQ[RabbitMQ]
  RMQ --> Val[ValidationAgent]
  Val -- 추천 조회 --> Rx
  Val --> GW[llm-gateway]
  Rx --> GW
  Cert --> GW
  GW --> Upstream[상류 LLM<br/>기본 OpenAI, 설정으로 Bedrock]
  Rx --> Arango[ArangoDB]
  Xray --> Arango
```

자격증명은 `llm-gateway` 컨테이너에만 있다. 세 호출 서비스는 상류가 누구인지 모르고
`LLM_GATEWAY_BASE_URL` 만 안다.

## 8. 의료 안전성 원칙

- AI 결과는 최종 진단이 아니다.
- 처방 추천은 자동 저장/자동 확정되지 않는다.
- 검증 에이전트는 DB를 직접 수정하지 않는다.
- X-ray 추론 결과와 실제 판독은 의료진이 함께 확인해야 한다.
- 추천 근거는 **이 병원 그래프에서 관측된 처방 빈도**다. 빈도가 곧 임상적 적합성은 아니며, 환자 개별 처방의 정당성을 자동 보장하지 않는다.

## 9. 관측(OpenTelemetry)

Python 서비스는 같은 배선 모듈 `observability.py` 를 서비스마다 사본으로 갖는다. Docker 빌드
컨텍스트가 서비스마다 따로라 공유 패키지를 두지 않았다. 대신 docstring 뒤 본문이 네 사본에서
바이트 단위로 같아야 한다(`test_observability_copy_matches_siblings`). 스위치가 꺼져 있으면
아무것도 하지 않는다. `spring-boot`(Java 에이전트)는 [08-runbook-container-images.md](08-runbook-container-images.md) §8 을 본다.

| 서비스(차트 앱 이름 = `OTEL_SERVICE_NAME`) | 코드 위치(모듈 / 배선하는 곳) | FastAPI 서버 | httpx 클라이언트 | AMQP 수동 | 코드로 싣는 스팬·속성 |
|---|---|---|---|---|---|
| `validation-agent` | `services/validation-agent/app/observability.py` / `app/main.py`, `app/rabbit_worker.py`, `app/trace.py` | 계측 | 계측 | 요청 소비, 결과 발행 | 파이프라인 단계마다 소비 스팬에 `validation.step` 이벤트 |
| `prescription-api` | `services/prescription/observability.py` / `prescription_api.py` | 계측 | 계측 | 없음 | 추천 서버 스팬에 `prescription.llm_status`, `prescription.item_count`, `prescription.renal_gate.status` |
| `certificate-api` | `services/prescription/observability.py`(prescription-api 와 공용) / `certificate_api.py`, `certificate_worker.py` | 계측 | 계측 | 요청 소비, 결과 발행 | `certificate.generate`(`certificate.type`, `llm.status`), `certificate.verify`(`verification.status`) |
| `llm-gateway` | `services/llm-gateway/app/observability.py` / `app/main.py` | 계측 | 끔 | 없음 | CLIENT 스팬 `llm.upstream`(`llm.provider`, `server.address`, `gen_ai.request.model`), 계측 레코드를 서버 스팬 속성으로(`gen_ai.usage.*`, `llm.*`) |
| `xraygraph` | `services/xray-rag/app/observability.py` / `app/main.py` | 계측 | 끔 | 없음 | 없음. 서버 스팬만 남는다 |

- FastAPI 계측은 `/health`·`favicon.ico` 를 빼고, ASGI 내부 `receive`·`send` 스팬을 만들지 않는다.
  빼지 않으면 요청마다 스팬이 두 개씩 더 생긴다.
- llm-gateway 는 httpx 계측을 끄고 상류 호출 스팬을 코드로 연다. SigV4 로 서명한 요청과 외부
  상류에 `traceparent` 를 끼우지 않기 위해서다.
- xraygraph 의 바깥 호출은 python-arango(requests)뿐이라 계측 목록 밖이다.
- 버전은 `opentelemetry-api`·`opentelemetry-sdk`·`opentelemetry-exporter-otlp-proto-grpc` `1.44.0`,
  `opentelemetry-instrumentation-fastapi`·`opentelemetry-instrumentation-httpx` `0.65b0` 으로 고정한다.
  서로 `==` 로 묶여 있어 하나만 올리면 설치가 깨진다.

### 9.1 스위치

| env | 효과 |
|---|---|
| `OTEL_EXPORTER_OTLP_ENDPOINT` | 값이 있을 때만 켜진다. 앱 import 시점에 `setup_observability` 가 tracer provider, 계측, JSON 로그를 한 번 설정한다 |
| `OTEL_SDK_DISABLED` | `true` 면 엔드포인트가 있어도 끈다 |
| `OTEL_SERVICE_NAME` | 서비스 이름. 없으면 `setup_observability(default_service_name=...)` 값을 쓰고, 그 값은 위 표의 이름과 같다 |

**꺼져 있으면 동작이 지금과 같다.** compose 와 CI 가 이 상태다.

| 항목 | 꺼져 있을 때 | 고정하는 테스트 |
|---|---|---|
| import | SDK·gRPC 를 import 하지 않는다 | `test_disabled_without_endpoint`, `test_blank_endpoint_is_disabled`, `test_sdk_disabled_wins_over_endpoint` |
| FastAPI 앱 | 계측하지 않는다 | `test_app_not_instrumented_when_disabled`(xray-rag) |
| 로그 | 포매터를 바꾸지 않는다. 지금의 텍스트 로그 그대로다 | - |
| 결과 메시지 | `headers` 가 `None` 이다 | `test_inject_is_none_while_tracing_inactive`, `test_results_carry_no_trace_headers_when_tracing_off` |

배포에서는 이 env 를 손으로 넣지 않는다. gitops `charts/bitcomputer` 의 `observability` 스위치(전역
`observability.enabled` 와 `apps.<name>.observability.enabled` 가 둘 다 true)가
`OTEL_EXPORTER_OTLP_ENDPOINT=http://$(HOST_IP):4317`(노드 Collector hostPort, gRPC)과 `OTEL_SERVICE_NAME`,
`OTEL_RESOURCE_ATTRIBUTES`, `OTEL_LOGS_EXPORTER=none` 을 함께 넣는다. `OTEL_SDK_DISABLED` 는 넣지 않는다.

`opentelemetry-instrument` CLI 로 감싸지 않고 코드로 켠다. 차트와 compose 가 command 를 덮어써서
Dockerfile CMD 에 감싼 래퍼를 거치지 않기 때문이다.

### 9.2 JSON 로그 키

켜지면 기존 핸들러의 포매터만 `JsonLogFormatter` 로 바꾼다. 레벨이나 핸들러는 더하지 않는다.

- 대상 로거: 루트, `uvicorn`, `uvicorn.access`. llm-gateway 는 루트 대신 `llm-gateway` 다 — 루트를 만지면
  httpx 같은 서드파티 로거가 따라온다(`test_json_logging_setup_leaves_root_untouched`).
- `opentelemetry-instrumentation-logging` 은 쓰지 않는다. 루트에 OTel 핸들러를 붙여 서비스의 기존
  stdout 로그를 없앤다.
- 로그는 OTLP 로 보내지 않는다(`OTEL_LOGS_EXPORTER=none`). 노드 Collector 가 stdout 을 읽고
  `trace_id`·`span_id` 로 트레이스에 붙인다.

| 키 | 값 | 나오는 때 |
|---|---|---|
| `timestamp` | UTC, 밀리초, `Z` 로 끝난다(`2026-09-15T01:02:03.456Z`) | 항상 |
| `level` | `INFO`, `WARNING`, `ERROR` 같은 `levelname` | 항상 |
| `logger` | 로거 이름 | 항상 |
| `message` | 포맷을 마친 메시지 | 메시지가 JSON 객체가 아닐 때 |
| `trace_id` | 32자리 16진수 | 스팬 안에서만 |
| `span_id` | 16자리 16진수 | 스팬 안에서만 |
| `error.type` | 예외 클래스 이름 | `exc_info` 가 있을 때 |
| `error.stack` | 스택 프레임(`traceback.format_tb`). 예외 메시지는 없다 | `exc_info` 가 있을 때 |

- 메시지가 `{` 로 시작하는 JSON 객체면(llm-gateway 계측 줄) 그 키를 최상위로 합치고 `message` 는
  뺀다(`test_json_message_object_is_merged`).
- JSON 이 아닌 줄이 남는다: xraygraph 가 기동 전에 돌리는 `scripts/init_db.py` 출력, ml 폴백의
  `print()`, 스레드 excepthook.
- 키 집합은 `test_json_log_keys_inside_and_outside_span` 이 고정한다.

### 9.3 AMQP 트레이스 전파

| 흐름 | 큐(기본값) | 스팬 이름(kind) | 헤더 |
|---|---|---|---|
| 검증 요청 소비 | `validation.prescription.request` | `process validation.prescription.request`(CONSUMER) | `traceparent`·`tracestate` 를 extract 해 부모로 삼는다 |
| 검증 결과 발행(RUNNING, DONE, FAILED) | `validation.prescription.result` | `send validation.prescription.result`(PRODUCER) | inject |
| 진단서 요청 소비 | `certificate.document.request` | `process certificate.document.request`(CONSUMER) | extract |
| 진단서 결과 발행(RUNNING, DONE, FAILED) | `certificate.document.result` | `send certificate.document.result`(PRODUCER) | inject |

- 두 헤더를 message properties `headers` 에 문자열로 싣는다. baggage 는 옮기지 않는다. pika 가 bytes 로
  돌려주면 utf-8 로 푼다.
- 소비 스팬 이름의 큐는 `method.routing_key` 에서, 없으면 `*_RABBITMQ_REQUEST_QUEUE` env 에서 온다.
- 작업은 워커 스레드에서 돈다. 소비 스팬의 컨텍스트를 그 스레드에 붙여서 `validation.step` 이벤트,
  `certificate.generate`·`certificate.verify` 스팬, httpx 스팬이 같은 트레이스에 들어간다.
- 스팬 공통 속성: `messaging.system=rabbitmq`, `messaging.operation.type`(`process` / `send`),
  `messaging.destination.name`(큐 이름), 실패하면 `error.type`.
- 반대편 Spring 은 Java 에이전트가 요청을 발행할 때 inject 하고 `@RabbitListener` 에서 extract 한다.
  결과 헤더를 넣는 이미지가 배포되기 전까지 Java 의 결과 소비 스팬은 새 트레이스로 시작한다.
- 테스트: `test_trace_context_flows_request_to_results`, `test_runner_runs_inside_consumer_trace`,
  `test_redelivered_message_is_second_attempt`, `test_parse_failure_marks_stage_parse`.

### 9.4 `emr.job.*` 값 공간

Java 와 같은 이름을 쓴다. 같은 job 을 두 언어가 이어서 다루기 때문이다.

| 속성 | 값 | 붙는 곳 |
|---|---|---|
| `emr.job.type` | `validation` / `certificate` | 소비 스팬 |
| `emr.job.id` | 메시지의 `jobId`(UUID). 본문 파싱에 실패해 없으면 싣지 않는다. Java 는 `[A-Za-z0-9-]{1,64}` 가 아니면 `invalid` 로 싣는다 | 소비 스팬 |
| `emr.job.attempt` | 정수. `x-delivery-count` 헤더가 있으면 그 값 + 1, 없고 redelivered 면 `2`, 아니면 `1` | 소비 스팬 |
| `emr.job.stage` | 소비 스팬은 마지막으로 도달한 단계다: 파싱 실패 `parse`, 실행 중 실패 `run`, 성공 `publish` | 소비 스팬 |
| `emr.job.stage` | 파이프라인 단계 이름: `X-ray Result Loader`, `Disease Validator`, `Prescription Validator`, `Prescription Finder`, `Rule-based Finalize` | `validation.step` 이벤트 |
| `emr.job.stage` | `llm_generate` / `verify` | `certificate.generate` / `certificate.verify` 스팬 |
| `emr.job.result` | `DONE` / `FAILED` | 소비 스팬 |
| `emr.job.status` | `PENDING` / `RUNNING` / `DONE` / `FAILED`. Python 발행은 `RUNNING`·`DONE`·`FAILED` 만 싣는다 | 발행 스팬 |

- `validation.step` 이벤트 속성은 정확히 셋이다: `emr.job.stage`, `validation.step.status`(관측값의
  `status`, 없으면 `UNKNOWN`), `validation.step.source`(`rule` / `llm` / `stub` / `fallback`).
- `certificate.type` 은 `GENERAL`·`MILITARY` 가 아닌 값을 `OTHER` 로 접어 값 공간을 닫는다
  (`test_certificate_type_attr_closes_value_space`).

### 9.5 로그·스팬에 싣지 않는 것

| 싣지 않는 것 | 막는 방법 | 테스트 |
|---|---|---|
| JWT·쿠키 | HTTP 헤더 캡처 env(`OTEL_INSTRUMENTATION_HTTP_CAPTURE_HEADERS_*`)를 넣지 않는다 | - |
| 비밀번호·API 키 | 상류 호출 스팬에 요청 헤더와 본문을 싣지 않는다 | `test_upstream_span_marks_failure_type_without_secrets` |
| 환자 이름·주민번호 | 진단서 스팬에는 단계·유형·상태만 싣는다 | `test_certificate_generation_spans_carry_no_patient_data` |
| 임상 텍스트(증상·처방·소견·특이사항 노트) | `validation.step` 이벤트에 `actionInput`·`observation` 을 싣지 않는다. 신기능 관문 경고 로그는 상태와 건수만 남긴다 | `test_pipeline_steps_become_span_events`, `test_recommend_renal_warning_log_has_no_patient_id_or_note_text` |
| LLM 프롬프트·응답 | 계측 레코드의 `failureDetail` 을 스팬으로 옮기지 않는다. 추천 응답 파싱 실패 로그는 `rawLength` 만 남긴다 | `test_record_attributes_exclude_failure_detail`, `test_recommend_parse_failure_does_not_log_model_text` |
| SQL 값 | DB 클라이언트 계측을 설치하지 않는다(fastapi·httpx 뿐) | - |
| `patient_id` | 추천 경로 로그에서 인자를 뺐다 | `test_recommend_renal_warning_log_has_no_patient_id_or_note_text` |
| 예외 메시지 | 스팬은 `error.type` 과 상태 설명(타입 이름)만 남긴다(`record_exception=False`, `set_status_on_exception=False`). 로그는 `error.type`·`error.stack`(프레임)만 남긴다 | `test_exception_message_never_logged`, `test_failed_job_records_type_not_message` |

예외 메시지를 막는 이유는 pydantic `ValidationError` 의 `input_value` 와 게이트웨이 오류의 `content` 에
환자 이름이나 모델 원문이 섞이기 때문이다.

FastAPI 서버 스팬은 원시 경로와 쿼리를 싣는다. Datadog 으로 나가기 전에 gateway Collector 의
`transform/redact` 가 `url.path`·`url.query`·`url.full`·`http.url`·`http.target` 과 예외 이벤트의
메시지·스택을 지운다. `http.route`(템플릿)는 남는다.

아직 이 목록이 지켜지지 않는 곳이 있다. 노드 Collector 는 모든 파드의 stdout 을 Datadog 으로
보내므로, 노드 Collector 를 켜기 전에 아래 목록을 확인하고 승인받는다.

- 트레이싱이 꺼진 상태의 텍스트 로그: traceback 마지막 줄에 예외 메시지가 남는다.
- `uvicorn.access` 줄: 경로와 쿼리가 그대로 남는다.
- `certificate_api` 의 진단서 생성 로그: `history_id` 가 남는다.
- FAILED 결과 메시지의 `error`: 예외 메시지를 그대로 담는다. Spring 과의 계약이라 유지하며, Spring 이
  job 의 `last_error` 에 저장한다.

### 9.6 계측하지 않는 서비스

| 서비스(소스 경로) | 이유 |
|---|---|
| `flask-radiology`(`services/radiology-legacy`) | 호출되지 않는 레거시 Flask 다. `RADIOLOGY_ENGINE=xray` 가 기본이라 Spring 이 부르지 않는다(§3) |
| seeder(`services/seeder`) | 일회성 Job 이다. `seed.sh` 가 한 번 적재하고 끝나므로 이어 볼 요청이 없다 |
