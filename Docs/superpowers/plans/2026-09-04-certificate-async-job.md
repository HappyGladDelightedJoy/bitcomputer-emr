# 진단서 생성 비동기화 (RabbitMQ job + 폴링) Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** `POST /api/agent/document/generate` 를 202 + job 으로 바꾸고, certificate-api 가 RabbitMQ 로 일을 받아 결과를 돌려주며, 브라우저는 `GET /api/certificate-jobs/{jobId}` 를 폴링한다.

**Architecture:** 처방 검증 job(`validation_job` · `validation.prescription.*` 큐 · `ValidationJobResultConsumer` · `Diagnosis.tsx` 폴링)을 그대로 복제한다. Spring 은 `certificate_job` 행을 만들고 `certificate.document.request` 에 발행, certificate-api 의 pika 워커가 소비해 `certificate.document.result` 로 RUNNING/DONE/FAILED 를 돌려주고, Spring 컨슈머가 행을 갱신한다. 프론트 서비스 함수의 반환 모양은 유지해 기존 컴포넌트 테스트를 깨지 않는다.

**Tech Stack:** Spring Boot 3 (JPA · spring-amqp · Lombok), FastAPI + pika, Next.js + axios + vitest, docker compose.

**Spec:** `Docs/superpowers/specs/2026-09-04-certificate-async-job-design.md`

## Global Constraints

- 워크트리: `C:\Users\kjbdd\Projects\EMR\bitcomputer-emr\.claude\worktrees\cert-async`, 브랜치 `feat/certificate-async-job`. 모든 경로는 이 워크트리 기준.
- 큐 이름 고정: `certificate.document.request`, `certificate.document.result`. durable, exchange 없음.
- 상태 enum 고정: `PENDING, RUNNING, DONE, FAILED`.
- `llm_status` 값 공간: `real | stub | fallback`. 변환은 기존 `AgentDocumentServiceImpl.resolveCertificateLlmStatus(String, boolean)` 만 쓴다.
- 워커 예산 기본 `110` 초 (`CERTIFICATE_JOB_BUDGET_SECONDS`), heartbeat 60. `CERTIFICATE_RABBITMQ_ENABLED` 기본 **false**.
- 폴링: 2000ms x 90회. 폴링 GET 요청 timeout 10000ms.
- 프론트 `generateDocumentCertificateByHistory` / `generateDocumentCertificate` 시그니처와 resolve 모양 유지(`medicalCertificate`, `llmStatus`, `verification`). JWT 필드는 optional 로 남기되 채우지 않는다.
- `lastAgentLlmStatusByHistoryId` 메모리 맵 삭제. 저장 시 `llm_status` 출처는 `certificate_job` 행뿐.
- 이모지 금지, 커밋 메시지 한국어, 코드 주석 한국어(기존 관례).
- Java 테스트 실행: `cd apps/api && mvn -q -Dtest=<Class> test`. Python: `cd services/prescription && python -m pytest tests/<file> -q`. Web: `cd apps/web && npx vitest run <path>`.

---

## 파일 구조

**Spring (`apps/api/src/main/java/com/example/bitcomputer/`)**
- Create `entity/CertificateJobStatus.java` — enum.
- Create `entity/CertificateJob.java` — `certificate_job` 테이블.
- Create `Repository/CertificateJobRepository.java`.
- Create `config/CertificateRabbitConfig.java` — 큐 빈 2개.
- Create `model/CertificateJobStartResponseDTO.java`, `model/CertificateJobDTO.java`.
- Create `serviceImpl/CertificateJobService.java` — 행 생성 + 발행, 조회, 저장용 llm_status 조회.
- Create `serviceImpl/CertificateJobResultConsumer.java` — 결과 큐 소비.
- Create `serviceImpl/CertificateJobSweeper.java` — 고아 job 정리.
- Create `controller/CertificateJobController.java` — 폴링.
- Modify `service/AgentDocumentService.java`, `serviceImpl/AgentDocumentServiceImpl.java`, `controller/AgentDocumentController.java`.
- Modify `src/main/resources/application.properties`, `application-docker.properties`.
- Tests under `apps/api/src/test/java/com/example/bitcomputer/`.

**Python (`services/prescription/`)**
- Modify `certificate_api.py` — `run_certificate_generation(req, budget_seconds)` 분리, 타임아웃 주입, startup 훅.
- Create `certificate_worker.py` — pika 컨슈머.
- Modify `requirements.txt` — pika.
- Create `tests/test_certificate_worker.py`, `tests/test_certificate_budget.py`.

**Web (`apps/web/src/`)**
- Modify `services/agent.ts` — job 타입, 폴링, 서비스 함수 내부 교체.
- Modify `components/MedicalCertificate.tsx` — `certificateJobId` 보관·전송, abort.
- Modify `services/__tests__/agent.test.ts`, `components/__tests__/MedicalCertificate.test.tsx`.

**인프라·문서**
- Modify `infra/docker-compose.yml`, `.github/workflows/ci.yml`, `tests/e2e/test_core_flow.py`, `Docs/03-api-endpoints.md`.

---

### Task 1: certificate_job 엔티티 · 저장소 · 큐 설정

**Files:**
- Create: `apps/api/src/main/java/com/example/bitcomputer/entity/CertificateJobStatus.java`
- Create: `apps/api/src/main/java/com/example/bitcomputer/entity/CertificateJob.java`
- Create: `apps/api/src/main/java/com/example/bitcomputer/Repository/CertificateJobRepository.java`
- Create: `apps/api/src/main/java/com/example/bitcomputer/config/CertificateRabbitConfig.java`
- Modify: `apps/api/src/main/resources/application.properties` (RabbitMQ 블록 뒤, 91행 근처)
- Modify: `apps/api/src/main/resources/application-docker.properties` (57행 근처)
- Test: `apps/api/src/test/java/com/example/bitcomputer/entity/CertificateJobTest.java`

**Interfaces:**
- Produces: `CertificateJobStatus {PENDING, RUNNING, DONE, FAILED}`; `CertificateJob` (Lombok `@Data`, 필드 아래 코드 그대로); `CertificateJobRepository.findByJobId(String)`, `findByStatusInAndCreatedAtBefore(Collection<CertificateJobStatus>, LocalDateTime)`; 프로퍼티 `certificate.rabbitmq.request-queue`, `certificate.rabbitmq.result-queue`, `certificate.job.stale-minutes`.

- [ ] **Step 1: 실패하는 테스트**

`apps/api/src/test/java/com/example/bitcomputer/entity/CertificateJobTest.java`:

```java
package com.example.bitcomputer.entity;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class CertificateJobTest {

    @Test
    void newJobStartsPendingWithTimestamps() {
        CertificateJob job = new CertificateJob();
        job.setJobId("j-1");
        job.setRequestedBy("doctor1");
        job.onCreate();

        assertThat(job.getStatus()).isEqualTo(CertificateJobStatus.PENDING);
        assertThat(job.getCreatedAt()).isNotNull();
        assertThat(job.getUpdatedAt()).isEqualTo(job.getCreatedAt());
        assertThat(job.getHistoryId()).isNull();
    }

    @Test
    void onUpdateBumpsUpdatedAtOnly() throws InterruptedException {
        CertificateJob job = new CertificateJob();
        job.onCreate();
        Thread.sleep(2);
        job.onUpdate();
        assertThat(job.getUpdatedAt()).isAfter(job.getCreatedAt());
    }
}
```

- [ ] **Step 2: 실패 확인**

Run: `cd apps/api && mvn -q -Dtest=CertificateJobTest test`
Expected: 컴파일 실패 `cannot find symbol CertificateJob`.

- [ ] **Step 3: 구현**

`entity/CertificateJobStatus.java`:

```java
package com.example.bitcomputer.entity;

public enum CertificateJobStatus {
    PENDING,
    RUNNING,
    DONE,
    FAILED
}
```

`entity/CertificateJob.java`:

```java
package com.example.bitcomputer.entity;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.PrePersist;
import jakarta.persistence.PreUpdate;
import jakarta.persistence.Table;
import lombok.Data;

import java.time.LocalDateTime;
import java.time.ZoneId;

/**
 * 진단서 생성 job. 처방 검증의 {@link ValidationJob} 과 같은 모양이지만
 * history_id 가 null 일 수 있고(generate-test), 결과를 별도 테이블이 아니라
 * 이 행에 바로 담는다 - 결과가 소견 문자열 하나와 verification JSON 뿐이라
 * 테이블을 더 두면 조인만 늘어난다.
 */
@Entity
@Table(name = "certificate_job")
@Data
public class CertificateJob {
    private static final ZoneId SEOUL_ZONE = ZoneId.of("Asia/Seoul");

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "job_id", nullable = false, unique = true, length = 64)
    private String jobId;

    /** generate-test 는 진료 기록이 없으므로 null. */
    @Column(name = "history_id")
    private Integer historyId;

    /** 폴링 소유권 검사에 쓴다 - 남의 job 은 404. */
    @Column(name = "requested_by", nullable = false, length = 64)
    private String requestedBy;

    @Column(name = "certificate_type", nullable = false, length = 16)
    private String certificateType;

    @Column(name = "diagnosis_kind", length = 64)
    private String diagnosisKind;

    @Column(name = "purpose", length = 255)
    private String purpose;

    @Enumerated(EnumType.STRING)
    @Column(name = "status", nullable = false, length = 32)
    private CertificateJobStatus status = CertificateJobStatus.PENDING;

    @Column(name = "request_payload_json", columnDefinition = "TEXT")
    private String requestPayloadJson;

    @Column(name = "medical_certificate", columnDefinition = "TEXT")
    private String medicalCertificate;

    @Column(name = "llm_status", length = 20)
    private String llmStatus;

    @Column(name = "verification_json", columnDefinition = "TEXT")
    private String verificationJson;

    @Column(name = "last_error", columnDefinition = "TEXT")
    private String lastError;

    @Column(name = "created_at", nullable = false)
    private LocalDateTime createdAt;

    @Column(name = "started_at")
    private LocalDateTime startedAt;

    @Column(name = "completed_at")
    private LocalDateTime completedAt;

    @Column(name = "updated_at", nullable = false)
    private LocalDateTime updatedAt;

    @PrePersist
    void onCreate() {
        LocalDateTime now = LocalDateTime.now(SEOUL_ZONE);
        createdAt = now;
        updatedAt = now;
    }

    @PreUpdate
    void onUpdate() {
        updatedAt = LocalDateTime.now(SEOUL_ZONE);
    }
}
```

`Repository/CertificateJobRepository.java`:

```java
package com.example.bitcomputer.Repository;

import com.example.bitcomputer.entity.CertificateJob;
import com.example.bitcomputer.entity.CertificateJobStatus;
import org.springframework.data.jpa.repository.JpaRepository;

import java.time.LocalDateTime;
import java.util.Collection;
import java.util.List;
import java.util.Optional;

public interface CertificateJobRepository extends JpaRepository<CertificateJob, Long> {
    Optional<CertificateJob> findByJobId(String jobId);

    List<CertificateJob> findByStatusInAndCreatedAtBefore(
            Collection<CertificateJobStatus> statuses, LocalDateTime before);
}
```

`config/CertificateRabbitConfig.java`:

```java
package com.example.bitcomputer.config;

import org.springframework.amqp.core.Queue;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * 진단서 job 큐. RabbitTemplate · MessageConverter · 리스너 팩토리는
 * {@link ValidationRabbitConfig} 의 것을 그대로 쓴다 - 여기서 다시 만들면
 * 같은 타입 빈이 둘이 돼 주입이 모호해진다. AI 게이트도 같다.
 */
@ConditionalOnProperty(name = "features.ai.enabled", havingValue = "true", matchIfMissing = true)
@Configuration
public class CertificateRabbitConfig {

    @Bean
    public Queue certificateRequestQueue(
            @Value("${certificate.rabbitmq.request-queue:certificate.document.request}") String queueName) {
        return new Queue(queueName, true);
    }

    @Bean
    public Queue certificateResultQueue(
            @Value("${certificate.rabbitmq.result-queue:certificate.document.result}") String queueName) {
        return new Queue(queueName, true);
    }
}
```

`application.properties` 의 `validation.rabbitmq.result-queue=...` 줄 바로 아래에:

```properties
certificate.rabbitmq.request-queue=${CERTIFICATE_RABBITMQ_REQUEST_QUEUE:certificate.document.request}
certificate.rabbitmq.result-queue=${CERTIFICATE_RABBITMQ_RESULT_QUEUE:certificate.document.result}
certificate.job.stale-minutes=${CERTIFICATE_JOB_STALE_MINUTES:10}
```

`application-docker.properties` 의 `validation.rabbitmq.result-queue=...` 줄 바로 아래에 같은 세 줄.

- [ ] **Step 4: 통과 확인**

Run: `cd apps/api && mvn -q -Dtest=CertificateJobTest test`
Expected: `Tests run: 2, Failures: 0`.

- [ ] **Step 5: 커밋**

```bash
git add apps/api/src/main/java/com/example/bitcomputer/entity/CertificateJob.java apps/api/src/main/java/com/example/bitcomputer/entity/CertificateJobStatus.java apps/api/src/main/java/com/example/bitcomputer/Repository/CertificateJobRepository.java apps/api/src/main/java/com/example/bitcomputer/config/CertificateRabbitConfig.java apps/api/src/main/resources/application.properties apps/api/src/main/resources/application-docker.properties apps/api/src/test/java/com/example/bitcomputer/entity/CertificateJobTest.java
git commit -m "feat(api): certificate_job 엔티티와 진단서 job 큐 설정을 추가한다"
```

---

### Task 2: CertificateJobService — 행 생성 · 발행 · 조회

**Files:**
- Create: `apps/api/src/main/java/com/example/bitcomputer/model/CertificateJobStartResponseDTO.java`
- Create: `apps/api/src/main/java/com/example/bitcomputer/model/CertificateJobDTO.java`
- Create: `apps/api/src/main/java/com/example/bitcomputer/serviceImpl/CertificateJobService.java`
- Test: `apps/api/src/test/java/com/example/bitcomputer/serviceImpl/CertificateJobServiceTest.java`

**Interfaces:**
- Consumes: Task 1 의 `CertificateJob`, `CertificateJobRepository`, `CertificateJobStatus`; 기존 `model/CertificateAgentRequest`.
- Produces:
  - `CertificateJobStartResponseDTO {String jobId; Integer historyId; CertificateJobStatus status}` (`@Data @Builder @JsonInclude(NON_NULL)`)
  - `CertificateJobDTO {String jobId; Integer historyId; CertificateJobStatus status; Map<String,Object> result; String lastError; LocalDateTime createdAt, startedAt, completedAt}`
  - `CertificateJobService.start(CertificateAgentRequest request, String username) -> CertificateJobStartResponseDTO`
  - `CertificateJobService.getForUser(String jobId, String username) -> CertificateJobDTO` (없거나 남의 것 → `EntityNotFoundException`)
  - `CertificateJobService.findLlmStatus(String jobId) -> Optional<String>` (DONE 행의 llm_status)

- [ ] **Step 1: 실패하는 테스트**

