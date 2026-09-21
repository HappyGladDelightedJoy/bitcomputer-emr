import { fireEvent, render, screen, waitFor } from "@testing-library/react";
import { describe, expect, it, vi } from "vitest";

import CertificatePatientSearch from "../CertificatePatientSearch";

// @services 별칭이 vitest.config.ts 에 등록되지 않으면 이 컴포넌트를 import 하는
// 시점에 "Failed to resolve import '@services/certificate'" 로 테스트 파일 자체가
// 로드되지 못한다(리뷰어가 CertificatePatientSearch.tsx 에서 재현한 사례).
// 그래서 이 테스트는 별도 단언 없이도 "렌더가 된다"는 사실 자체로 별칭 배선을 검증한다.
vi.mock("@services/certificate", async () => {
  const actual = await vi.importActual<typeof import("@services/certificate")>(
    "@services/certificate"
  );
  return {
    ...actual,
    getAllPatients: vi.fn(),
    getPatientById: vi.fn(),
  };
});

vi.mock("@/services/http/client", async () => {
  const actual = await vi.importActual<typeof import("@/services/http/client")>(
    "@/services/http/client"
  );
  return {
    ...actual,
    get: vi.fn(),
  };
});

import { getAllPatients, getPatientById } from "@services/certificate";
import { get } from "@/services/http/client";

const mockedGetAllPatients = vi.mocked(getAllPatients);
const mockedGetPatientById = vi.mocked(getPatientById);
const mockedGet = vi.mocked(get);

describe("CertificatePatientSearch", () => {
  it("@services 별칭을 통해 정상적으로 렌더된다", () => {
    render(<CertificatePatientSearch onPatientFound={() => {}} />);
    expect(screen.getByText("환자 조회")).toBeInTheDocument();
  });
});

// 실측(2026-09-21, 12시간): get_list 8건에 search_patient 622건. 이 컴포넌트의
// "진료 완료 환자 조회"도 최대 20건까지 순차 getPatientById(→ search_patient)를
// 부르는 N+1 이었다 - WaitingStatus 와 함께 그 622건을 만든 두 소비자 중 하나다.
// get_all 한 번으로 대체되는지 렌더 경로로 확인한다.
describe("CertificatePatientSearch 완료 환자 조회의 N+1 제거", () => {
  it("최대 20건이어도 개별 getPatientById 대신 get_all 을 한 번만 호출한다", async () => {
    mockedGet.mockResolvedValue([
      {
        id: 1,
        patientId: 301,
        deptId: 1,
        entryDate: "2026-09-21T09:00:00",
        state: "completed",
        symptom: "",
      },
      {
        id: 2,
        patientId: 302,
        deptId: 1,
        entryDate: "2026-09-21T09:05:00",
        state: "completed",
        symptom: "",
      },
    ]);
    mockedGetAllPatients.mockResolvedValue([
      { id: 301, name: "완료환자일", phoneNumber: "010", identityNumber: "", birth: "1990-01-01", gender: "M" },
      { id: 302, name: "완료환자이", phoneNumber: "010", identityNumber: "", birth: "1990-01-02", gender: "F" },
    ]);

    render(<CertificatePatientSearch onPatientFound={() => {}} />);
    fireEvent.click(screen.getByRole("button", { name: "진료 완료 환자 조회" }));

    await waitFor(() => expect(screen.getByText(/완료환자일/)).toBeInTheDocument());
    expect(screen.getByText(/완료환자이/)).toBeInTheDocument();

    expect(mockedGetAllPatients).toHaveBeenCalledTimes(1);
    expect(mockedGetPatientById).not.toHaveBeenCalled();
  });

  it("get_list 를 state=completed 로 요청해 서버에서 미리 거른다", async () => {
    mockedGet.mockResolvedValue([]);
    mockedGetAllPatients.mockResolvedValue([]);

    render(<CertificatePatientSearch onPatientFound={() => {}} />);
    fireEvent.click(screen.getByRole("button", { name: "진료 완료 환자 조회" }));

    await waitFor(() => expect(mockedGet).toHaveBeenCalled());
    expect(mockedGet).toHaveBeenCalledWith(
      expect.stringContaining("/api/waiting/get_list"),
    );
    const [calledUrl] = mockedGet.mock.calls[0];
    expect(calledUrl).toContain("state=completed");
  });

  // 리뷰 지적: get_all 과 get_list 를 Promise.all 로 묶으면 get_all 만 실패해도
  // 전체가 실패로 처리돼, get_list 가 성공했음에도 목록 전체가 사라지는 화면 단위
  // 퇴행이 생긴다(예전에는 환자 상세 조회가 건별 try/catch 라 일부 실패해도 나머지
  // 행은 떴다). get_all 실패를 잡아 목록은 폴백 표시로라도 뜨는지 고정한다.
  it("get_list 는 성공하고 get_all 만 실패해도 목록이 폴백 표시로 뜬다", async () => {
    mockedGet.mockResolvedValue([
      {
        id: 1,
        patientId: 401,
        deptId: 1,
        entryDate: "2026-09-21T09:00:00",
        state: "completed",
        symptom: "",
      },
    ]);
    mockedGetAllPatients.mockRejectedValue(new Error("get_all failed"));

    render(<CertificatePatientSearch onPatientFound={() => {}} />);
    fireEvent.click(screen.getByRole("button", { name: "진료 완료 환자 조회" }));

    await waitFor(() => expect(screen.getByText(/환자 401/)).toBeInTheDocument());

    // "불러오지 못했습니다" 에러 문구로 목록 전체가 대체되지 않는다.
    expect(screen.queryByText("진료 완료 환자 목록을 불러오지 못했습니다.")).not.toBeInTheDocument();
  });

  // 리뷰 지적: 클라이언트 방어 필터(state === "completed")는 대소문자를 구분한다.
  // 테스트 H2(MODE=MySQL)는 비교가 대소문자를 구분하지만 prod MySQL 기본 collation 은
  // 구분하지 않아 서버 필터 결과가 두 환경에서 갈릴 수 있다 - 지금은 이 방어 필터가
  // 그 차이를 가려준다. "서버가 이미 걸렀지만"이라는 주석 때문에 다음 정리 때 제거될
  // 후보이므로, 제거 시 드러날 현재 동작(정확히 소문자 "completed" 만 통과)을 고정한다.
  it("state 가 정확히 소문자 completed 인 행만 통과시킨다(대소문자 방어 필터 고정)", async () => {
    mockedGet.mockResolvedValue([
      {
        id: 1,
        patientId: 501,
        deptId: 1,
        entryDate: "2026-09-21T09:00:00",
        state: "completed",
        symptom: "",
      },
      {
        id: 2,
        patientId: 502,
        deptId: 1,
        entryDate: "2026-09-21T09:05:00",
        state: "Completed",
        symptom: "",
      },
    ]);
    mockedGetAllPatients.mockResolvedValue([
      { id: 501, name: "완료환자삼", phoneNumber: "010", identityNumber: "", birth: "1990-01-01", gender: "M" },
      { id: 502, name: "완료환자사", phoneNumber: "010", identityNumber: "", birth: "1990-01-02", gender: "F" },
    ]);

    render(<CertificatePatientSearch onPatientFound={() => {}} />);
    fireEvent.click(screen.getByRole("button", { name: "진료 완료 환자 조회" }));

    await waitFor(() => expect(screen.getByText(/완료환자삼/)).toBeInTheDocument());
    expect(screen.queryByText(/완료환자사/)).not.toBeInTheDocument();
  });
});
