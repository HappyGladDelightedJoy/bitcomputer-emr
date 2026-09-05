import type { InternalAxiosRequestConfig } from "axios";
import { get, http, post } from "./http/client";
import { HttpError } from "./http/types";
import { fetchDiagnosesPage } from "./diagnoses";
import type { Verification } from "@/utils/verificationNotice";

export interface DocumentGenerateRequest {
  diseaseCode: string;
  prescriptionCode: string;
  prescriptionName: string;
  certificateType?: "GENERAL" | "MILITARY";
  diagnosisKind?: string;
  purpose?: string;
}

export interface DocumentGenerateByHistoryRequest {
  historyId: number;
  certificateType?: "GENERAL" | "MILITARY";
  diagnosisKind?: string;
  purpose?: string;
}

export interface DocumentEvaluateRequest {
  medicalCertificate: string;
  diseaseCode: string;
  prescriptionCode: string;
  prescriptionName: string;
}

export interface DocumentEvaluateDetail {
  index: number;
  hypothesis: string;
  judgment: string;
  reason: string;
}

export interface DocumentEvaluateResponse {
  score: number;
  entailmentCount: number;
  totalPairs: number;
  premise: string;
  details: DocumentEvaluateDetail[];
}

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
// 폴링 GET 은 네트워크 일시 오류(타임아웃, 순간적인 5xx 등)에 관용적이어야 한다 -
// 매 요청마다 실패했다고 바로 포기하면 서버가 잠깐 느려지기만 해도 생성이 실패로 뜬다.
// 다만 401/404 처럼 재시도해도 나아지지 않는 오류는 즉시 포기한다.
export const CERTIFICATE_POLL_MAX_CONSECUTIVE_FAILURES = 3;
const CERTIFICATE_START_TIMEOUT_MS = 15000;

export async function getCertificateJob(
  jobId: string,
  signal?: AbortSignal
): Promise<CertificateJobResponse> {
  return get<CertificateJobResponse>(`/api/certificate-jobs/${jobId}`, {
    timeout: CERTIFICATE_POLL_REQUEST_TIMEOUT_MS,
    signal,
  });
}

const defaultSleep = (ms: number, signal?: AbortSignal) =>
  new Promise<void>((resolve, reject) => {
    if (signal?.aborted) {
      reject(new Error("진단서 생성이 취소되었습니다."));
      return;
    }
    const timer = window.setTimeout(() => {
      signal?.removeEventListener("abort", onAbort);
      resolve();
    }, ms);
    function onAbort() {
      window.clearTimeout(timer);
      reject(new Error("진단서 생성이 취소되었습니다."));
    }
    signal?.addEventListener("abort", onAbort, { once: true });
  });