`apps/api/src/test/java/com/example/bitcomputer/serviceImpl/CertificateJobServiceTest.java`:

```java
package com.example.bitcomputer.serviceImpl;

import com.example.bitcomputer.Repository.CertificateJobRepository;
import com.example.bitcomputer.entity.CertificateJob;
import com.example.bitcomputer.entity.CertificateJobStatus;
import com.example.bitcomputer.model.CertificateAgentRequest;
import com.example.bitcomputer.model.CertificateJobDTO;
import com.example.bitcomputer.model.CertificateJobStartResponseDTO;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.persistence.EntityNotFoundException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.amqp.rabbit.core.RabbitTemplate;

import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class CertificateJobServiceTest {

    private CertificateJobRepository repository;
    private RabbitTemplate rabbitTemplate;
    private CertificateJobService service;

    @BeforeEach
    void setUp() {
        repository = mock(CertificateJobRepository.class);
        rabbitTemplate = mock(RabbitTemplate.class);
        when(repository.save(any())).thenAnswer(inv -> inv.getArgument(0));
        service = new CertificateJobService(repository, rabbitTemplate, new ObjectMapper(),
                "certificate.document.request");
    }

    private CertificateAgentRequest request(Integer historyId) {
        return CertificateAgentRequest.builder()
                .historyId(historyId)
                .certificateType("GENERAL")
                .patientName("홍길동")
                .patientAge(36)
                .patientGender("M")
                .entryDate("2026-09-04")
                .symptomDetail("기침")
                .diagnosisKind("최종 진단")
                .purpose("제출용")
                .diseases(List.of())
                .diagnoses(List.of())
                .build();
    }

    @Test
    void startSavesPendingRowAndPublishesPayload() {
        CertificateJobStartResponseDTO out = service.start(request(42), "doctor1");

        assertThat(out.getStatus()).isEqualTo(CertificateJobStatus.PENDING);
        assertThat(out.getHistoryId()).isEqualTo(42);
        assertThat(out.getJobId()).isNotBlank();

        ArgumentCaptor<CertificateJob> saved = ArgumentCaptor.forClass(CertificateJob.class);
        verify(repository).save(saved.capture());
        assertThat(saved.getValue().getRequestedBy()).isEqualTo("doctor1");
        assertThat(saved.getValue().getCertificateType()).isEqualTo("GENERAL");
        assertThat(saved.getValue().getRequestPayloadJson()).contains("\"history_id\":42");

        @SuppressWarnings("unchecked")
        ArgumentCaptor<Map<String, Object>> payload = ArgumentCaptor.forClass(Map.class);
        verify(rabbitTemplate).convertAndSend(eq("certificate.document.request"), payload.capture());
        assertThat(payload.getValue().get("jobId")).isEqualTo(out.getJobId());
        assertThat(payload.getValue().get("historyId")).isEqualTo(42);
        @SuppressWarnings("unchecked")
        Map<String, Object> req = (Map<String, Object>) payload.getValue().get("request");
        assertThat(req.get("certificate_type")).isEqualTo("GENERAL");
        assertThat(req.get("patient_name")).isEqualTo("홍길동");
    }

    @Test
    void startWithHistoryZeroStoresNullHistoryId() {
        CertificateJobStartResponseDTO out = service.start(request(0), "doctor1");
        assertThat(out.getHistoryId()).isNull();
    }

    @Test
    void getForUserReturnsResultWhenDone() {
        CertificateJob job = new CertificateJob();
        job.setJobId("j-1");
        job.setRequestedBy("doctor1");
        job.setHistoryId(42);
        job.setStatus(CertificateJobStatus.DONE);
        job.setMedicalCertificate("소견");
        job.setLlmStatus("real");
        job.setVerificationJson("{\"status\":\"passed\"}");
        when(repository.findByJobId("j-1")).thenReturn(Optional.of(job));

        CertificateJobDTO dto = service.getForUser("j-1", "doctor1");

        assertThat(dto.getStatus()).isEqualTo(CertificateJobStatus.DONE);
        assertThat(dto.getResult()).containsEntry("medicalCertificate", "소견");
        assertThat(dto.getResult()).containsEntry("llmStatus", "real");
        assertThat(dto.getResult()).containsEntry("verification", Map.of("status", "passed"));
    }

    @Test
    void getForUserHidesOtherUsersJob() {
        CertificateJob job = new CertificateJob();
        job.setJobId("j-1");
        job.setRequestedBy("doctor1");
        when(repository.findByJobId("j-1")).thenReturn(Optional.of(job));

        assertThatThrownBy(() -> service.getForUser("j-1", "nurse2"))
                .isInstanceOf(EntityNotFoundException.class);
    }

    @Test
    void getForUserPendingHasNoResult() {
        CertificateJob job = new CertificateJob();
        job.setJobId("j-1");
        job.setRequestedBy("doctor1");
        when(repository.findByJobId("j-1")).thenReturn(Optional.of(job));

        assertThat(service.getForUser("j-1", "doctor1").getResult()).isNull();
    }

    @Test
    void findLlmStatusOnlyForDoneJobs() {
        CertificateJob done = new CertificateJob();
        done.setJobId("d");
        done.setStatus(CertificateJobStatus.DONE);
        done.setLlmStatus("stub");
        CertificateJob failed = new CertificateJob();
        failed.setJobId("f");
        failed.setStatus(CertificateJobStatus.FAILED);
        failed.setLlmStatus("real");
        when(repository.findByJobId("d")).thenReturn(Optional.of(done));
        when(repository.findByJobId("f")).thenReturn(Optional.of(failed));
        when(repository.findByJobId("x")).thenReturn(Optional.empty());

        assertThat(service.findLlmStatus("d")).contains("stub");
        assertThat(service.findLlmStatus("f")).isEmpty();
        assertThat(service.findLlmStatus("x")).isEmpty();
        assertThat(service.findLlmStatus(null)).isEmpty();
    }
}
```

- [ ] **Step 2: 실패 확인**

Run: `cd apps/api && mvn -q -Dtest=CertificateJobServiceTest test`
Expected: 컴파일 실패 `cannot find symbol CertificateJobService`.

- [ ] **Step 3: 구현**

`model/CertificateJobStartResponseDTO.java`:

```java
package com.example.bitcomputer.model;

import com.example.bitcomputer.entity.CertificateJobStatus;
import com.fasterxml.jackson.annotation.JsonInclude;
import lombok.Builder;
import lombok.Data;

@Data
@Builder
@JsonInclude(JsonInclude.Include.NON_NULL)
public class CertificateJobStartResponseDTO {
    private String jobId;
    private Integer historyId;
    private CertificateJobStatus status;
}
```

`model/CertificateJobDTO.java`:

```java
package com.example.bitcomputer.model;

import com.example.bitcomputer.entity.CertificateJobStatus;
import com.fasterxml.jackson.annotation.JsonInclude;
import lombok.Builder;
import lombok.Data;

import java.time.LocalDateTime;
import java.util.Map;

@Data
@Builder
@JsonInclude(JsonInclude.Include.NON_NULL)
public class CertificateJobDTO {
    private String jobId;
    private Integer historyId;
    private CertificateJobStatus status;
    /** DONE 일 때만. {medicalCertificate, llmStatus, verification} */
    private Map<String, Object> result;
    private String lastError;
    private LocalDateTime createdAt;
    private LocalDateTime startedAt;
    private LocalDateTime completedAt;
}
```

`serviceImpl/CertificateJobService.java`:

```java
package com.example.bitcomputer.serviceImpl;

import com.example.bitcomputer.Repository.CertificateJobRepository;
import com.example.bitcomputer.entity.CertificateJob;
import com.example.bitcomputer.entity.CertificateJobStatus;
import com.example.bitcomputer.model.CertificateAgentRequest;
import com.example.bitcomputer.model.CertificateJobDTO;
import com.example.bitcomputer.model.CertificateJobStartResponseDTO;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.persistence.EntityNotFoundException;
import lombok.extern.slf4j.Slf4j;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * 진단서 생성 job 의 시작·조회. 결과 갱신은 {@link CertificateJobResultConsumer}.
 *
 * <p>큐에 싣는 페이로드의 {@code request} 는 {@link CertificateAgentRequest} 를
 * snake_case 로 직렬화한 맵이다 - certificate-api 의 {@code CertificateGenerateRequest}
 * 와 1:1 이라 워커가 그대로 파이썬 모델에 넣는다.
 */
@Slf4j
@Service
public class CertificateJobService {

    private final CertificateJobRepository repository;
    private final RabbitTemplate rabbitTemplate;
    private final ObjectMapper objectMapper;
    private final String requestQueue;

    public CertificateJobService(
            CertificateJobRepository repository,
            RabbitTemplate rabbitTemplate,
            ObjectMapper objectMapper,
            @Value("${certificate.rabbitmq.request-queue:certificate.document.request}") String requestQueue) {
        this.repository = repository;
        this.rabbitTemplate = rabbitTemplate;
        this.objectMapper = objectMapper;
        this.requestQueue = requestQueue;
    }

    public CertificateJobStartResponseDTO start(CertificateAgentRequest request, String username) {
        String jobId = UUID.randomUUID().toString();
        // generate-test 는 historyId 0 으로 온다. 진료 기록이 아니므로 null 로 남긴다.
        Integer historyId = request.getHistoryId() != null && request.getHistoryId() > 0
                ? request.getHistoryId() : null;
        Map<String, Object> requestMap = objectMapper.convertValue(request, new TypeReference<>() {});

        CertificateJob job = new CertificateJob();
        job.setJobId(jobId);
        job.setHistoryId(historyId);
        job.setRequestedBy(username);
        job.setCertificateType(request.getCertificateType());
        job.setDiagnosisKind(request.getDiagnosisKind());
        job.setPurpose(request.getPurpose());
        job.setStatus(CertificateJobStatus.PENDING);
        job.setRequestPayloadJson(toJson(requestMap));
        repository.save(job);

        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("jobId", jobId);
        payload.put("historyId", historyId);
        payload.put("request", requestMap);
        rabbitTemplate.convertAndSend(requestQueue, payload);
        log.info("진단서 job 발행 - jobId={} historyId={}", jobId, historyId);

        return CertificateJobStartResponseDTO.builder()
                .jobId(jobId)
                .historyId(historyId)
                .status(CertificateJobStatus.PENDING)
                .build();
    }

    /** 남의 job 은 존재 자체를 숨긴다 - 404. */
    public CertificateJobDTO getForUser(String jobId, String username) {
        CertificateJob job = repository.findByJobId(jobId)
                .filter(j -> j.getRequestedBy() != null && j.getRequestedBy().equals(username))
                .orElseThrow(() -> new EntityNotFoundException("CertificateJob not found: " + jobId));
        Map<String, Object> result = null;
        if (job.getStatus() == CertificateJobStatus.DONE) {
            result = new LinkedHashMap<>();
            result.put("medicalCertificate", job.getMedicalCertificate());
            result.put("llmStatus", job.getLlmStatus());
            result.put("verification", parseMap(job.getVerificationJson()));
        }
        return CertificateJobDTO.builder()
                .jobId(job.getJobId())
                .historyId(job.getHistoryId())
                .status(job.getStatus())
                .result(result)
                .lastError(job.getLastError())
                .createdAt(job.getCreatedAt())
                .startedAt(job.getStartedAt())
                .completedAt(job.getCompletedAt())
                .build();
    }

    /** 저장 시 llm_status 의 유일한 출처. DONE 이 아니면 비어 있다. */
    public Optional<String> findLlmStatus(String jobId) {
        if (jobId == null || jobId.isBlank()) return Optional.empty();
        return repository.findByJobId(jobId)
                .filter(j -> j.getStatus() == CertificateJobStatus.DONE)
                .map(CertificateJob::getLlmStatus);
    }

    private Map<String, Object> parseMap(String json) {
        if (json == null || json.isBlank()) return null;
        try {
            return objectMapper.readValue(json, new TypeReference<>() {});
        } catch (JsonProcessingException e) {
            return Map.of("raw", json);
        }
    }

    private String toJson(Object value) {
        try {
            return objectMapper.writeValueAsString(value);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("certificate job 직렬화 실패", e);
        }
    }
}
```

- [ ] **Step 4: 통과 확인**

Run: `cd apps/api && mvn -q -Dtest=CertificateJobServiceTest test`
Expected: `Tests run: 6, Failures: 0`.

- [ ] **Step 5: 커밋**

```bash
git add apps/api/src/main/java/com/example/bitcomputer/model/CertificateJobStartResponseDTO.java apps/api/src/main/java/com/example/bitcomputer/model/CertificateJobDTO.java apps/api/src/main/java/com/example/bitcomputer/serviceImpl/CertificateJobService.java apps/api/src/test/java/com/example/bitcomputer/serviceImpl/CertificateJobServiceTest.java
git commit -m "feat(api): 진단서 job 시작·조회 서비스를 추가한다"
```

---

### Task 3: AgentDocumentService — generate 를 job 시작으로, save 는 job 의 llm_status 를 쓴다

**Files:**
- Modify: `apps/api/src/main/java/com/example/bitcomputer/service/AgentDocumentService.java`
- Modify: `apps/api/src/main/java/com/example/bitcomputer/serviceImpl/AgentDocumentServiceImpl.java`
- Modify (rewrite): `apps/api/src/test/java/com/example/bitcomputer/serviceImpl/AgentDocumentServiceImplCertificateTest.java`

**Interfaces:**
- Consumes: Task 2 `CertificateJobService.start`, `findLlmStatus`.
- Produces:
  - `AgentDocumentService.generateCertificate(Integer historyId, String certificateType, String diagnosisKind, String purpose, String username) -> CertificateJobStartResponseDTO`
  - `AgentDocumentService.generateTestCertificate(String diseaseCode, String prescriptionCode, String prescriptionName, String certificateType, String diagnosisKind, String purpose, String username) -> CertificateJobStartResponseDTO`
  - `AgentDocumentService.saveCertificate(Integer historyId, MultipartFile pdfFile, boolean agentUsed, String originalMedicalCertificate, String savedMedicalCertificate, String feedbackType, String certificateJobId)`
  - `static String AgentDocumentServiceImpl.buildDefaultCertificateTemplate(CertificateAgentRequest)` (package-private, Task 4 컨슈머가 쓴다)
  - 생성자: `AgentDocumentServiceImpl(HistoryRepository, PatientRepository, EmployeeRepository, DeptRepository, HistoryDiseaseRepository, HistoryDiagnoseRepository, MedicalCertificateRepository, CertificateJobService, AiFeatures)` — `JwtTokenProvider`, `CertificateAgentClient` 제거.

- [ ] **Step 1: 테스트 파일 재작성**

`apps/api/src/test/java/com/example/bitcomputer/serviceImpl/AgentDocumentServiceImplCertificateTest.java` 전체 교체:

