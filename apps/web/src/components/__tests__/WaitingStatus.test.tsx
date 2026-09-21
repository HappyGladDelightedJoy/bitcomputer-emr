import { render, screen, waitFor } from "@testing-library/react";
import { describe, expect, it, vi } from "vitest";

import WaitingStatus from "../WaitingStatus";

// 실측(2026-09-21, 12시간): get_list 8건에 search_patient 622건 - 대기 목록의
// 고유 patientId 마다 순차 POST search_patient 를 부르는 N+1 이 원인이다.
// 이 테스트는 그 루프가 사라지고 GET /api/patients/get_all 한 번으로
// 환자 정보를 채우는지를 렌더 경로로 확인한다.
vi.mock("@/services/http/client", async () => {
  const actual = await vi.importActual<typeof import("@/services/http/client")>(
    "@/services/http/client"
  );
  return {
    ...actual,
    get: vi.fn(),
    post: vi.fn(),
    put: vi.fn(),
    del: vi.fn(),
  };
});

vi.mock("@services/certificate", async () => {
  const actual = await vi.importActual<typeof import("@services/certificate")>(
    "@services/certificate"
  );
  return {
    ...actual,
    getAllPatients: vi.fn(),
  };
});

import { get, post } from "@/services/http/client";
import { getAllPatients } from "@services/certificate";

const mockedGet = vi.mocked(get);
const mockedPost = vi.mocked(post);
const mockedGetAllPatients = vi.mocked(getAllPatients);

describe("WaitingStatus 환자 정보 조회", () => {
  it("고유 patientId 마다 search_patient 를 순차 호출하지 않고 get_all 을 한 번만 호출한다", async () => {
    mockedGet.mockResolvedValue([
      {
        id: 1,
        patientId: 101,
        deptId: 1,
        symptom: "",
        entryDate: "2026-09-21T09:00:00",
        state: "waiting",
      },
      {
        id: 2,
        patientId: 102,
        deptId: 1,
        symptom: "",
        entryDate: "2026-09-21T09:05:00",
        state: "waiting",
      },
      {
        id: 3,
        patientId: 101,
        deptId: 1,
        symptom: "",
        entryDate: "2026-09-21T09:10:00",
        state: "completed",
      },
    ]);
    mockedGetAllPatients.mockResolvedValue([
      { id: 101, name: "환자일", phoneNumber: "010-0000-0001", identityNumber: "", birth: "1990-01-01", gender: "M" },
      { id: 102, name: "환자이", phoneNumber: "010-0000-0002", identityNumber: "", birth: "1990-01-02", gender: "F" },
    ]);

    render(<WaitingStatus />);

    await waitFor(() => expect(screen.getByText("환자일")).toBeInTheDocument());
    expect(screen.getByText("환자이")).toBeInTheDocument();

    // 대기 목록에 고유 patientId 가 2개(101, 102) 있어도 get_all 은 딱 한 번만 불린다.
    expect(mockedGetAllPatients).toHaveBeenCalledTimes(1);
    // search_patient 는 POST 이므로 post 가 전혀 호출되지 않아야 N+1 이 제거된 것이다.
    expect(mockedPost).not.toHaveBeenCalled();
  });

  it("대시보드에 두 번 마운트돼도(환자접수/진료실) 각 인스턴스는 get_all 을 한 번만 부른다", async () => {
    mockedGet.mockResolvedValue([
      {
        id: 1,
        patientId: 201,
        deptId: 1,
        symptom: "",
        entryDate: "2026-09-21T09:00:00",
        state: "waiting",
      },
    ]);
    mockedGetAllPatients.mockResolvedValue([
      { id: 201, name: "환자삼", phoneNumber: "010-0000-0003", identityNumber: "", birth: "1990-01-03", gender: "M" },
    ]);

    render(
      <>
        <WaitingStatus />
        <WaitingStatus />
      </>
    );

    await waitFor(() => expect(screen.getAllByText("환자삼")).toHaveLength(2));

    expect(mockedGetAllPatients).toHaveBeenCalledTimes(2);
    expect(mockedPost).not.toHaveBeenCalled();
  });

  // 리뷰 지적: 예전에는 환자별 search_patient 가 건별 try/catch 라 한 환자 조회
  // 실패가 그 행에만 영향을 줬다. get_all 한 번으로 바꾼 뒤에는 get_all 이
  // 실패하면 patientInfoMap 이 통째로 비어 모든 행이 "환자 {id}"/성별 '-'/생년 '-'
  // 로 떨어진다. 화면이 완전히 비지는 않는지(대기 목록 자체는 뜨는지)와 그 폴백
  // 표시를 고정한다.
  it("get_all 이 실패해도 대기 목록은 폴백 표시로 뜬다", async () => {
    mockedGet.mockResolvedValue([
      {
        id: 1,
        patientId: 601,
        deptId: 1,
        symptom: "",
        entryDate: "2026-09-21T09:00:00",
        state: "waiting",
      },
    ]);
    mockedGetAllPatients.mockRejectedValue(new Error("get_all failed"));

    render(<WaitingStatus />);

    await waitFor(() => expect(screen.getByText("환자 601")).toBeInTheDocument());
    expect(screen.getAllByText("-").length).toBeGreaterThan(0);
  });
});