export async function pollCertificateJob(
  jobId: string,
  options?: { signal?: AbortSignal; sleep?: (ms: number, signal?: AbortSignal) => Promise<void> }
): Promise<CertificateJobResponse> {
  const sleep = options?.sleep ?? defaultSleep;
  const signal = options?.signal;
  let consecutiveFailures = 0;
  for (let attempt = 0; attempt < CERTIFICATE_POLL_MAX_ATTEMPTS; attempt += 1) {
    if (signal?.aborted) throw new Error("진단서 생성이 취소되었습니다.");
    let job: CertificateJobResponse | null = null;
    try {
      job = await getCertificateJob(jobId, signal);
      consecutiveFailures = 0;
    } catch (error) {
      if (error instanceof HttpError && (error.status === 401 || error.status === 404)) {
        throw error;
      }
      consecutiveFailures += 1;
      if (consecutiveFailures >= CERTIFICATE_POLL_MAX_CONSECUTIVE_FAILURES) {
        throw error;
      }
    }
    if (job && (job.status === "DONE" || job.status === "FAILED")) return job;
    await sleep(CERTIFICATE_POLL_INTERVAL_MS, signal);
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
    signal: options?.signal,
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

export async function evaluateDocumentCertificate(
  body: DocumentEvaluateRequest
): Promise<DocumentEvaluateResponse> {
  return post<DocumentEvaluateResponse, DocumentEvaluateRequest>(
    "/api/agent/document/evaluate",
    body,
    { timeout: CERTIFICATE_EVALUATE_TIMEOUT_MS }
  );
}

export type DocumentFeedbackType = "APPROVE" | "MODIFY" | "REJECT" | "NONE";

/** multipart/form-data — 필드명은 백엔드 스펙과 동일하게 유지 */
export async function saveDocumentCertificate(formData: FormData): Promise<unknown> {
  const res = await http().post<unknown>(
    "/api/agent/document/save",
    formData,
    {
      // axios 기본 Content-Type: application/json 이 FormData를 깨뜨림 → boundary 없이 JSON 직렬화됨
      transformRequest: [
        (data, rawHeaders) => {
          if (data instanceof FormData) {
            const headers = rawHeaders as InternalAxiosRequestConfig["headers"];
            if (headers && typeof headers.delete === "function") {
              headers.delete("Content-Type");
            } else if (headers && typeof headers === "object") {
              delete (headers as Record<string, unknown>)["Content-Type"];
            }
          }
          return data;
        },
      ],
    }
  );
  return res.data;
}

/** POST /api/agent/prescription/recommend 요청(JSON 스네이크 케이스) */
export interface PrescriptionRecommendRequestBody {
  history_diagnose_id: number;
}

export interface RecommendedPrescriptionItem {
  rank: number;
  prescription_code: string;
  prescription_name: string;
  reason: string;
  confidence_score: number;
}

/** 백엔드 직렬화(camelCase / snake_case) 모두 허용. 인증은 로그인·JWT와 동일 */
export type PrescriptionRecommendResponse = {
  history_diagnose_id?: number;
  patient_id?: number;
  /** 오타 대비 */
  history_dignose_id?: number;
  recommended_prescriptions?: RecommendedPrescriptionItem[];
  recommendedPrescriptions?: RecommendedPrescriptionItem[];
};

/**
 * 백엔드 추천 API 미구현 시 UI 검증용 — 실제 응답을 받은 뒤 추천 목록만 더미로 교체.
 * DB에 diagnose 가 있으면 상위 3건 코드를 써서 「적용」 시 마스터 조회가 되도록 함.
 */
async function buildLocalDummyRecommendedPrescriptions(): Promise<RecommendedPrescriptionItem[]> {
  try {
    const page = await fetchDiagnosesPage(0, 3);
    const rows = page.items.slice(0, 3);
    if (rows.length > 0) {
      return rows.map((d, i) => ({
        rank: i + 1,
        prescription_code: d.code,
        prescription_name: d.name,
        reason: "로컬 더미 추천 (백엔드 /api/agent/prescription/recommend 미연동)",
        confidence_score: Math.max(0.55, 0.92 - i * 0.08),
      }));
    }
  } catch {
    // ignore — 아래 고정 더미로 폴백
  }

  return [
    {
      rank: 1,
      prescription_code: "DUMMY-A",
      prescription_name: "더미 처방 A",
      reason: "DB 처방 마스터 없음 — 코드가 DB와 맞지 않으면 적용 시 조회 실패",
      confidence_score: 0.88,
    },
    {
      rank: 2,
      prescription_code: "DUMMY-B",
      prescription_name: "더미 처방 B",
      reason: "로컬 더미 (백엔드 미연동)",
      confidence_score: 0.72,
    },
    {
      rank: 3,
      prescription_code: "DUMMY-C",
      prescription_name: "더미 처방 C",
      reason: "로컬 더미 (백엔드 미연동)",
      confidence_score: 0.61,
    },
  ];
}

/** 백엔드 snake_case / camelCase 모두 허용. 유효 항목이 없으면 null */
function extractRemoteRecommendations(
  remote: PrescriptionRecommendResponse
): RecommendedPrescriptionItem[] | null {
  const raw = remote.recommended_prescriptions ?? remote.recommendedPrescriptions;
  if (!Array.isArray(raw) || raw.length === 0) return null;

  const out: RecommendedPrescriptionItem[] = [];
  for (const row of raw) {
    if (!row || typeof row !== "object") continue;
    const r = row as unknown as Record<string, unknown>;
    const rank = typeof r.rank === "number" ? r.rank : Number(r.rank);
    const code =
      (typeof r.prescription_code === "string" && r.prescription_code) ||
      (typeof r.prescriptionCode === "string" && r.prescriptionCode) ||
      "";
    const name =
      (typeof r.prescription_name === "string" && r.prescription_name) ||
      (typeof r.prescriptionName === "string" && r.prescriptionName) ||
      "";
    const reason = typeof r.reason === "string" ? r.reason : "";
    const scoreRaw = r.confidence_score ?? r.confidenceScore;
    const confidence_score = typeof scoreRaw === "number" ? scoreRaw : Number(scoreRaw);
    if (!Number.isFinite(rank) || !code) continue;
    out.push({
      rank,
      prescription_code: code,
      prescription_name: name,
      reason,
      confidence_score: Number.isFinite(confidence_score) ? confidence_score : 0,
    });
  }
  return out.length > 0 ? out : null;
}

export async function recommendPrescription(
  body: PrescriptionRecommendRequestBody
): Promise<PrescriptionRecommendResponse> {
  let remote: PrescriptionRecommendResponse = {};
  let apiSucceeded = false;
  try {
    remote = await post<PrescriptionRecommendResponse, PrescriptionRecommendRequestBody>(
      "/api/agent/prescription/recommend",
      body
    );
    apiSucceeded = true;
  } catch {
    // 네트워크/404/스펙 불일치 등 — 더미 추천만 사용
  }

  const fromApi = apiSucceeded ? extractRemoteRecommendations(remote) : null;
  const list =
    fromApi != null && fromApi.length > 0
      ? fromApi
      : await buildLocalDummyRecommendedPrescriptions();

  return {
    ...remote,
    history_diagnose_id: body.history_diagnose_id,
    recommended_prescriptions: list,
    recommendedPrescriptions: undefined,
  };
}