```java
package com.example.bitcomputer.serviceImpl;

import com.example.bitcomputer.Repository.EmployeeRepository;
import com.example.bitcomputer.Repository.HistoryDiagnoseRepository;
import com.example.bitcomputer.Repository.HistoryDiseaseRepository;
import com.example.bitcomputer.Repository.HistoryRepository;
import com.example.bitcomputer.Repository.MedicalCertificateRepository;
import com.example.bitcomputer.Repository.PatientRepository;
import com.example.bitcomputer.config.AiFeatures;
import com.example.bitcomputer.entity.CertificateJobStatus;
import com.example.bitcomputer.entity.History;
import com.example.bitcomputer.entity.MedicalCertificateRecord;
import com.example.bitcomputer.entity.Patient;
import com.example.bitcomputer.model.CertificateAgentRequest;
import com.example.bitcomputer.model.CertificateJobStartResponseDTO;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.Collections;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * generateCertificate / generateTestCertificate 가 요청을 조립해 job 을 시작하는지,
 * saveCertificate 가 llmStatus 를 job 행에서만 가져오는지 검증한다.
 * 스프링 컨텍스트 없이 생성자 주입만으로 세운다.
 */
class AgentDocumentServiceImplCertificateTest {

    private static final int HISTORY_ID = 42;

    private HistoryRepository historyRepository;
    private PatientRepository patientRepository;
    private EmployeeRepository employeeRepository;
    private HistoryDiseaseRepository historyDiseaseRepository;
    private HistoryDiagnoseRepository historyDiagnoseRepository;
    private MedicalCertificateRepository medicalCertificateRepository;
    private CertificateJobService certificateJobService;

    private AgentDocumentServiceImpl newService() {
        historyRepository = mock(HistoryRepository.class);
        patientRepository = mock(PatientRepository.class);
        employeeRepository = mock(EmployeeRepository.class);
        historyDiseaseRepository = mock(HistoryDiseaseRepository.class);
        historyDiagnoseRepository = mock(HistoryDiagnoseRepository.class);
        medicalCertificateRepository = mock(MedicalCertificateRepository.class);
        certificateJobService = mock(CertificateJobService.class);

        History history = new History();
        history.setId(HISTORY_ID);
        history.setPatientId(1);
        history.setEmployeeId(1);
        history.setDeptId(1);
        history.setEntryDate(LocalDateTime.now());
        history.setSymptomDetail("기침, 발열");

        Patient patient = new Patient();
        patient.setId(1);
        patient.setName("홍길동");
        patient.setBirth(LocalDate.of(1990, 1, 1));
        patient.setGender("M");

        when(historyRepository.findById(HISTORY_ID)).thenReturn(Optional.of(history));
        when(patientRepository.findById(1)).thenReturn(Optional.of(patient));
        when(historyDiseaseRepository.findByHistoryId(HISTORY_ID)).thenReturn(Collections.emptyList());
        when(historyDiagnoseRepository.findByHistoryId(HISTORY_ID)).thenReturn(Collections.emptyList());
        when(certificateJobService.start(any(), any())).thenAnswer(inv -> {
            CertificateAgentRequest req = inv.getArgument(0);
            return CertificateJobStartResponseDTO.builder()
                    .jobId("job-1")
                    .historyId(req.getHistoryId() > 0 ? req.getHistoryId() : null)
                    .status(CertificateJobStatus.PENDING)
                    .build();
        });

        return new AgentDocumentServiceImpl(
                historyRepository, patientRepository, employeeRepository, null,
                historyDiseaseRepository, historyDiagnoseRepository, medicalCertificateRepository,
                certificateJobService, AiFeatures.forTest(true));
    }

    @Nested
    @DisplayName("generateCertificate")
    class GenerateCertificate {

        @Test
        @DisplayName("진료 기록으로 요청을 조립해 job 을 시작하고 PENDING 을 돌려준다")
        void startsJobWithAssembledRequest() {
            AgentDocumentServiceImpl service = newService();

            CertificateJobStartResponseDTO out =
                    service.generateCertificate(HISTORY_ID, "military", "FINAL", " 제출용 ", "doctor1");

            assertThat(out.getJobId()).isEqualTo("job-1");
            assertThat(out.getStatus()).isEqualTo(CertificateJobStatus.PENDING);
            ArgumentCaptor<CertificateAgentRequest> req = ArgumentCaptor.forClass(CertificateAgentRequest.class);
            verify(certificateJobService).start(req.capture(), eq("doctor1"));
            assertThat(req.getValue().getHistoryId()).isEqualTo(HISTORY_ID);
            assertThat(req.getValue().getCertificateType()).isEqualTo("MILITARY");
            assertThat(req.getValue().getDiagnosisKind()).isEqualTo("최종 진단");
            assertThat(req.getValue().getPurpose()).isEqualTo("제출용");
            assertThat(req.getValue().getPatientName()).isEqualTo("홍길동");
        }

        @Test
        @DisplayName("AI 가 꺼져 있으면 job 을 시작하지 않는다")
        void aiDisabledDoesNotStart() {
            newService();
            AgentDocumentServiceImpl service = new AgentDocumentServiceImpl(
                    historyRepository, patientRepository, employeeRepository, null,
                    historyDiseaseRepository, historyDiagnoseRepository, medicalCertificateRepository,
                    certificateJobService, AiFeatures.forTest(false));

            assertThatThrownBy(() -> service.generateCertificate(HISTORY_ID, "GENERAL", "FINAL", "", "doctor1"))
                    .isInstanceOf(RuntimeException.class);
            verify(certificateJobService, org.mockito.Mockito.never()).start(any(), any());
        }
    }

    @Nested
    @DisplayName("generateTestCertificate")
    class GenerateTestCertificate {

        @Test
        @DisplayName("historyId 0 으로 요청을 조립한다")
        void startsJobWithHistoryZero() {
            AgentDocumentServiceImpl service = newService();

            CertificateJobStartResponseDTO out = service.generateTestCertificate(
                    "J00", "P1", "타이레놀", "GENERAL", "CLINICAL_ESTIMATE", "", "doctor1");

            assertThat(out.getHistoryId()).isNull();
            ArgumentCaptor<CertificateAgentRequest> req = ArgumentCaptor.forClass(CertificateAgentRequest.class);
            verify(certificateJobService).start(req.capture(), eq("doctor1"));
            assertThat(req.getValue().getHistoryId()).isEqualTo(0);
            assertThat(req.getValue().getDiagnosisKind()).isEqualTo("임상적 추정");
            assertThat(req.getValue().getDiagnoses()).hasSize(1);
        }

        @Test
        @DisplayName("필수 입력이 비면 IllegalArgumentException")
        void blankInputRejected() {
            AgentDocumentServiceImpl service = newService();
            assertThatThrownBy(() -> service.generateTestCertificate(
                    " ", "P1", "타이레놀", "GENERAL", "FINAL", "", "doctor1"))
                    .isInstanceOf(IllegalArgumentException.class);
        }
    }

    @Nested
    @DisplayName("saveCertificate")
    class SaveCertificate {

        @Test
        @DisplayName("agentUsed 이고 job 이 DONE 이면 job 의 llmStatus 를 저장한다")
        void savesLlmStatusFromJob() {
            AgentDocumentServiceImpl service = newService();
            when(certificateJobService.findLlmStatus("job-1")).thenReturn(Optional.of("stub"));

            service.saveCertificate(HISTORY_ID, null, true, "원문", "저장문", "APPROVE", "job-1");

            ArgumentCaptor<MedicalCertificateRecord> rec = ArgumentCaptor.forClass(MedicalCertificateRecord.class);
            verify(medicalCertificateRepository).save(rec.capture());
            assertThat(rec.getValue().getLlmStatus()).isEqualTo("stub");
            assertThat(rec.getValue().isAgentUsed()).isTrue();
        }

        @Test
        @DisplayName("agentUsed 인데 job 이 없거나 DONE 이 아니면 fallback 으로 저장한다")
        void missingJobFallsBack() {
            AgentDocumentServiceImpl service = newService();
            when(certificateJobService.findLlmStatus(any())).thenReturn(Optional.empty());

            service.saveCertificate(HISTORY_ID, null, true, "원문", "저장문", "APPROVE", "job-x");

            ArgumentCaptor<MedicalCertificateRecord> rec = ArgumentCaptor.forClass(MedicalCertificateRecord.class);
            verify(medicalCertificateRepository).save(rec.capture());
            assertThat(rec.getValue().getLlmStatus()).isEqualTo("fallback");
        }

        @Test
        @DisplayName("agentUsed 가 아니면 llmStatus 는 null 이고 job 을 조회하지 않는다")
        void notAgentUsedStoresNull() {
            AgentDocumentServiceImpl service = newService();

            service.saveCertificate(HISTORY_ID, null, false, "", "저장문", "NONE", "job-1");

            ArgumentCaptor<MedicalCertificateRecord> rec = ArgumentCaptor.forClass(MedicalCertificateRecord.class);
            verify(medicalCertificateRepository).save(rec.capture());
            assertThat(rec.getValue().getLlmStatus()).isNull();
            verify(certificateJobService, org.mockito.Mockito.never()).findLlmStatus(any());
        }
    }

    @Test
    @DisplayName("기본 템플릿은 처방명을 포함한다 (컨슈머가 빈 소견에 쓴다)")
    void defaultTemplateMentionsPrescriptions() {
        CertificateAgentRequest req = CertificateAgentRequest.builder()
                .diagnosisKind("최종 진단")
                .symptomDetail("기침")
                .diagnoses(java.util.List.of(CertificateAgentRequest.DiagnoseInfo.builder()
                        .code("P1").name("타이레놀").dose(1).time(1).days(1).build()))
                .build();
        String text = AgentDocumentServiceImpl.buildDefaultCertificateTemplate(req);
        assertThat(text).contains("타이레놀").contains("보존적 치료와 증상 조절을 위한 약물치료를 시행하였습니다.");
    }
}
```

`MedicalCertificateRecord` 의 `agentUsed` getter 이름이 `isAgentUsed()` 가 아니면(Lombok `@Data` 에 `boolean agentUsed` 면 `isAgentUsed`) 실제 이름에 맞춘다: `grep -n "agentUsed" apps/api/src/main/java/com/example/bitcomputer/entity/MedicalCertificateRecord.java`.

- [ ] **Step 2: 실패 확인**

Run: `cd apps/api && mvn -q -Dtest=AgentDocumentServiceImplCertificateTest test`
Expected: 컴파일 실패 (생성자 시그니처 · 반환 타입 불일치).

- [ ] **Step 3: 인터페이스 수정**

`service/AgentDocumentService.java` — import 에 `CertificateJobStartResponseDTO` 추가하고 `GenerateCertificateResponseDTO` import 제거. 세 메서드를 다음으로 교체:

```java
    /**
     * AI 에이전트 진단서 생성 job 시작. 결과는 GET /api/certificate-jobs/{jobId} 로 폴링한다.
     */
    CertificateJobStartResponseDTO generateCertificate(
            Integer historyId,
            String certificateType,
            String diagnosisKind,
            String purpose,
            String username
    );

    /**
     * 프론트 성능검사용(엑셀 행 기반) 진단서 생성 job 시작
     */
    CertificateJobStartResponseDTO generateTestCertificate(
            String diseaseCode,
            String prescriptionCode,
            String prescriptionName,
            String certificateType,
            String diagnosisKind,
            String purpose,
            String username
    );

    /**
     * 진단서 저장 (PDF 파일 + 메타데이터). certificateJobId 가 DONE 인 job 이면
     * 그 llmStatus 를 함께 남긴다.
     */
    void saveCertificate(
            Integer historyId,
            MultipartFile pdfFile,
            boolean agentUsed,
            String originalMedicalCertificate,
            String savedMedicalCertificate,
            String feedbackType,
            String certificateJobId
    );
```

- [ ] **Step 4: 구현 수정 (`AgentDocumentServiceImpl.java`)**

1. 필드·생성자: `JwtTokenProvider jwtTokenProvider`, `CertificateAgentClient certificateAgentClient`, `lastAgentLlmStatusByHistoryId` 필드와 그 javadoc 을 지우고 `private final CertificateJobService certificateJobService;` 를 추가. 생성자 파라미터를 `(HistoryRepository, PatientRepository, EmployeeRepository, DeptRepository, HistoryDiseaseRepository, HistoryDiagnoseRepository, MedicalCertificateRepository, CertificateJobService, AiFeatures)` 로. 안 쓰는 import(`JwtTokenProvider`, `CertificateAgentResponse`, `GenerateCertificateResponseDTO`, `Role`, `Employee`, `ConcurrentHashMap`, `Optional` 등) 정리 — `Optional` 은 여전히 쓰이면 남긴다.

2. `generateCertificate`: `CertificateAgentRequest agentRequest = ...build();` 까지 그대로 두고, 그 아래(`Optional<CertificateAgentResponse> agentResponse = ...` 부터 `return buildGenerateResponse(...)` 까지)를 다음으로 교체:

```java
        return certificateJobService.start(agentRequest, username);
```

반환 타입을 `CertificateJobStartResponseDTO` 로.

3. `generateTestCertificate`: 같은 방식. `agentRequest` 조립 뒤 전부를 `return certificateJobService.start(agentRequest, username);` 로. 반환 타입 변경.

4. `rememberLlmStatusForSave`, `buildGenerateResponse` 메서드 삭제.

5. `saveCertificate` 시그니처에 `String certificateJobId` 를 마지막 인자로 추가하고, `String llmStatus = agentUsed ? lastAgentLlmStatusByHistoryId.remove(historyId) : null;` 와 그 위 주석을 다음으로 교체:

```java
        // llmStatus 는 저장 요청 파라미터가 아니라 job 행에서 가져온다(agentUsed 는
        // 브라우저가 보내는 값이라 위조될 수 있다). agentUsed 인데 대응하는 DONE job 이
        // 없으면 "검증 안 됨" 이므로 fallback - real 로 기본값 처리하지 않는다.
        String llmStatus = agentUsed
                ? certificateJobService.findLlmStatus(certificateJobId).orElse("fallback")
                : null;
```

6. `private String buildDefaultCertificateTemplate(CertificateAgentRequest req)` 를 `static String buildDefaultCertificateTemplate(CertificateAgentRequest req)` (package-private static) 로.

- [ ] **Step 5: 컨트롤러 임시 컴파일 맞춤**

Task 5 에서 다시 고치지만 지금 컴파일이 되어야 한다. `controller/AgentDocumentController.java`:
- `generateCertificate` 안의 `GenerateCertificateResponseDTO response =` → `CertificateJobStartResponseDTO response =`, `generateCertificateTest` 도 동일. import 추가 `com.example.bitcomputer.model.CertificateJobStartResponseDTO`.
- `saveCertificate` 의 서비스 호출에 마지막 인자 `null` 추가: `originalMedicalCertificate, savedMedicalCertificate, feedbackType, null);`

- [ ] **Step 6: 통과 확인**

Run: `cd apps/api && mvn -q -Dtest=AgentDocumentServiceImplCertificateTest,CertificateLlmStatusTest test`
Expected: 전부 PASS. `CertificateLlmStatusTest` 는 `resolveCertificateLlmStatus` 가 그대로라 그대로 통과해야 한다.

Run: `cd apps/api && mvn -q -DskipTests compile`
Expected: 성공.

- [ ] **Step 7: 커밋**

