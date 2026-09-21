# 최소 브라우저 계측 — 기본 비활성

이 변경은 RUM 데이터를 생성할 코드를 추가한다. 유효한 런타임 설정이 없으면 SDK를 불러오거나
Datadog에 요청하지 않는다. SDK는 검증한 `@datadog/browser-rum` 7.13.0에 고정했다.

## 활성화에 필요한 값

AP1의 **Browser RUM 애플리케이션**에서 받은 값만 frontend 컨테이너에 설정한다.
실제 값은 이 저장소에 없다. 서버 API key/application key를 넣지 않는다.

| 런타임 변수 | 값 |
| --- | --- |
| `RUM_ENABLED` | 활성화할 때 `true`, 기본 미설정/비활성 |
| `RUM_APPLICATION_ID` | 해당 Browser RUM 애플리케이션 UUID |
| `RUM_CLIENT_TOKEN` | 해당 애플리케이션의 공개 `pub…` 클라이언트 토큰 |
| `RUM_SITE` | `ap1.datadoghq.com` |

`/observability/rum-config`는 공개 클라이언트 설정만 반환하고 `no-store`를 사용한다.
이름이 `NEXT_PUBLIC_*`가 아니므로 환경별 빌드가 필요하지 않다. `/api` 밑에
옮기면 production Gateway가 Spring으로 보내므로 동작하지 않는다.
환경 설정 변경 후 frontend를 재시작하고 열린 브라우저를 새로고침한다.
설정 실패 시 자동 재시도 없이 해당 페이지에서는 비활성으로 남는다.

## 병합과 실제 수신은 별도 단계다

1. EMR main 병합 후 frontend 이미지 빌드·스캔·ECR 게시가 성공해야 한다.
2. CI가 만든 GitOps 이미지 태그 변경 PR을 사람이 병합하고 Argo CD가 동기화해야 새
   코드가 실행된다. EMR PR 병합만으로 운영 frontend 이미지가 바뀌지 않는다.
3. GitOps의 frontend 런타임 설정에 위 네 값을 반영한다. 차트가 해당 설정을 새로
   지원하는 경우 차트 게시와 Application의 차트 버전 반영도 먼저 완료한다.
4. AP1 RUM에서 `service:frontend`, `env:prod`로 수신을 확인한 뒤 대시보드의 브라우저
   상세 링크/조회에 해당 RUM 애플리케이션을 연결한다. 대시보드·RUM 애플리케이션 생성은
   이 EMR 변경에 포함되지 않는다.

전송 주체는 **사용자의 브라우저**다. 브라우저가 Datadog AP1 intake에 접근할 수 있어야
하며 EKS의 Collector나 VPC PrivateLink를 경유하지 않는다. EKS에 인터넷 egress를
추가하는 구성이 아니다. 방화벽·CSP·브라우저 차단기 때문에 intake가 막히면 수신되지 않는다.

## 여섯 업무에서 수집하는 범위

모든 항목은 허용된 HTTP 요청의 시간·상태 코드다. 요청/응답 내용은 수집하지 않는다.

| 업무 | 허용 경로와 후속 요청 |
| --- | --- |
| 환자 등록·대기 등록 | `patients/get_patient_id` → `waiting/register` |
| 대기 현황 | `waiting/get_list` → `patients/get_all`; 보류·삭제는 `waiting/entry/:id/hold`, `waiting/entry/:id` |
| 상병·처방 저장/TimeLine | `histories/write_history`, `histories/:id/set_diseases`, `set_diagnoses`; `search_history/:id`, `get_diseases`, `get_diagnoses`; 코드 조회 `diseases`, `diagnoses` |
| 영상·처방 추천 | `radiology/upload-and-analyze`, `agent/prescription/recommend`, `validation-jobs/:id`, `agent/prescription/feedback`; 처방 저장은 위 별도 API |
| 진료 완료 | `waiting/entry/:id/complete` → 대기 목록 재조회(`waiting/get_list`, `patients/get_all`) |
| 진단서 생성·저장 | 환자 조회, `agent/document/generate`, `certificate-jobs/:id`, `agent/document/save`, `agent/document/search` |

위 표의 경로에는 `/api/`가 붙는다. 동적 ID는 `:id`로 바꾸므로 개별 환자/작업을 RUM
URL로 식별할 수 없다. 동일 origin API에만 W3C trace context를 넣는다. 서버 계측과
샘플링으로 대응 Trace가 보관됐을 때 브라우저 요청에서 서버 Trace로 조사할 수 있다.

자동 클릭/폼 액션을 끄므로 버튼 클릭 자체·브라우저 PDF 생성/다운로드·화면 반영 완료를
측정하지 않는다. `/storage` 히트맵·문서 경로, 로그인/계정/관리/감사 API, 평가 전용
`generate-test`는 제외한다. HTTP 2xx만으로 DB commit·파일 저장·처방의 DB 매칭을
증명할 수 없으며, 해당 판정에는 서버 업무 이벤트/Trace와 저장 결과 검사가 필요하다.

## 전송 경계

