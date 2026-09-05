import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";

vi.mock("../http/client", () => ({
  post: vi.fn(),
  get: vi.fn(),
  http: vi.fn(),
}));

import { get, post } from "../http/client";
import { HttpError } from "../http/types";
import {
  CERTIFICATE_POLL_INTERVAL_MS,
  CERTIFICATE_POLL_MAX_ATTEMPTS,
  CERTIFICATE_POLL_MAX_CONSECUTIVE_FAILURES,
  generateDocumentCertificateByHistory,
  getCertificateJob,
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

  it("일시 오류 후 DONE 이 오면 성공한다", async () => {
    mockedGet
      .mockRejectedValueOnce(new Error("network hiccup"))
      .mockResolvedValueOnce({
        jobId: "j", historyId: 1, status: "DONE",
        result: { medicalCertificate: "소견", llmStatus: "real", verification: null },
      });

    const job = await pollCertificateJob("j", { sleep: noSleep });

    expect(job.status).toBe("DONE");
    expect(mockedGet).toHaveBeenCalledTimes(2);
  });

  it("일반 오류가 연속 3회면 던진다", async () => {
    mockedGet.mockRejectedValue(new Error("network hiccup"));

    await expect(pollCertificateJob("j", { sleep: noSleep })).rejects.toThrow("network hiccup");
    expect(mockedGet).toHaveBeenCalledTimes(CERTIFICATE_POLL_MAX_CONSECUTIVE_FAILURES);
  });

  it("404 HttpError 는 첫 호출에서 바로 던진다", async () => {
    mockedGet.mockRejectedValue(new HttpError("not found", 404));

    await expect(pollCertificateJob("j", { sleep: noSleep })).rejects.toThrow("not found");
    expect(mockedGet).toHaveBeenCalledTimes(1);
  });

  it("signal 이 있으면 getCertificateJob 호출에 그대로 전달된다", async () => {
    mockedGet.mockResolvedValueOnce({
      jobId: "j", historyId: 1, status: "DONE",
      result: { medicalCertificate: "소견", llmStatus: "real", verification: null },
    });
    const controller = new AbortController();

    await getCertificateJob("j", controller.signal);

    expect(mockedGet).toHaveBeenCalledWith(
      "/api/certificate-jobs/j",
      expect.objectContaining({ signal: controller.signal })
    );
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