```bash
git add apps/api/src/main/java/com/example/bitcomputer/service/AgentDocumentService.java apps/api/src/main/java/com/example/bitcomputer/serviceImpl/AgentDocumentServiceImpl.java apps/api/src/main/java/com/example/bitcomputer/controller/AgentDocumentController.java apps/api/src/test/java/com/example/bitcomputer/serviceImpl/AgentDocumentServiceImplCertificateTest.java
git commit -m "feat(api): 진단서 생성을 job 시작으로 바꾸고 저장 시 llmStatus 를 job 행에서 읽는다"
```

---

### Task 4: 결과 큐 컨슈머

**Files:**
- Create: `apps/api/src/main/java/com/example/bitcomputer/serviceImpl/CertificateJobResultConsumer.java`
- Test: `apps/api/src/test/java/com/example/bitcomputer/serviceImpl/CertificateJobResultConsumerTest.java`

**Interfaces:**
- Consumes: Task 1 `CertificateJobRepository`, Task 3 `AgentDocumentServiceImpl.buildDefaultCertificateTemplate(CertificateAgentRequest)`, `AgentDocumentServiceImpl.resolveCertificateLlmStatus(String, boolean)`.
- Produces: `CertificateJobResultConsumer.consume(Map<String,Object> message)` — `@RabbitListener(queues = "${certificate.rabbitmq.result-queue:certificate.document.result}")`.

- [ ] **Step 1: 실패하는 테스트**

```java
package com.example.bitcomputer.serviceImpl;

import com.example.bitcomputer.Repository.CertificateJobRepository;
import com.example.bitcomputer.entity.CertificateJob;
import com.example.bitcomputer.entity.CertificateJobStatus;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.LocalDateTime;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class CertificateJobResultConsumerTest {

    private CertificateJobRepository repository;
    private CertificateJobResultConsumer consumer;
    private CertificateJob job;

    @BeforeEach
    void setUp() {
        repository = mock(CertificateJobRepository.class);
        consumer = new CertificateJobResultConsumer(repository, new ObjectMapper());
        job = new CertificateJob();
        job.setJobId("j-1");
        job.setRequestedBy("doctor1");
        job.setStatus(CertificateJobStatus.PENDING);
        job.setRequestPayloadJson("{\"history_id\":42,\"diagnosis_kind\":\"최종 진단\",\"symptom_detail\":\"기침\","
                + "\"diagnoses\":[{\"code\":\"P1\",\"name\":\"타이레놀\",\"dose\":1,\"time\":1,\"days\":1}]}");
        when(repository.findByJobId("j-1")).thenReturn(Optional.of(job));
        when(repository.save(any())).thenAnswer(inv -> inv.getArgument(0));
    }

    private Map<String, Object> msg(String status) {
        Map<String, Object> m = new HashMap<>();
        m.put("jobId", "j-1");
        m.put("status", status);
        return m;
    }

    @Test
    void runningSetsStartedAt() {
        consumer.consume(msg("RUNNING"));
        assertThat(job.getStatus()).isEqualTo(CertificateJobStatus.RUNNING);
        assertThat(job.getStartedAt()).isNotNull();
    }

    @Test
    void doneStoresTextStatusAndVerification() {
        Map<String, Object> m = msg("DONE");
        m.put("result", Map.of("medicalCertificate", "소견", "llmStatus", "real",
                "verification", Map.of("status", "passed")));
        consumer.consume(m);
        assertThat(job.getStatus()).isEqualTo(CertificateJobStatus.DONE);
        assertThat(job.getMedicalCertificate()).isEqualTo("소견");
        assertThat(job.getLlmStatus()).isEqualTo("real");
        assertThat(job.getVerificationJson()).contains("passed");
        assertThat(job.getCompletedAt()).isNotNull();
        assertThat(job.getLastError()).isNull();
    }

    @Test
    void doneWithBlankTextFallsBackToTemplate() {
        Map<String, Object> m = msg("DONE");
        m.put("result", Map.of("medicalCertificate", "   ", "llmStatus", "real",
                "verification", Map.of("status", "passed")));
        consumer.consume(m);
        assertThat(job.getStatus()).isEqualTo(CertificateJobStatus.DONE);
        assertThat(job.getLlmStatus()).isEqualTo("fallback");
        assertThat(job.getMedicalCertificate()).contains("타이레놀");
        assertThat(job.getVerificationJson()).isNull();
    }

    @Test
    void doneWithoutResultIsFailed() {
        consumer.consume(msg("DONE"));
        assertThat(job.getStatus()).isEqualTo(CertificateJobStatus.FAILED);
        assertThat(job.getLastError()).isNotBlank();
    }

    @Test
    void failedStoresError() {
        Map<String, Object> m = msg("FAILED");
        m.put("error", "gateway timeout");
        consumer.consume(m);
        assertThat(job.getStatus()).isEqualTo(CertificateJobStatus.FAILED);
        assertThat(job.getLastError()).isEqualTo("gateway timeout");
        assertThat(job.getCompletedAt()).isNotNull();
    }

    @Test
    void lateRunningAfterDoneIsIgnored() {
        job.setStatus(CertificateJobStatus.DONE);
        job.setCompletedAt(LocalDateTime.now());
        consumer.consume(msg("RUNNING"));
        assertThat(job.getStatus()).isEqualTo(CertificateJobStatus.DONE);
        verify(repository, never()).save(any());
    }

    @Test
    void unknownJobIsIgnored() {
        when(repository.findByJobId("nope")).thenReturn(Optional.empty());
        Map<String, Object> m = msg("DONE");
        m.put("jobId", "nope");
        consumer.consume(m);
        verify(repository, never()).save(any());
    }
}
```

- [ ] **Step 2: 실패 확인**

Run: `cd apps/api && mvn -q -Dtest=CertificateJobResultConsumerTest test`
Expected: 컴파일 실패.

- [ ] **Step 3: 구현**

```java
package com.example.bitcomputer.serviceImpl;

import com.example.bitcomputer.Repository.CertificateJobRepository;
import com.example.bitcomputer.entity.CertificateJob;
import com.example.bitcomputer.entity.CertificateJobStatus;
import com.example.bitcomputer.model.CertificateAgentRequest;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.amqp.rabbit.annotation.RabbitListener;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.Map;
import java.util.Optional;

/**
 * certificate.document.result 큐 소비. {@link ValidationJobResultConsumer} 와 같은 계약:
 * RUNNING → started_at, DONE → 결과, FAILED → last_error.
 *
 * <p>동기 시절의 규칙을 그대로 지킨다 - 소견이 비면 기본 템플릿 + fallback, 그리고
 * 검증기가 본 적 없는 템플릿 문장에는 verification 을 붙이지 않는다.
 */
@Slf4j
@ConditionalOnProperty(name = "features.ai.enabled", havingValue = "true", matchIfMissing = true)
@Service
public class CertificateJobResultConsumer {
    private static final ZoneId SEOUL_ZONE = ZoneId.of("Asia/Seoul");

    private final CertificateJobRepository repository;
    private final ObjectMapper objectMapper;

    public CertificateJobResultConsumer(CertificateJobRepository repository, ObjectMapper objectMapper) {
        this.repository = repository;
        this.objectMapper = objectMapper.copy()
                .configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);
    }

    @RabbitListener(queues = "${certificate.rabbitmq.result-queue:certificate.document.result}")
    public void consume(Map<String, Object> message) {
        String jobId = String.valueOf(message.get("jobId"));
        Optional<CertificateJob> found = repository.findByJobId(jobId);
        if (found.isEmpty()) {
            log.warn("모르는 진단서 job 결과 - jobId={}", jobId);
            return;
        }
        CertificateJob job = found.get();
        String status = String.valueOf(message.getOrDefault("status", ""));
        boolean terminal = job.getStatus() == CertificateJobStatus.DONE
                || job.getStatus() == CertificateJobStatus.FAILED;

        if ("RUNNING".equals(status)) {
            if (terminal) return; // 순서 역전. 이미 끝난 job 을 되돌리지 않는다
            job.setStatus(CertificateJobStatus.RUNNING);
            job.setStartedAt(LocalDateTime.now(SEOUL_ZONE));
            repository.save(job);
            return;
        }
        if ("FAILED".equals(status)) {
            job.setStatus(CertificateJobStatus.FAILED);
            job.setLastError(String.valueOf(message.getOrDefault("error", "certificate worker failed")));
            job.setCompletedAt(LocalDateTime.now(SEOUL_ZONE));
            repository.save(job);
            return;
        }

        @SuppressWarnings("unchecked")
        Map<String, Object> result = (Map<String, Object>) message.get("result");
        if (result == null) {
            job.setStatus(CertificateJobStatus.FAILED);
            job.setLastError("certificate result payload is empty");
            job.setCompletedAt(LocalDateTime.now(SEOUL_ZONE));
            repository.save(job);
            return;
        }

        Object textObj = result.get("medicalCertificate");
        String agentText = textObj instanceof String s && !s.isBlank() ? s : null;
        boolean agentTextUsed = agentText != null;
        String upstreamStatus = result.get("llmStatus") instanceof String s ? s : null;

        String medicalCertificate = agentTextUsed
                ? agentText
                : AgentDocumentServiceImpl.buildDefaultCertificateTemplate(parseRequest(job.getRequestPayloadJson()));
        String llmStatus = AgentDocumentServiceImpl.resolveCertificateLlmStatus(upstreamStatus, agentTextUsed);
        String verificationJson = agentTextUsed && result.get("verification") != null
                ? toJson(result.get("verification")) : null;

        job.setStatus(CertificateJobStatus.DONE);
        job.setMedicalCertificate(medicalCertificate);
        job.setLlmStatus(llmStatus);
        job.setVerificationJson(verificationJson);
        job.setLastError(null);
        job.setCompletedAt(LocalDateTime.now(SEOUL_ZONE));
        repository.save(job);
        log.info("진단서 job 완료 - jobId={} llmStatus={}", jobId, llmStatus);
    }

    private CertificateAgentRequest parseRequest(String json) {
        if (json == null || json.isBlank()) return CertificateAgentRequest.builder().build();
        try {
            return objectMapper.readValue(json, CertificateAgentRequest.class);
        } catch (JsonProcessingException e) {
            log.warn("certificate job 요청 페이로드 파싱 실패, 빈 요청으로 템플릿 생성", e);
            return CertificateAgentRequest.builder().build();
        }
    }

    private String toJson(Object value) {
        try {
            return objectMapper.writeValueAsString(value);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("certificate verification 직렬화 실패", e);
        }
    }
}
```

`buildDefaultCertificateTemplate` 이 `req.getDiagnosisKind()` 등에서 null 을 받아도 동작하는지 확인: 기존 구현은 `"임상적 추정".equals(req.getDiagnosisKind())` 와 null 체크가 있으므로 안전하다.

- [ ] **Step 4: 통과 확인**

Run: `cd apps/api && mvn -q -Dtest=CertificateJobResultConsumerTest test`
Expected: `Tests run: 7, Failures: 0`.

- [ ] **Step 5: 커밋**

```bash
git add apps/api/src/main/java/com/example/bitcomputer/serviceImpl/CertificateJobResultConsumer.java apps/api/src/test/java/com/example/bitcomputer/serviceImpl/CertificateJobResultConsumerTest.java
git commit -m "feat(api): 진단서 job 결과 큐 컨슈머를 추가한다"
```

---

### Task 5: 컨트롤러 — 202 시작 · 폴링 · save 의 certificateJobId

**Files:**
- Modify: `apps/api/src/main/java/com/example/bitcomputer/controller/AgentDocumentController.java`
- Create: `apps/api/src/main/java/com/example/bitcomputer/controller/CertificateJobController.java`
- Test: `apps/api/src/test/java/com/example/bitcomputer/controller/CertificateJobControllerTest.java`
- Test: `apps/api/src/test/java/com/example/bitcomputer/controller/AgentDocumentControllerGenerateTest.java`

**Interfaces:**
- Consumes: Task 2 `CertificateJobService.getForUser`, Task 3 서비스 시그니처.
- Produces: `POST /api/agent/document/generate` · `/generate-test` → 202 `CertificateJobStartResponseDTO`; `GET /api/certificate-jobs/{jobId}` → 200 `CertificateJobDTO` / 404; `POST /save` multipart 필드 `certificateJobId`(선택).

- [ ] **Step 1: 실패하는 테스트**

`controller/CertificateJobControllerTest.java`:

```java
package com.example.bitcomputer.controller;

import com.example.bitcomputer.entity.CertificateJobStatus;
import com.example.bitcomputer.model.CertificateJobDTO;
import com.example.bitcomputer.serviceImpl.CertificateJobService;
import jakarta.persistence.EntityNotFoundException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class CertificateJobControllerTest {

    private CertificateJobService service;
    private CertificateJobController controller;

    @BeforeEach
    void setUp() {
        service = mock(CertificateJobService.class);
        controller = new CertificateJobController(service);
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken("doctor1", null, List.of()));
    }

    @AfterEach
    void tearDown() {
        SecurityContextHolder.clearContext();
    }

    @Test
    void returnsJobForCurrentUser() {
        when(service.getForUser("j-1", "doctor1")).thenReturn(
                CertificateJobDTO.builder().jobId("j-1").status(CertificateJobStatus.PENDING).build());

        ResponseEntity<?> res = controller.getJob("j-1");

        assertThat(res.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(((CertificateJobDTO) res.getBody()).getJobId()).isEqualTo("j-1");
    }

    @Test
    void notFoundIs404() {
        when(service.getForUser("j-x", "doctor1")).thenThrow(new EntityNotFoundException("no"));
        assertThat(controller.getJob("j-x").getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
    }

    @Test
    void unauthenticatedIs401() {
        SecurityContextHolder.clearContext();
        assertThat(controller.getJob("j-1").getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
    }
}
```

`controller/AgentDocumentControllerGenerateTest.java`:

```java
package com.example.bitcomputer.controller;

import com.example.bitcomputer.entity.CertificateJobStatus;
import com.example.bitcomputer.jwt.JwtTokenProvider;
import com.example.bitcomputer.model.CertificateJobStartResponseDTO;
import com.example.bitcomputer.model.GenerateCertificateRequestDTO;
import com.example.bitcomputer.service.AgentDocumentService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class AgentDocumentControllerGenerateTest {

    private AgentDocumentService service;
    private AgentDocumentController controller;

    @BeforeEach
    void setUp() {
        service = mock(AgentDocumentService.class);
        controller = new AgentDocumentController(service, mock(JwtTokenProvider.class));
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken("doctor1", null, List.of()));
    }

    @AfterEach
    void tearDown() {
        SecurityContextHolder.clearContext();
    }

    @Test
    void generateReturns202WithJob() {
        when(service.generateCertificate(eq(42), any(), any(), any(), eq("doctor1"))).thenReturn(
                CertificateJobStartResponseDTO.builder().jobId("j-1").historyId(42)
                        .status(CertificateJobStatus.PENDING).build());
        GenerateCertificateRequestDTO req = new GenerateCertificateRequestDTO();
        req.setHistoryId(42);
        req.setCertificateType("GENERAL");

        ResponseEntity<?> res = controller.generateCertificate(req);

        assertThat(res.getStatusCode()).isEqualTo(HttpStatus.ACCEPTED);
        assertThat(((CertificateJobStartResponseDTO) res.getBody()).getJobId()).isEqualTo("j-1");
    }

    @Test
    void savePassesCertificateJobIdThrough() {
        ResponseEntity<?> res = controller.saveCertificate(42, null, true, "원문", "저장문", "APPROVE", "j-1");
        assertThat(res.getStatusCode()).isEqualTo(HttpStatus.OK);
        verify(service).saveCertificate(42, null, true, "원문", "저장문", "APPROVE", "j-1");
    }
}
```