- 세션 리플레이 0%, 자동 클릭/폼 액션 없음, 브라우저 로그 SDK 없음.
- RUM 세션/trace 설정값은 모두 10%다. SDK 7.13.0은 세션 선택 후 trace 비율을
  보정하므로 두 비율을 곱한 1%가 아니다. 이 구성에서 선택된 RUM 세션은
  동일 origin 허용 API를 trace 연결하며 전체 세션 중 약 10%가 대상이다.
  장기 익명 사용자 ID와 로컬 저장을 끄고
  세션은 메모리에만 보관한다. `setUser`/`setAccount`/환자 context를 사용하지 않는다.
  따라서 RUM 건수는 전체 요청 수가 아니며, 저트래픽 구간의 미수신은 장애 근거가 아니다.
- resource는 `privacy.ts`의 동일 origin 허용 목록만 전송한다. 동적 숫자/UUID는
  `:id`, 정적 Next 자산은 `:asset`으로 바꾼다. query/hash/referrer를 제거한다.
  `/storage`, 외부 URL, 관리/감사/인증 경로, 알 수 없는 경로는 수집하지 않는다.
- 요청/응답 본문과 헤더를 복사하지 않는다. GraphQL/WebSocket enrichment도 없다.
- console/custom/network 오류 이벤트는 폐기한다. 처리되지 않은 표준 JS 오류만
  고정 메시지와 제거된 stack으로 보낸다. 중첩 원인/component stack 등 별도 payload가
  있으면 오류 전체를 폐기한다. 오류 원문은 이 구성에서 조사할 수 없다.
- view는 URL을 정해진 페이지 이름 또는 `/untracked`로 바꾸고 LCP URL도 정제한다.
  SDK 제약상 view 자체는 `beforeSend`로 폐기할 수 없다.
- `beforeSend`는 SDK가 허용하는 필드만 수정한다. SDK는 performance selector 등
  일부 필드를 읽기 전용으로 수집하므로 DOM id/class/data-*에 환자정보를 넣지 않는다.
  현재 프런트 DOM 식별자는 UI 식별 용도다. SDK 업그레이드/DOM 변경 시 전송 검증을
  다시 한다. 이 코드는 Datadog의 서버측 IP/geolocation 설정을 변경하지 않는다.

Trace header는 허용된 동일 origin `/api` 요청에 W3C `traceparent`·`tracestate`로만 넣는다.
`traceContextInjection: 'sampled'`를 명시하여 비선택 요청에는 header를 넣지 않는다.
브라우저가 `sampled=0`을 보내 기존 서버의 parent-based sampler에서 Trace가 사라지는
상황을 만들지 않으며, 비선택 요청은 서버의 자체 root 샘플링 정책을 따른다.
사용자/계정 baggage는 비활성이다. RUM traffic이 있다는 사실은 화면 동작 성공이나
전체 서비스 정상의 증거가 아니다. 가용성 색상에는 별도 검증된 검사를 연결한다.

## 배포 전 검증

1. 설정 없이 `/observability/rum-config`가 `{"enabled":false}`인지 확인한다.
2. 격리된 비의료 테스트 환경에서만 실제 AP1 설정을 넣고 SDK intake payload를 검사한다.
   가짜 환자명/주민번호를 query, hash, 오류, API body에 넣어도 전송되지 않아야 한다.
   SDK 표본 선택으로 테스트 세션이 보이지 않을 수 있으므로 충분히 새 세션을 사용한다.
3. 승인된 페이지/리소스의 시간·상태와 정제된 경로만 있는지 확인한다. console,
   input, 의료 이미지 경로, request/response body, header, user가 없어야 한다.
4. CSP를 적용한다면 AP1 intake의 `connect-src`를 허용한다. 이 변경은 CSP를 완화하지
   않는다. 직접 intake 전송은 EMR WAF를 통과하지 않는다. worker를 사용하는 SDK
   설정을 추가할 때는 별도 CSP 검토가 필요하다.
5. 롤백은 `RUM_ENABLED=false`와 frontend 재시작/브라우저 새로고침이다. 이미 열린
   탭의 SDK를 원격으로 중단하는 기능은 없다.

기존 AWS 로그는 별도 경계다. CloudFront의 URI/IP와 WAF request sampling은 이
sanitizer를 거치지 않는다. 로그 redaction은 WAF sampling에 적용되지 않으므로
샘플링/전역 data protection을 따로 검토해야 한다.

## 공식 근거

- [초기화](https://docs.datadoghq.com/real_user_monitoring/application_monitoring/browser/setup/client/)
- [SDK 7.13 옵션](https://datadoghq.dev/browser-sdk/interfaces/_datadog_browser-rum.RumInitConfiguration.html)
- [beforeSend 수정 가능 필드와 view 제약](https://docs.datadoghq.com/real_user_monitoring/application_monitoring/browser/advanced_configuration/)
- [CSP](https://docs.datadoghq.com/integrations/content_security_policy_logs/)
- [WAF logging와 sampling의 차이](https://docs.aws.amazon.com/waf/latest/developerguide/logging-management.html)