- [ ] **Step 2: 실패 확인**

Run: `cd apps/api && mvn -q -Dtest=CertificateJobControllerTest,AgentDocumentControllerGenerateTest test`
Expected: 컴파일 실패 (`CertificateJobController` 없음, `saveCertificate` 인자 수).

- [ ] **Step 3: 구현**

`controller/CertificateJobController.java`:

```java
package com.example.bitcomputer.controller;

import com.example.bitcomputer.model.CertificateJobDTO;
import com.example.bitcomputer.service.AuditService;
import com.example.bitcomputer.serviceImpl.CertificateJobService;
import jakarta.persistence.EntityNotFoundException;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

/** 진단서 job 폴링. 본인이 시작한 job 만 보인다. */
@RestController
@RequestMapping("/api/certificate-jobs")
public class CertificateJobController {

    private final CertificateJobService certificateJobService;

    public CertificateJobController(CertificateJobService certificateJobService) {
        this.certificateJobService = certificateJobService;
    }

    @GetMapping("/{jobId}")
    public ResponseEntity<?> getJob(@PathVariable String jobId) {
        Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
        if (authentication == null) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).body(Map.of("error", "인증 정보가 없습니다."));
        }
        String username = AuditService.resolveActorUsername(authentication);
        try {
            CertificateJobDTO dto = certificateJobService.getForUser(jobId, username);
            return ResponseEntity.ok(dto);
        } catch (EntityNotFoundException e) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND).body(Map.of("error", e.getMessage()));
        }
    }
}
```

`controller/AgentDocumentController.java`:
- `generateCertificate`: `return ResponseEntity.ok(response);` → `return ResponseEntity.status(HttpStatus.ACCEPTED).body(response);`. javadoc 에 "202 + jobId. 결과는 GET /api/certificate-jobs/{jobId}" 한 줄.
- `generateCertificateTest`: 동일하게 202.
- `saveCertificate` 파라미터 끝에 `@RequestParam(value = "certificateJobId", required = false) String certificateJobId` 추가, 서비스 호출 마지막 인자를 `null` → `certificateJobId`.
- 안 쓰는 import `GenerateCertificateResponseDTO` 제거.

`@Audited` 애스펙트가 응답 상태를 검사하는지 확인: `grep -rn "getStatusCode\|HttpStatus" apps/api/src/main/java/com/example/bitcomputer/config/*Aspect* apps/api/src/main/java/com/example/bitcomputer/annotation/` — 200 만 성공으로 보는 코드가 있으면 `is2xxSuccessful()` 로 바꾼다.

- [ ] **Step 4: 통과 확인**

Run: `cd apps/api && mvn -q test`
Expected: 전체 PASS. (기존 `CertificateAgentResponseTest` 등은 DTO 가 그대로라 영향 없음.)

- [ ] **Step 5: 커밋**

```bash
git add apps/api/src/main/java/com/example/bitcomputer/controller/AgentDocumentController.java apps/api/src/main/java/com/example/bitcomputer/controller/CertificateJobController.java apps/api/src/test/java/com/example/bitcomputer/controller/CertificateJobControllerTest.java apps/api/src/test/java/com/example/bitcomputer/controller/AgentDocumentControllerGenerateTest.java
git commit -m "feat(api): 진단서 생성 202 응답과 job 폴링 엔드포인트를 추가한다"
```

---

### Task 6: 고아 job 스위퍼

**Files:**
- Create: `apps/api/src/main/java/com/example/bitcomputer/serviceImpl/CertificateJobSweeper.java`
- Test: `apps/api/src/test/java/com/example/bitcomputer/serviceImpl/CertificateJobSweeperTest.java`

**Interfaces:**
- Consumes: Task 1 `CertificateJobRepository.findByStatusInAndCreatedAtBefore`.
- Produces: `CertificateJobSweeper.sweep()` (`@Scheduled(fixedDelayString = "${certificate.job.sweep-delay-ms:60000}")`), 생성자 `(CertificateJobRepository, long staleMinutes)`.

- [ ] **Step 1: 실패하는 테스트**

```java
package com.example.bitcomputer.serviceImpl;

import com.example.bitcomputer.Repository.CertificateJobRepository;
import com.example.bitcomputer.entity.CertificateJob;
import com.example.bitcomputer.entity.CertificateJobStatus;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.time.LocalDateTime;
import java.util.Collection;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class CertificateJobSweeperTest {

    @Test
    void marksStalePendingAndRunningAsFailed() {
        CertificateJobRepository repository = mock(CertificateJobRepository.class);
        CertificateJob stale = new CertificateJob();
        stale.setJobId("old");
        stale.setStatus(CertificateJobStatus.RUNNING);
        when(repository.findByStatusInAndCreatedAtBefore(any(), any())).thenReturn(List.of(stale));

        new CertificateJobSweeper(repository, 10).sweep();

        assertThat(stale.getStatus()).isEqualTo(CertificateJobStatus.FAILED);
        assertThat(stale.getLastError()).isEqualTo("timeout");
        assertThat(stale.getCompletedAt()).isNotNull();
        verify(repository).save(stale);

        @SuppressWarnings("unchecked")
        ArgumentCaptor<Collection<CertificateJobStatus>> statuses = ArgumentCaptor.forClass(Collection.class);
        ArgumentCaptor<LocalDateTime> before = ArgumentCaptor.forClass(LocalDateTime.class);
        verify(repository).findByStatusInAndCreatedAtBefore(statuses.capture(), before.capture());
        assertThat(statuses.getValue()).containsExactlyInAnyOrder(CertificateJobStatus.PENDING, CertificateJobStatus.RUNNING);
        assertThat(before.getValue()).isBefore(LocalDateTime.now().minusMinutes(9));
    }
}
```

- [ ] **Step 2: 실패 확인**

Run: `cd apps/api && mvn -q -Dtest=CertificateJobSweeperTest test` → 컴파일 실패.

- [ ] **Step 3: 구현**

```java
package com.example.bitcomputer.serviceImpl;

import com.example.bitcomputer.Repository.CertificateJobRepository;
import com.example.bitcomputer.entity.CertificateJob;
import com.example.bitcomputer.entity.CertificateJobStatus;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.List;

/**
 * 워커가 죽었거나 브로커가 메시지를 잃어 영원히 PENDING/RUNNING 인 job 을 FAILED 로.
 * 프론트 폴링 상한(180초)보다 넉넉히 뒤(기본 10분)에만 건드린다.
 * {@code @EnableScheduling} 은 BitComputerApplication 에 이미 있다.
 */
@Slf4j
@ConditionalOnProperty(name = "features.ai.enabled", havingValue = "true", matchIfMissing = true)
@Component
public class CertificateJobSweeper {
    private static final ZoneId SEOUL_ZONE = ZoneId.of("Asia/Seoul");

    private final CertificateJobRepository repository;
    private final long staleMinutes;

    public CertificateJobSweeper(
            CertificateJobRepository repository,
            @Value("${certificate.job.stale-minutes:10}") long staleMinutes) {
        this.repository = repository;
        this.staleMinutes = staleMinutes;
    }

    @Scheduled(fixedDelayString = "${certificate.job.sweep-delay-ms:60000}", initialDelayString = "60000")
    public void sweep() {
        LocalDateTime before = LocalDateTime.now(SEOUL_ZONE).minusMinutes(staleMinutes);
        List<CertificateJob> stale = repository.findByStatusInAndCreatedAtBefore(
                List.of(CertificateJobStatus.PENDING, CertificateJobStatus.RUNNING), before);
        for (CertificateJob job : stale) {
            job.setStatus(CertificateJobStatus.FAILED);
            job.setLastError("timeout");
            job.setCompletedAt(LocalDateTime.now(SEOUL_ZONE));
            repository.save(job);
            log.warn("진단서 job 타임아웃 처리 - jobId={} createdAt={}", job.getJobId(), job.getCreatedAt());
        }
    }
}
```

- [ ] **Step 4: 통과 확인**

Run: `cd apps/api && mvn -q -Dtest=CertificateJobSweeperTest test` → PASS.

- [ ] **Step 5: 커밋**

```bash
git add apps/api/src/main/java/com/example/bitcomputer/serviceImpl/CertificateJobSweeper.java apps/api/src/test/java/com/example/bitcomputer/serviceImpl/CertificateJobSweeperTest.java
git commit -m "feat(api): 오래된 진단서 job 을 FAILED 로 정리하는 스위퍼를 추가한다"
```

---

### Task 7: certificate-api — 예산 주입 가능한 생성 함수

**Files:**
- Modify: `services/prescription/certificate_api.py`
- Test: `services/prescription/tests/test_certificate_budget.py`

**Interfaces:**
- Produces:
  - `_invoke_gateway_text(system_prompt: str, user_prompt: str, model: str, timeout: float | None = None) -> str` — `timeout` 이 None 이면 기존처럼 `LLM_GATEWAY_TIMEOUT_SECONDS`.
  - `_safe_verify_certificate(req, text, nli_budget_seconds: float | None = None)` — None 이면 `NLI_TIMEOUT_SECONDS`.
  - `run_certificate_generation(req: CertificateGenerateRequest, budget_seconds: float | None = None) -> CertificateGenerateResponse` — 워커와 HTTP 라우트가 공유. 예산이 있으면 게이트웨이 timeout = `min(LLM_GATEWAY_TIMEOUT_SECONDS, 잔여)`, NLI = `min(NLI_TIMEOUT_SECONDS, 잔여)`, 잔여 ≤ 0 이면 `RuntimeError("budget_exhausted")`.
  - `generate_certificate(req)` 라우트는 `run_certificate_generation(req)` 를 호출.

- [ ] **Step 1: 실패하는 테스트**

`services/prescription/tests/test_certificate_budget.py`:

```python
"""워커 예산이 게이트웨이·NLI 타임아웃을 실제로 자르는지 검증한다.

RabbitMQ 워커는 브로커 close 문턱(2 x heartbeat = 120s) 안에 끝나야 한다.
run_certificate_generation 이 예산을 받으면 그 안의 HTTP 타임아웃이 예산 잔여로
잘려야 한다 - 안 잘리면 예산은 장식이다.
"""
from __future__ import annotations

import httpx
import pytest

import certificate_api as ca
from certificate_api import CertificateGenerateRequest

_REAL_HTTPX_CLIENT = httpx.Client


def _req() -> CertificateGenerateRequest:
    return CertificateGenerateRequest(
        history_id=1, certificate_type="GENERAL", patient_name="홍길동", patient_age=30,
        patient_gender="M", entry_date="2026-09-04", symptom_detail="기침",
        diagnosis_kind="최종 진단", purpose="", diseases=[], diagnoses=[],
    )


def _capture_timeouts(monkeypatch, seen: list[float], body: str = "소견"):
    def _factory(*args, **kwargs):
        seen.append(float(kwargs.get("timeout")))
        kwargs["transport"] = httpx.MockTransport(lambda r: httpx.Response(
            200, json={"choices": [{"message": {"content": body}}]}))
        return _REAL_HTTPX_CLIENT(*args, **kwargs)
    monkeypatch.setattr(ca.httpx, "Client", _factory)


def test_budget_caps_gateway_timeout(monkeypatch):
    monkeypatch.setenv("LLM_PROVIDER", "real")
    monkeypatch.setenv("LLM_GATEWAY_BASE_URL", "http://gw/v1")
    monkeypatch.setenv("LLM_GATEWAY_TIMEOUT_SECONDS", "180")
    seen: list[float] = []
    _capture_timeouts(monkeypatch, seen)

    out = ca.run_certificate_generation(_req(), budget_seconds=50)

    assert out.llmStatus == "real"
    assert seen and seen[0] <= 50


def test_without_budget_uses_env_timeout(monkeypatch):
    monkeypatch.setenv("LLM_PROVIDER", "real")
    monkeypatch.setenv("LLM_GATEWAY_BASE_URL", "http://gw/v1")
    monkeypatch.setenv("LLM_GATEWAY_TIMEOUT_SECONDS", "180")
    seen: list[float] = []
    _capture_timeouts(monkeypatch, seen)

    ca.run_certificate_generation(_req())

    assert seen[0] == 180.0


def test_exhausted_budget_fails_before_calling_gateway(monkeypatch):
    monkeypatch.setenv("LLM_PROVIDER", "real")
    monkeypatch.setenv("LLM_GATEWAY_BASE_URL", "http://gw/v1")
    seen: list[float] = []
    _capture_timeouts(monkeypatch, seen)

    with pytest.raises(RuntimeError, match="budget_exhausted"):
        ca.run_certificate_generation(_req(), budget_seconds=0)
    assert seen == []


def test_stub_provider_ignores_budget(monkeypatch):
    monkeypatch.setenv("LLM_PROVIDER", "stub")
    out = ca.run_certificate_generation(_req(), budget_seconds=0.001)
    assert out.llmStatus == "stub"
    assert out.medicalCertificate
```

- [ ] **Step 2: 실패 확인**

Run: `cd services/prescription && python -m pytest tests/test_certificate_budget.py -q`
Expected: `AttributeError: module 'certificate_api' has no attribute 'run_certificate_generation'`.

- [ ] **Step 3: 구현**

`certificate_api.py`:

1. `_invoke_gateway_text` 시그니처를 `def _invoke_gateway_text(system_prompt: str, user_prompt: str, model: str, timeout: Optional[float] = None) -> str:` 로. 함수 안 `timeout_raw = os.environ.get(...)` 블록을 다음으로 감싼다:

```python
    if timeout is None:
        timeout_raw = os.environ.get("LLM_GATEWAY_TIMEOUT_SECONDS", "180")
        try:
            timeout = float(timeout_raw)
        except ValueError as exc:
            logger.exception("LLM_GATEWAY_TIMEOUT_SECONDS 파싱 실패: %r", timeout_raw)
            raise HTTPException(
                status_code=503,
                detail=f"LLM_GATEWAY_TIMEOUT_SECONDS 설정이 올바르지 않습니다: {timeout_raw!r}",
            ) from exc
```

(기존 try/except 내용은 그대로, 들여쓰기만 한 단계.)

2. `_safe_verify_certificate(req, text)` → `def _safe_verify_certificate(req: Any, text: str, nli_budget_seconds: Optional[float] = None) -> Dict[str, Any]:`, 안의 `budget_seconds=NLI_TIMEOUT_SECONDS` 를 `budget_seconds=NLI_TIMEOUT_SECONDS if nli_budget_seconds is None else nli_budget_seconds` 로.

3. 라우트 앞에 새 함수:

```python
def _env_gateway_timeout() -> float:
    try:
        return float(os.environ.get("LLM_GATEWAY_TIMEOUT_SECONDS", "180"))
    except ValueError:
        return 180.0


def run_certificate_generation(
    req: CertificateGenerateRequest,
    budget_seconds: Optional[float] = None,
) -> CertificateGenerateResponse:
    """HTTP 라우트와 RabbitMQ 워커가 공유하는 생성 본체.

    budget_seconds 가 있으면 게이트웨이·NLI 타임아웃을 잔여 예산으로 자른다.
    워커는 브로커 close 문턱(2 x heartbeat) 안에 끝나야 하므로 예산 없이 돌면
    안 된다. HTTP 라우트는 예전처럼 환경변수 타임아웃만 쓴다(None).
    """
    started = time.monotonic()

    def _remaining() -> Optional[float]:
        if budget_seconds is None:
            return None
        return budget_seconds - (time.monotonic() - started)

    user_msg = build_certificate_agent_prompt(
        patient_gender=req.patient_gender,
        patient_age=req.patient_age,
        entry_date=req.entry_date,
        symptom_detail=req.symptom_detail,
        diagnosis_kind=req.diagnosis_kind,
        purpose=req.purpose,
        diseases=[d.model_dump() for d in req.diseases],
        diagnoses=[d.model_dump() for d in req.diagnoses],
        certificate_type=req.certificate_type,
    )
    logger.info("진단서 생성 요청 - history_id=%d, type=%s", req.history_id, req.certificate_type)

    if resolve_provider() == "stub":
        certificate = stub_certificate_response(req)
        llm_status = "stub"
    else:
        remaining = _remaining()
        if remaining is not None and remaining <= 0:
            raise RuntimeError("budget_exhausted")
        timeout = None if remaining is None else min(_env_gateway_timeout(), remaining)
        certificate = _invoke_gateway_text(SYSTEM_CERTIFICATE, user_msg, _default_llm_model(), timeout=timeout)
        llm_status = "real"

    remaining = _remaining()
    nli_budget = None if remaining is None else max(0.0, min(NLI_TIMEOUT_SECONDS, remaining))
    logger.info("진단서 생성 완료 - history_id=%d, length=%d", req.history_id, len(certificate))
    return CertificateGenerateResponse(
        medicalCertificate=certificate,
        llmStatus=llm_status,
        verification=_safe_verify_certificate(req, certificate, nli_budget_seconds=nli_budget),
    )


@app.post("/api/ai/document/generate", response_model=CertificateGenerateResponse)
def generate_certificate(req: CertificateGenerateRequest) -> CertificateGenerateResponse:
    return run_certificate_generation(req)
```

기존 `generate_certificate` 본문은 삭제한다. 파일 상단 import 에 `import time` 추가.

- [ ] **Step 4: 통과 확인**

Run: `cd services/prescription && python -m pytest tests/test_certificate_budget.py tests/test_certificate_llm_status.py tests/test_certificate_nli.py -q`
Expected: 전부 PASS (기존 두 파일은 라우트 동작이 그대로라 통과해야 한다).

- [ ] **Step 5: 커밋**

```bash
git add services/prescription/certificate_api.py services/prescription/tests/test_certificate_budget.py
git commit -m "feat(certificate-api): 생성 본체를 분리하고 예산으로 타임아웃을 자른다"
```

---

### Task 8: certificate-api RabbitMQ 워커

**Files:**
- Create: `services/prescription/certificate_worker.py`
- Modify: `services/prescription/certificate_api.py` (startup 훅)
- Modify: `services/prescription/requirements.txt`
- Test: `services/prescription/tests/test_certificate_worker.py`

**Interfaces:**
- Consumes: Task 7 `run_certificate_generation(req, budget_seconds)`.
- Produces:
  - `certificate_worker.DEFAULT_BUDGET_SECONDS = 110.0`, `budget_from_env() -> float` (`CERTIFICATE_JOB_BUDGET_SECONDS`).
  - `certificate_worker.handle_delivery(connection, channel, method, body, result_queue, runner=None)` — 검증 워커와 같은 계약(RUNNING publish → 워커 스레드 → 펌프 → DONE/FAILED publish → ack). 기본 runner 는 `payload["request"]` 로 `CertificateGenerateRequest` 를 만들어 `run_certificate_generation(req, budget_seconds=budget_from_env()).model_dump()`.
  - `certificate_worker.start_certificate_worker_in_background()`, `_rabbit_params()` (heartbeat 60), `worker_enabled() -> bool` (`CERTIFICATE_RABBITMQ_ENABLED` 기본 false).

- [ ] **Step 1: 실패하는 테스트**

`services/prescription/tests/test_certificate_worker.py`:

```python
"""진단서 워커의 하트비트·발행 순서 계약. validation-agent 의
tests/test_rabbit_worker.py 와 같은 대역을 쓴다.

pika BlockingConnection 은 콜백이 도는 동안 하트비트를 보내지 않는다. 진단서
생성은 최대 180초라 하트비트 두 번(120초)을 넘기면 브로커가 연결을 닫고
메시지가 재전달돼 같은 비싼 LLM 호출이 무한히 반복된다. 그래서 (1) 작업은
워커 스레드에서, 연결 스레드는 펌프, (2) 예산은 120초 미만.
"""
from __future__ import annotations

import json
import threading
import time

import pytest

import certificate_worker as cw


class _FakeConnection:
    def __init__(self) -> None:
        self.pump_calls = 0

    def process_data_events(self, time_limit=0):
        self.pump_calls += 1
        time.sleep(min(0.02, time_limit or 0.02))


class _FakeChannel:
    def __init__(self) -> None:
        self.published: list[dict] = []
        self.acked: list[int] = []
        self.ack_threads: list[str] = []
        self.publish_threads: list[str] = []

    def basic_publish(self, exchange, routing_key, body, properties=None):
        self.published.append(json.loads(body.decode("utf-8")))
        self.publish_threads.append(threading.current_thread().name)

    def basic_ack(self, delivery_tag):
        self.acked.append(delivery_tag)
        self.ack_threads.append(threading.current_thread().name)


class _Method:
    delivery_tag = 7


def _body(job_id: str = "job-1") -> bytes:
    return json.dumps({
        "jobId": job_id,
        "historyId": 42,
        "request": {
            "history_id": 42, "certificate_type": "GENERAL", "patient_name": "홍길동",
            "patient_age": 30, "patient_gender": "M", "entry_date": "2026-09-04",
            "symptom_detail": "기침", "diagnosis_kind": "최종 진단", "purpose": "",
            "diseases": [], "diagnoses": [],
        },
    }).encode("utf-8")


def _ok(_payload):
    return {"medicalCertificate": "소견", "llmStatus": "stub", "verification": None}


def test_running_then_done_then_ack():
    conn, ch = _FakeConnection(), _FakeChannel()
    cw.handle_delivery(conn, ch, _Method(), _body("j-9"), "result.q", runner=_ok)
    assert [m["status"] for m in ch.published] == ["RUNNING", "DONE"]
    assert ch.published[-1]["jobId"] == "j-9"
    assert ch.published[-1]["result"]["medicalCertificate"] == "소견"
    assert ch.acked == [7]


def test_heartbeat_pump_runs_while_job_is_in_flight():
    conn, ch = _FakeConnection(), _FakeChannel()

    def slow(_p):
        time.sleep(0.4)
        return _ok(_p)

    cw.handle_delivery(conn, ch, _Method(), _body(), "result.q", runner=slow)
    assert conn.pump_calls >= 2


def test_publish_and_ack_on_connection_thread():
    conn, ch = _FakeConnection(), _FakeChannel()
    me = threading.current_thread().name
    cw.handle_delivery(conn, ch, _Method(), _body(), "result.q", runner=_ok)
    assert set(ch.publish_threads) == {me}
    assert ch.ack_threads == [me]


def test_failed_job_is_reported_and_acked():
    conn, ch = _FakeConnection(), _FakeChannel()

    def boom(_p):
        raise RuntimeError("gateway timeout")

    cw.handle_delivery(conn, ch, _Method(), _body(), "result.q", runner=boom)
    assert [m["status"] for m in ch.published] == ["RUNNING", "FAILED"]
    assert "gateway timeout" in ch.published[-1]["error"]
    assert ch.acked == [7]


def test_malformed_body_is_reported_not_crashed():
    conn, ch = _FakeConnection(), _FakeChannel()
    cw.handle_delivery(conn, ch, _Method(), b"{ not json", "result.q", runner=_ok)
    assert [m["status"] for m in ch.published] == ["FAILED"]
    assert ch.acked == [7]


def test_default_runner_uses_budget_and_request_payload(monkeypatch):
    seen = {}

    def fake_run(req, budget_seconds=None):
        seen["name"] = req.patient_name
        seen["budget"] = budget_seconds

        class _R:
            def model_dump(self):
                return {"medicalCertificate": "x", "llmStatus": "stub", "verification": None}
        return _R()

    monkeypatch.setattr(cw, "run_certificate_generation", fake_run)
    monkeypatch.setenv("CERTIFICATE_JOB_BUDGET_SECONDS", "77")
    conn, ch = _FakeConnection(), _FakeChannel()
    cw.handle_delivery(conn, ch, _Method(), _body(), "result.q")
    assert seen == {"name": "홍길동", "budget": 77.0}
    assert ch.published[-1]["status"] == "DONE"


def test_budget_default_below_broker_close_threshold():
    params = cw._rabbit_params()
    assert params.heartbeat and params.heartbeat > 0
    assert cw.DEFAULT_BUDGET_SECONDS < 2 * params.heartbeat


def test_worker_disabled_by_default(monkeypatch):
    monkeypatch.delenv("CERTIFICATE_RABBITMQ_ENABLED", raising=False)
    assert cw.worker_enabled() is False
    monkeypatch.setenv("CERTIFICATE_RABBITMQ_ENABLED", "true")
    assert cw.worker_enabled() is True


def test_ssl_options_only_when_enabled(monkeypatch):
    monkeypatch.delenv("RABBITMQ_SSL_ENABLED", raising=False)
    assert cw._rabbit_ssl_options() is None
    monkeypatch.setenv("RABBITMQ_SSL_ENABLED", "true")
    monkeypatch.setenv("RABBITMQ_HOST", "b-1.mq.ap-northeast-2.amazonaws.com")
    assert cw._rabbit_ssl_options() is not None
```

- [ ] **Step 2: 실패 확인**

Run: `cd services/prescription && python -m pytest tests/test_certificate_worker.py -q`
Expected: `ModuleNotFoundError: No module named 'certificate_worker'` (pika 미설치면 먼저 `pip install pika`).

- [ ] **Step 3: 구현**

`requirements.txt` 의 `httpx>=0.27.0` 아래에:

```
# 진단서 job 워커(certificate_worker.py). validation-agent 와 같은 버전.
pika>=1.3.2
```

`services/prescription/certificate_worker.py`:

```python
"""진단서 생성 RabbitMQ 워커.

Spring 이 certificate.document.request 에 {jobId, historyId, request} 를 싣고,
이 워커가 request 를 CertificateGenerateRequest 로 만들어 run_certificate_generation
을 돌린 뒤 certificate.document.result 에 RUNNING / DONE / FAILED 를 돌려준다.

구조는 services/validation-agent/app/rabbit_worker.py 와 같다. pika
BlockingConnection 은 콜백이 도는 동안 하트비트를 보내지 않으므로, 작업은
워커 스레드에서 돌리고 연결 스레드는 process_data_events 로 펌프한다.
publish/ack 는 연결 스레드에서만 한다. 예산(CERTIFICATE_JOB_BUDGET_SECONDS)은
브로커 close 문턱(2 x heartbeat = 120s) 미만이어야 한다.

이 모듈은 prescription-api 와 같은 이미지에 들어간다. CERTIFICATE_RABBITMQ_ENABLED
가 true 인 컨테이너(certificate-api)만 워커를 띄운다.
"""
from __future__ import annotations

import json
import logging
import os
import ssl
import threading
import time
from typing import Any, Callable, Dict, Optional

import pika

from certificate_api import CertificateGenerateRequest, run_certificate_generation

logger = logging.getLogger("certificate_api.rabbit")

PUMP_INTERVAL_SECONDS = 1.0
DEFAULT_BUDGET_SECONDS = 110.0

JobRunner = Callable[[Dict[str, Any]], Dict[str, Any]]


def worker_enabled() -> bool:
    return os.environ.get("CERTIFICATE_RABBITMQ_ENABLED", "").strip().lower() in ("1", "true", "yes")


def budget_from_env() -> float:
    raw = os.environ.get("CERTIFICATE_JOB_BUDGET_SECONDS")
    try:
        return float(raw) if raw is not None and raw.strip() else DEFAULT_BUDGET_SECONDS
    except ValueError:
        return DEFAULT_BUDGET_SECONDS


def start_certificate_worker_in_background() -> None:
    thread = threading.Thread(target=_consume_forever, name="certificate-rabbit-worker", daemon=True)
    thread.start()


def _rabbit_ssl_options() -> "pika.SSLOptions | None":
    # AmazonMQ 는 TLS 5671 만 연다. 기본은 꺼짐(로컬 compose 는 평문).
    if os.environ.get("RABBITMQ_SSL_ENABLED", "").strip().lower() not in ("1", "true", "yes"):
        return None
    context = ssl.create_default_context()
    return pika.SSLOptions(context, os.environ.get("RABBITMQ_HOST", "rabbitmq"))


def _rabbit_params() -> pika.ConnectionParameters:
    credentials = pika.PlainCredentials(
        os.environ.get("RABBITMQ_USERNAME", "guest"),
        os.environ.get("RABBITMQ_PASSWORD", "guest"),
    )
    return pika.ConnectionParameters(
        host=os.environ.get("RABBITMQ_HOST", "rabbitmq"),
        port=int(os.environ.get("RABBITMQ_PORT", "5672")),
        credentials=credentials,
        ssl_options=_rabbit_ssl_options(),
        heartbeat=60,
        blocked_connection_timeout=30,
    )


def pump_until_done(connection: Any, worker: threading.Thread, poll_seconds: float = PUMP_INTERVAL_SECONDS) -> None:
    while worker.is_alive():
        connection.process_data_events(time_limit=poll_seconds)


def _default_runner(payload: Dict[str, Any]) -> Dict[str, Any]:
    request = CertificateGenerateRequest(**(payload.get("request") or {}))
    return run_certificate_generation(request, budget_seconds=budget_from_env()).model_dump()


def handle_delivery(
    connection: Any,
    channel: Any,
    method: Any,
    body: bytes,
    result_queue: str,
    runner: Optional[JobRunner] = None,
) -> None:
    """메시지 하나. 연결 스레드에서만 불린다.
    순서가 계약이다: RUNNING publish -> 워커 스레드 + 펌프 -> 결과 publish -> ack.
    """
    run = runner or _default_runner
    job_id = ""
    try:
        payload: Dict[str, Any] = json.loads(body.decode("utf-8"))
        job_id = str(payload.get("jobId") or "")
    except Exception as exc:  # noqa: BLE001
        logger.error("certificate job 본문 파싱 실패 - %s: %s", type(exc).__name__, exc)
        _publish(channel, result_queue, {"jobId": job_id, "status": "FAILED", "error": f"본문 파싱 실패: {exc}"})
        channel.basic_ack(delivery_tag=method.delivery_tag)
        return

    _publish(channel, result_queue, {"jobId": job_id, "status": "RUNNING"})

    outcome: Dict[str, Any] = {}

    def _work() -> None:
        try:
            outcome["result"] = run(payload)
        except Exception as exc:  # noqa: BLE001
            outcome["error"] = exc

    worker = threading.Thread(target=_work, name=f"certificate-job-{job_id or 'unknown'}", daemon=True)
    started = time.monotonic()
    worker.start()
    pump_until_done(connection, worker)
    elapsed = time.monotonic() - started

    if "error" in outcome:
        exc = outcome["error"]
        logger.error(
            "certificate job failed and will be discarded - jobId=%s elapsedSeconds=%.1f %s: %s "
            "(acked, no retry, no DLQ - same known gap as validation worker)",
            job_id, elapsed, type(exc).__name__, exc, exc_info=exc,
        )
        _publish(channel, result_queue, {"jobId": job_id, "status": "FAILED", "error": str(exc)})
    else:
        logger.info("certificate job done - jobId=%s elapsedSeconds=%.1f", job_id, elapsed)
        _publish(channel, result_queue, {"jobId": job_id, "status": "DONE", "result": outcome["result"]})
    channel.basic_ack(delivery_tag=method.delivery_tag)


def _consume_forever() -> None:
    request_queue = os.environ.get("CERTIFICATE_RABBITMQ_REQUEST_QUEUE", "certificate.document.request")
    result_queue = os.environ.get("CERTIFICATE_RABBITMQ_RESULT_QUEUE", "certificate.document.result")
    while True:
        try:
            connection = pika.BlockingConnection(_rabbit_params())
            channel = connection.channel()
            channel.queue_declare(queue=request_queue, durable=True)
            channel.queue_declare(queue=result_queue, durable=True)
            channel.basic_qos(prefetch_count=1)

            def callback(ch, method, _properties, body: bytes) -> None:
                handle_delivery(connection, ch, method, body, result_queue)

            channel.basic_consume(queue=request_queue, on_message_callback=callback)
            logger.info("certificate worker started - queue=%s", request_queue)
            channel.start_consuming()
        except Exception as exc:  # noqa: BLE001
            logger.warning("certificate worker connection failed, retrying: %s", exc)
            time.sleep(5)


def _publish(channel: Any, queue: str, message: Dict[str, Any]) -> None:
    channel.basic_publish(
        exchange="",
        routing_key=queue,
        body=json.dumps(message, ensure_ascii=False).encode("utf-8"),
        properties=pika.BasicProperties(content_type="application/json", delivery_mode=2),
    )
```

`certificate_api.py` — `health()` 라우트 앞에 startup 훅. 순환 import 를 피하려고 함수 안에서 import 한다:

```python
@app.on_event("startup")
def _start_worker_if_enabled() -> None:
    # certificate-api 컨테이너만 CERTIFICATE_RABBITMQ_ENABLED=true 다. 같은 이미지의
    # prescription-api 는 이 env 가 없어 워커를 띄우지 않는다.
    from certificate_worker import start_certificate_worker_in_background, worker_enabled
    if worker_enabled():
        start_certificate_worker_in_background()
```

- [ ] **Step 4: 통과 확인**

Run: `cd services/prescription && python -m pytest tests/test_certificate_worker.py tests/test_certificate_budget.py -q`
Expected: 전부 PASS.

Run: `cd services/prescription && python -m pytest -q`
Expected: 기존 스위트 전부 PASS.

- [ ] **Step 5: 커밋**

```bash
git add services/prescription/certificate_worker.py services/prescription/certificate_api.py services/prescription/requirements.txt services/prescription/tests/test_certificate_worker.py
git commit -m "feat(certificate-api): 진단서 job 을 RabbitMQ 로 받는 워커를 추가한다"
```

---

### Task 9: 프론트 서비스 — 202 + 폴링을 기존 함수 안에 숨긴다

**Files:**
- Modify: `apps/web/src/services/agent.ts`
- Modify (rewrite): `apps/web/src/services/__tests__/agent.test.ts`

**Interfaces:**
- Produces:
  - `type CertificateJobStatus = "PENDING" | "RUNNING" | "DONE" | "FAILED"`
  - `interface CertificateJobStartResponse { jobId: string; historyId: number | null; status: CertificateJobStatus }`
  - `interface CertificateJobResponse { jobId; historyId; status; result?: {medicalCertificate?: string; llmStatus?: string | null; verification?: Verification | null} | null; lastError?: string | null }`
  - `export const CERTIFICATE_POLL_INTERVAL_MS = 2000`, `CERTIFICATE_POLL_MAX_ATTEMPTS = 90`, `CERTIFICATE_POLL_REQUEST_TIMEOUT_MS = 10000`
  - `getCertificateJob(jobId: string): Promise<CertificateJobResponse>`
  - `pollCertificateJob(jobId: string, options?: { signal?: AbortSignal; sleep?: (ms: number) => Promise<void> }): Promise<CertificateJobResponse>` — DONE/FAILED 에서 반환, 90회 초과 시 `Error("진단서 생성 대기 시간이 초과되었습니다.")`, abort 시 `Error("진단서 생성이 취소되었습니다.")`.
  - `generateDocumentCertificateByHistory(body, options?: { signal?: AbortSignal }): Promise<DocumentGenerateResponse>` — 내부에서 202 → 폴링 → `{medicalCertificate, llmStatus, verification, certificateJobId}` resolve. FAILED 면 `Error(lastError ?? "진단서 생성에 실패했습니다.")`.
  - `generateDocumentCertificate(body, options?)` 동일 (generate-test).
  - `DocumentGenerateResponse` 에 `certificateJobId?: string` 추가, `grantType/accessToken/refreshToken` 을 optional 로.
  - `DOCUMENT_API_TIMEOUT_MS` 삭제 → `evaluateDocumentCertificate` 는 `CERTIFICATE_EVALUATE_TIMEOUT_MS = 200000` 로 대체(그 경로는 동기 그대로).

- [ ] **Step 1: 테스트 재작성**

`apps/web/src/services/__tests__/agent.test.ts`:

```ts
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";

vi.mock("../http/client", () => ({
  post: vi.fn(),
  get: vi.fn(),
  http: vi.fn(),
}));

import { get, post } from "../http/client";
import {
  CERTIFICATE_POLL_INTERVAL_MS,
  CERTIFICATE_POLL_MAX_ATTEMPTS,
  generateDocumentCertificateByHistory,
  pollCertificateJob,
} from "../agent";

const mockedPost = vi.mocked(post);
const mockedGet = vi.mocked(get);
const noSleep = async () => {};

describe("pollCertificateJob", () => {
  beforeEach(() => {
    mockedGet.mockReset();
  });

  it("DONE 이 올 때까지 조회하고 결과를 돌려준다", async () => {
    mockedGet
      .mockResolvedValueOnce({ jobId: "j", historyId: 1, status: "PENDING" })
      .mockResolvedValueOnce({ jobId: "j", historyId: 1, status: "RUNNING" })
      .mockResolvedValueOnce({
        jobId: "j", historyId: 1, status: "DONE",
        result: { medicalCertificate: "소견", llmStatus: "real", verification: null },
      });

    const job = await pollCertificateJob("j", { sleep: noSleep });

    expect(job.status).toBe("DONE");
    expect(mockedGet).toHaveBeenCalledTimes(3);
    expect(mockedGet).toHaveBeenCalledWith("/api/certificate-jobs/j", expect.objectContaining({ timeout: 10000 }));
  });

  it("FAILED 도 종료 상태다", async () => {
    mockedGet.mockResolvedValueOnce({ jobId: "j", historyId: 1, status: "FAILED", lastError: "timeout" });
    const job = await pollCertificateJob("j", { sleep: noSleep });
    expect(job.status).toBe("FAILED");
  });

  it("최대 횟수를 넘기면 던진다", async () => {
    mockedGet.mockResolvedValue({ jobId: "j", historyId: 1, status: "RUNNING" });
    await expect(pollCertificateJob("j", { sleep: noSleep })).rejects.toThrow("대기 시간");
    expect(mockedGet).toHaveBeenCalledTimes(CERTIFICATE_POLL_MAX_ATTEMPTS);
  });

  it("abort 되면 즉시 던진다", async () => {
    mockedGet.mockResolvedValue({ jobId: "j", historyId: 1, status: "RUNNING" });
    const controller = new AbortController();
    const sleep = async () => { controller.abort(); };
    await expect(pollCertificateJob("j", { signal: controller.signal, sleep })).rejects.toThrow("취소");
    expect(mockedGet).toHaveBeenCalledTimes(1);
  });

  it("폴링 총 상한은 Java 동기 시절 타임아웃(180초) 이상이다", () => {
    expect(CERTIFICATE_POLL_INTERVAL_MS * CERTIFICATE_POLL_MAX_ATTEMPTS).toBeGreaterThanOrEqual(180_000);
  });
});

describe("generateDocumentCertificateByHistory", () => {
  beforeEach(() => {
    mockedPost.mockReset();
    mockedGet.mockReset();
  });
  afterEach(() => {
    vi.useRealTimers();
  });

  it("202 로 받은 jobId 를 폴링해 예전과 같은 모양으로 돌려준다", async () => {
    vi.useFakeTimers();
    mockedPost.mockResolvedValueOnce({ jobId: "j-1", historyId: 10, status: "PENDING" });
    mockedGet.mockResolvedValueOnce({
      jobId: "j-1", historyId: 10, status: "DONE",
      result: { medicalCertificate: "환자는 통원 치료가 필요합니다.", llmStatus: "stub", verification: { status: "passed", checks: [] } },
    });

    const promise = generateDocumentCertificateByHistory({ historyId: 10, certificateType: "GENERAL" });
    await vi.runAllTimersAsync();
    const res = await promise;

    expect(mockedPost).toHaveBeenCalledWith("/api/agent/document/generate", expect.objectContaining({ historyId: 10 }), expect.anything());
    expect(res.medicalCertificate).toBe("환자는 통원 치료가 필요합니다.");
    expect(res.llmStatus).toBe("stub");
    expect(res.verification).toEqual({ status: "passed", checks: [] });
    expect(res.certificateJobId).toBe("j-1");
  });

  it("FAILED 면 lastError 로 던진다", async () => {
    vi.useFakeTimers();
    mockedPost.mockResolvedValueOnce({ jobId: "j-1", historyId: 10, status: "PENDING" });
    mockedGet.mockResolvedValueOnce({ jobId: "j-1", historyId: 10, status: "FAILED", lastError: "gateway timeout" });

    const promise = generateDocumentCertificateByHistory({ historyId: 10 });
    const assertion = expect(promise).rejects.toThrow("gateway timeout");
    await vi.runAllTimersAsync();
    await assertion;
  });
});
```

- [ ] **Step 2: 실패 확인**

Run: `cd apps/web && npx vitest run src/services/__tests__/agent.test.ts`
Expected: FAIL — `pollCertificateJob` 등 export 없음.

- [ ] **Step 3: 구현 (`agent.ts`)**

`import { http, post } from "./http/client";` → `import { get, http, post } from "./http/client";`.

`DocumentGenerateResponse` 를:

```ts
export interface DocumentGenerateResponse {
  /** 예전 동기 응답의 잔재. 비동기 전환 후에는 채워지지 않는다. */
  grantType?: string;
  accessToken?: string;
  refreshToken?: string;
  /** 백엔드(JSON) camelCase */
  medicalCertificate: string;
  /** 스네이크 케이스 응답 호환 */
  medical_certificate?: string;
  /** 소견이 실제로 모델에서 나왔는지. 값 공간을 좁히지 않는다 — Java 가 검증하지 않는다. */
  llmStatus?: string | null;
  /** 소견이 조회 결과로 추적되는지. llmStatus 와 다른 축(spec §7.1). */
  verification?: Verification | null;
  /** 이 소견을 만든 job. /save 에 실어 보내면 백엔드가 llmStatus 를 그 job 에서 읽는다. */
  certificateJobId?: string;
}
```

`DOCUMENT_API_TIMEOUT_MS` 블록(주석 포함)과 두 generate 함수를 다음으로 교체:

```ts
export type CertificateJobStatus = "PENDING" | "RUNNING" | "DONE" | "FAILED";

export interface CertificateJobStartResponse {
  jobId: string;
  historyId: number | null;
  status: CertificateJobStatus;
}

export interface CertificateJobResponse {
  jobId: string;
  historyId: number | null;
  status: CertificateJobStatus;
  result?: {
    medicalCertificate?: string;
    llmStatus?: string | null;
    verification?: Verification | null;
  } | null;
  lastError?: string | null;
}

// 진단서 생성은 최대 180초(LLM 45s x 3회 + NLI)라 CloudFront/ALB 의 60초 안에
// 동기로 못 끝난다. 백엔드가 202 + jobId 를 주고 브라우저가 폴링한다.
// 2초 x 90회 = 180초. Java 동기 시절의 read-timeout(180s) 이상을 유지한다.
export const CERTIFICATE_POLL_INTERVAL_MS = 2000;
export const CERTIFICATE_POLL_MAX_ATTEMPTS = 90;
export const CERTIFICATE_POLL_REQUEST_TIMEOUT_MS = 10000;
const CERTIFICATE_START_TIMEOUT_MS = 15000;

export async function getCertificateJob(jobId: string): Promise<CertificateJobResponse> {
  return get<CertificateJobResponse>(`/api/certificate-jobs/${jobId}`, {
    timeout: CERTIFICATE_POLL_REQUEST_TIMEOUT_MS,
  });
}

const defaultSleep = (ms: number) =>
  new Promise<void>((resolve) => {
    window.setTimeout(resolve, ms);
  });

export async function pollCertificateJob(
  jobId: string,
  options?: { signal?: AbortSignal; sleep?: (ms: number) => Promise<void> }
): Promise<CertificateJobResponse> {
  const sleep = options?.sleep ?? defaultSleep;
  for (let attempt = 0; attempt < CERTIFICATE_POLL_MAX_ATTEMPTS; attempt += 1) {
    if (options?.signal?.aborted) throw new Error("진단서 생성이 취소되었습니다.");
    const job = await getCertificateJob(jobId);
    if (job.status === "DONE" || job.status === "FAILED") return job;
    await sleep(CERTIFICATE_POLL_INTERVAL_MS);
  }
  throw new Error("진단서 생성 대기 시간이 초과되었습니다.");
}

async function startAndAwaitCertificate<B>(
  path: string,
  body: B,
  options?: { signal?: AbortSignal }
): Promise<DocumentGenerateResponse> {
  const started = await post<CertificateJobStartResponse, B>(path, body, {
    timeout: CERTIFICATE_START_TIMEOUT_MS,
  });
  const job = await pollCertificateJob(started.jobId, { signal: options?.signal });
  if (job.status === "FAILED") {
    throw new Error(job.lastError || "진단서 생성에 실패했습니다.");
  }
  return {
    medicalCertificate: job.result?.medicalCertificate ?? "",
    llmStatus: job.result?.llmStatus ?? null,
    verification: job.result?.verification ?? null,
    certificateJobId: job.jobId,
  };
}

export async function generateDocumentCertificate(
  body: DocumentGenerateRequest,
  options?: { signal?: AbortSignal }
): Promise<DocumentGenerateResponse> {
  return startAndAwaitCertificate("/api/agent/document/generate-test", body, options);
}

export async function generateDocumentCertificateByHistory(
  body: DocumentGenerateByHistoryRequest,
  options?: { signal?: AbortSignal }
): Promise<DocumentGenerateResponse> {
  return startAndAwaitCertificate("/api/agent/document/generate", body, options);
}

// /evaluate 는 동기 경로 그대로(죽은 기능, Docs/03 §7).
const CERTIFICATE_EVALUATE_TIMEOUT_MS = 200000;
```

`evaluateDocumentCertificate` 안의 `{ timeout: DOCUMENT_API_TIMEOUT_MS }` → `{ timeout: CERTIFICATE_EVALUATE_TIMEOUT_MS }`.

`grep -rn "DOCUMENT_API_TIMEOUT_MS" apps/web/src` 로 남은 참조가 없는지 확인한다.

- [ ] **Step 4: 통과 확인**

Run: `cd apps/web && npx vitest run src/services/__tests__/agent.test.ts src/components/__tests__/MedicalCertificate.test.tsx`
Expected: 전부 PASS (컴포넌트 테스트는 서비스 함수를 mock 하므로 무변경).

Run: `cd apps/web && npx tsc --noEmit`
Expected: 오류 없음.

- [ ] **Step 5: 커밋**

```bash
git add apps/web/src/services/agent.ts apps/web/src/services/__tests__/agent.test.ts
git commit -m "feat(web): 진단서 생성을 job 시작 + 폴링으로 바꾸되 서비스 함수 모양은 유지한다"
```

---

### Task 10: MedicalCertificate — certificateJobId 전송 · 언마운트 취소

**Files:**
- Modify: `apps/web/src/components/MedicalCertificate.tsx`
- Modify: `apps/web/src/components/__tests__/MedicalCertificate.test.tsx` (테스트 1개 추가)

**Interfaces:**
- Consumes: Task 9 `generateDocumentCertificateByHistory(body, {signal})`, 응답 `certificateJobId`.
- Produces: `/save` multipart 에 `certificateJobId` 필드.

- [ ] **Step 1: 실패하는 테스트 추가**

`MedicalCertificate.test.tsx` 의 `vi.mock("@/services", ...)` 에 `saveDocumentCertificate: vi.fn()` 을 추가하고, import 에 `saveDocumentCertificate` 추가. 파일 끝에:

```tsx
describe("진단서 저장이 certificateJobId 를 싣는다", () => {
  it("AI 소견을 수락한 뒤 저장하면 job id 가 폼에 들어간다", async () => {
    vi.mocked(generateDocumentCertificateByHistory).mockResolvedValue({
      medicalCertificate: "환자는 통원 치료가 필요합니다.",
      llmStatus: "real",
      certificateJobId: "job-77",
    });
    vi.mocked(saveDocumentCertificate).mockResolvedValue({});
    renderWithAppliedDiagnosis();

    fireEvent.click(screen.getByRole("button", { name: /AI/ }));
    await waitFor(() => expect(generateDocumentCertificateByHistory).toHaveBeenCalled());
    fireEvent.click(await screen.findByRole("button", { name: /수락/ }));
    fireEvent.click(screen.getByRole("button", { name: /DB.*저장|저장/ }));

    await waitFor(() => expect(saveDocumentCertificate).toHaveBeenCalled());
    const form = vi.mocked(saveDocumentCertificate).mock.calls[0][0] as FormData;
    expect(form.get("certificateJobId")).toBe("job-77");
    expect(form.get("agentUsed")).toBe("true");
  });
});
```

버튼 접근 이름은 실제 컴포넌트 문구에 맞춘다: `grep -n "AI\|수락\|저장" apps/web/src/components/MedicalCertificate.tsx | grep -i "button\|>"` 로 확인해 `name` 정규식을 조정한다. PDF 생성(`createCertificatePdfBlob`)이 jsdom 에서 실패하면 기존 테스트가 하는 방식대로 그 함수를 mock 한다(`grep -n "createCertificatePdfBlob\|html2canvas\|jspdf" apps/web/src/components/__tests__/MedicalCertificate.test.tsx apps/web/src/components/MedicalCertificate.tsx`).

- [ ] **Step 2: 실패 확인**

Run: `cd apps/web && npx vitest run src/components/__tests__/MedicalCertificate.test.tsx`
Expected: 새 테스트 FAIL (`certificateJobId` null).

- [ ] **Step 3: 구현**

`MedicalCertificate.tsx`:

1. state 추가 (`resolvedAiRound` 선언 아래):

```ts
  const [certificateJobId, setCertificateJobId] = useState<string | null>(null);
  const aiAbortRef = useRef<AbortController | null>(null);
```

2. 언마운트 취소 `useEffect` 추가:

```ts
  useEffect(() => {
    return () => {
      aiAbortRef.current?.abort();
    };
  }, []);
```

3. `handleAiGenerate`: `setAiGenerating(true);` 다음에

```ts
    aiAbortRef.current?.abort();
    const controller = new AbortController();
    aiAbortRef.current = controller;
```

호출을 `generateDocumentCertificateByHistory({...}, { signal: controller.signal })` 로. `setResolvedAiRound(null);` 다음 줄에 `setCertificateJobId(res.certificateJobId ?? null);`.

4. `handleSaveToDatabase`: `formData.append("feedbackType", getFeedbackType());` 다음에

```ts
      if (resolvedAiRound != null && certificateJobId) {
        formData.append("certificateJobId", certificateJobId);
      }
```

- [ ] **Step 4: 통과 확인**

Run: `cd apps/web && npx vitest run src/components/__tests__/MedicalCertificate.test.tsx && npx tsc --noEmit`
Expected: 17개 PASS.

- [ ] **Step 5: 커밋**

```bash
git add apps/web/src/components/MedicalCertificate.tsx apps/web/src/components/__tests__/MedicalCertificate.test.tsx
git commit -m "feat(web): 진단서 저장에 certificateJobId 를 싣고 언마운트 시 폴링을 취소한다"
```

---

### Task 11: compose · CI e2e · 문서

**Files:**
- Modify: `infra/docker-compose.yml` (certificate-api 블록 118~149행)
- Modify: `.github/workflows/ci.yml` (compose e2e `up` 단계 274~278행)
- Modify: `tests/e2e/test_core_flow.py`
- Modify: `Docs/03-api-endpoints.md` §7

**Interfaces:**
- Consumes: 전 태스크.

- [ ] **Step 1: e2e 테스트 추가**

`tests/e2e/test_core_flow.py` 의 `test_doctor_reaches_ai_recommendation` 아래에:

```python
def test_certificate_generation_is_a_job(doctor: httpx.Client, history_id: int):
    """진단서 생성은 202 + jobId 이고, 폴링으로 DONE 에 닿는다(stub provider)."""
    import time

    response = doctor.post(
        "/api/agent/document/generate",
        headers=csrf_headers(doctor),
        json={"historyId": history_id, "certificateType": "GENERAL", "diagnosisKind": "FINAL", "purpose": ""},
    )
    assert response.status_code == 202, f"202 가 아니다({response.status_code}): {response.text}"
    job_id = response.json()["jobId"]
    assert job_id

    for _ in range(60):
        job = doctor.get(f"/api/certificate-jobs/{job_id}")
        assert job.status_code == 200, job.text
        body = job.json()
        if body["status"] in ("DONE", "FAILED"):
            break
        time.sleep(2)
    assert body["status"] == "DONE", body
    assert body["result"]["medicalCertificate"]
    assert body["result"]["llmStatus"] == "stub"
```

- [ ] **Step 2: compose**

`infra/docker-compose.yml` certificate-api `environment:` 에 추가:

```yaml
      # 진단서 job 워커. 같은 이미지의 prescription-api 는 이 env 가 없어 안 띄운다.
      CERTIFICATE_RABBITMQ_ENABLED: "true"
      CERTIFICATE_JOB_BUDGET_SECONDS: ${CERTIFICATE_JOB_BUDGET_SECONDS:-110}
      RABBITMQ_HOST: rabbitmq
      RABBITMQ_PORT: 5672
      RABBITMQ_USERNAME: ${RABBITMQ_USERNAME:-guest}
      RABBITMQ_PASSWORD: ${RABBITMQ_PASSWORD:-guest}
      CERTIFICATE_RABBITMQ_REQUEST_QUEUE: certificate.document.request
      CERTIFICATE_RABBITMQ_RESULT_QUEUE: certificate.document.result
```

`depends_on:` 에 추가:

```yaml
      rabbitmq:
        condition: service_healthy
```

`infra/.env.example` 에 `CERTIFICATE_JOB_BUDGET_SECONDS=110` 을 `VALIDATION_JOB_BUDGET_SECONDS` 근처에 주석("워커 예산. RabbitMQ heartbeat 60 x 2 = 120 미만") 과 함께 추가.

- [ ] **Step 3: CI**

`.github/workflows/ci.yml` 의 `up` 단계 주석과 명령을:

```yaml
        # E2E 는 로그인 -> 환자 -> 상병 -> AI 처방 추천 -> 진단서 job 경로를 검증한다.
        # torch 를 설치하는 flask-radiology / xraygraph 와 frontend / validation-agent 는
        # 빌드하지 않는다. 러너 디스크(14GB)로는 전체 이미지를 빌드할 수 없다.
        # certificate-api 는 prescription-api 와 같은 이미지라 추가 빌드가 없고,
        # llm-gateway 는 작다(stub 이라도 컨테이너는 떠야 certificate-api 가 뜬다).
        run: |
          docker compose --env-file .env up -d --build \
            mysql redis rabbitmq arangodb arango-init llm-gateway prescription-api certificate-api spring-boot
```

llm-gateway 가 `LLM_PROVIDER=stub` 에서 필수 env 없이 뜨는지 확인: `grep -n "require_env\|LLM_API_KEY" services/llm-gateway/app/config.py`. 안 뜨면 `.env` 에 `LLM_API_KEY=ci-dummy` 와 `LLM_BEDROCK_REGION=` 등 필요한 더미를 CI 의 `.env` 생성 블록에 추가한다.

- [ ] **Step 4: 문서**

`Docs/03-api-endpoints.md` §7 표의 `generate` · `generate-test` 행을:

```
| `POST` | `/api/agent/document/generate` | 실제 진료 이력 기반 소견 생성 job 시작 (**202**) | `certificate_job` 생성 후 RabbitMQ request queue 발행 |
| `POST` | `/api/agent/document/generate-test` | 테스트 입력 기반 소견 생성 job 시작 (**202**) | 위와 같음, history_id 없음 |
| `GET` | `/api/certificate-jobs/{jobId}` | 진단서 job 상태 조회 (본인 job 만) | `certificate_job` 조회. DONE 이면 `result{medicalCertificate, llmStatus, verification}` |
```

`/save` 필드 목록에 `- `certificateJobId` (선택. DONE 인 job 이면 그 llmStatus 를 저장)` 추가. 비동기 메시지 표 추가:

```
| Queue | 방향 | 역할 |
|---|---|---|
| `certificate.document.request` | Spring -> certificate-api | `{jobId, historyId, request}` |
| `certificate.document.result` | certificate-api -> Spring | `RUNNING`, `DONE{result}`, `FAILED{error}` |
```

§8.3 에 "RabbitMQ 워커는 `CERTIFICATE_RABBITMQ_ENABLED=true` 인 컨테이너에서 시작 시 백그라운드로 돈다" 한 줄.

- [ ] **Step 5: 로컬 검증**

```bash
cd infra && docker compose --env-file .env up -d --build rabbitmq mysql redis arangodb arango-init llm-gateway prescription-api certificate-api spring-boot
```

`docker compose logs certificate-api | grep "certificate worker started"` 가 보이고, `docker compose logs prescription-api | grep -c "certificate worker"` 가 0 이어야 한다. 그 뒤 `LLM_PROVIDER=stub` 상태로 `python -m pytest tests/e2e -q -k certificate`.

- [ ] **Step 6: 커밋 · 푸시 · PR**

```bash
git add infra/docker-compose.yml infra/.env.example .github/workflows/ci.yml tests/e2e/test_core_flow.py Docs/03-api-endpoints.md
git commit -m "chore: 진단서 워커를 compose·CI e2e 에 배선하고 API 문서를 갱신한다"
git push -u origin feat/certificate-async-job
gh pr create --base main --title "feat: 진단서 생성을 RabbitMQ job + 폴링으로 비동기화한다" --body-file - <<'EOF'
## 요약
CloudFront(30~60s) · ALB(60s) 뒤에서 최대 180초 걸리는 진단서 생성이 끊기지 않도록 처방 검증과 같은 job 패턴으로 바꾼다.
- Spring: `certificate_job` · `POST /generate` 202 · `GET /api/certificate-jobs/{id}` · 결과 컨슈머 · 스위퍼. JVM 메모리 맵 제거.
- certificate-api: pika 워커(`CERTIFICATE_RABBITMQ_ENABLED`), 예산 110s.
- web: 서비스 함수 안에서 폴링. 컴포넌트 시그니처 유지. `/save` 에 `certificateJobId`.
설계: `Docs/superpowers/specs/2026-09-04-certificate-async-job-design.md`

## 검증
- `mvn test` · `pytest services/prescription` · `vitest` 전부 통과
- compose e2e 에 진단서 job 경로 추가
EOF
```

**gitops 후속 (이 PR 범위 밖)**: `charts/bitcomputer/values.yaml` 의 certificate-api 에 `CERTIFICATE_RABBITMQ_ENABLED=true` · `RABBITMQ_SSL_ENABLED=true` · `RABBITMQ_*` · 큐 이름 env 추가 → `chart-v0.2.0`.

---

## Self-Review

- **Spec coverage**: §1 흐름(T2·T4·T8·T9), §2.1 엔티티(T1), §2.2 시작·202·JWT 제거(T3·T5), §2.3 페이로드(T2), §2.4 컨슈머(T4), §2.5 폴링(T2·T5), §2.6 저장(T3·T5·T10), §2.7 스위퍼(T6), §2.8 설정(T1), §3 워커·예산·게이트(T7·T8), §4 프론트(T9·T10), §5 인프라·문서(T11), §7 테스트(각 태스크 + T11 e2e). gitops 차트 env 는 범위 밖으로 명시.
- **Placeholder scan**: 없음. 버튼 접근 이름(T10)과 llm-gateway 더미 env(T11)는 확인 명령을 적어 두었다.
- **Type consistency**: `CertificateJobService.start(CertificateAgentRequest, String)` / `getForUser(String, String)` / `findLlmStatus(String)` 가 T2·T3·T5 에서 동일. `saveCertificate(..., String certificateJobId)` 7인자 T3·T5 동일. `run_certificate_generation(req, budget_seconds=None)` T7·T8 동일. `pollCertificateJob(jobId, {signal, sleep})` T9·T10 동일. `buildDefaultCertificateTemplate` static T3·T4 동일.
