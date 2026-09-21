"use client";

import { useState } from "react";
import styles from "./CertificatePatientSearch.module.css";
import { Button, Field, Panel, Table, rowActivateProps } from "@/components/ui";
import { getAllPatients, getPatientById } from "@services/certificate";
import { get } from "@/services/http/client";
import type { PatientDTO } from "@services/certificate";

export interface CertificatePatientInfo {
  patientId: number;
  patientNumber: string;
  patientName: string;
  identityNumber: string;
  birth: string;
  gender: string;
}

interface Props {
  onPatientFound: (patient: CertificatePatientInfo) => void;
}

interface WaitingPatient {
  id: number;
  patientId: number;
  deptId: number;
  symptom?: string | null;
  entryDate: string;
  state: string;
  patientName?: string;
  department?: string;
  doctor?: string;
}

interface CompletedVisitPatient extends CertificatePatientInfo {
  waitingId: number;
  entryDate: string;
  symptom?: string | null;
}

export default function CertificatePatientSearch({ onPatientFound }: Props) {
  const [patientNumber, setPatientNumber] = useState("");
  const [loading, setLoading] = useState(false);
  const [completedLoading, setCompletedLoading] = useState(false);
  const [error, setError] = useState<string | null>(null);
  const [found, setFound] = useState<CertificatePatientInfo | null>(null);
  const [completedPatients, setCompletedPatients] = useState<CompletedVisitPatient[]>([]);

  const toCertificatePatientInfo = (detail: PatientDTO): CertificatePatientInfo => ({
    patientId: detail.id,
    patientNumber: String(detail.id),
    patientName: detail.name,
    identityNumber: detail.identityNumber ?? "",
    birth: detail.birth ?? "",
    gender: detail.gender ?? "",
  });

  const handleSearch = async () => {
    const trimmed = patientNumber.trim();
    if (!trimmed) return;

    setLoading(true);
    setError(null);
    setFound(null);

    try {
      // 1. 전체 환자 목록에서 입력값과 일치하는 환자 찾기
      //    - 숫자면 patient.id 와 비교, 아니면 identityNumber 와 비교
      const allPatients = await getAllPatients();
      const isNumeric = /^\d+$/.test(trimmed);
      let matched: PatientDTO | undefined;

      if (isNumeric) {
        matched = allPatients.find((p) => String(p.id) === trimmed);
      } else {
        matched = allPatients.find((p) => p.identityNumber === trimmed);
      }

      if (!matched) {
        setError("해당 환자번호로 조회된 환자가 없습니다.");
        return;
      }

      // 2. 상세 조회로 최신 정보 확인 (실패하면 get_all 결과 그대로 사용)
      let detail: PatientDTO = matched;
      try {
        detail = await getPatientById(matched.id);
      } catch {
        // get_all 결과 그대로 사용
      }

      const info = toCertificatePatientInfo(detail);

      setFound(info);
      onPatientFound(info);
    } catch {
      setError("조회 중 오류가 발생했습니다.");
    } finally {
      setLoading(false);
    }
  };

  const handleKeyDown = (e: React.KeyboardEvent<HTMLInputElement>) => {
    if (e.key === "Enter") handleSearch();
  };

  const handleLoadCompletedPatients = async () => {
    setCompletedLoading(true);
    setError(null);
    try {
      // 서버에 completed 만 요청한다(하위 호환 파라미터, 생략하면 지금까지와
      // 같은 전체 응답). 환자 상세도 20건씩 순차 getPatientById(→ search_patient)
      // 대신 get_all 한 번으로 채운다 - 실측(2026-09-21, 12시간) get_list 8건에
      // search_patient 622건을 만든 두 N+1 중 하나였다.
      //
      // get_all 실패를 get_list 실패와 묶지 않는다. 예전에는 환자 상세 조회
      // (getPatientById)가 건별로 try/catch 돼 있어 일부만 실패해도 나머지 행은
      // 정상적으로 떴다. get_all 을 Promise.all 로 묶으면 get_all 만 실패해도
      // 전체가 조회 실패로 처리돼 get_list 가 성공했음에도 목록 전체가 사라지는
      // 화면 단위 퇴행이 생긴다. get_all 실패는 여기서 잡아 빈 배열로 폴백해
      // 아래 patientById.get() 폴백 분기(환자 {id} 표시)로 넘긴다.
      const [waitingList, allPatients] = await Promise.all([
        get<WaitingPatient[]>("/api/waiting/get_list?state=completed"),
        getAllPatients().catch((error) => {
          console.error("완료 환자 상세 조회 실패:", error);
          return [] as PatientDTO[];
        }),
      ]);
      const patientById = new Map(allPatients.map((p) => [p.id, p]));

      const completed = waitingList
        // 서버가 이미 걸렀지만, 파라미터가 무시되는 환경(구버전 API 등)에서도
        // 완료가 아닌 건이 섞이지 않도록 방어적으로 한 번 더 거른다.
        .filter((item) => item.state === "completed")
        .sort((a, b) => new Date(b.entryDate).getTime() - new Date(a.entryDate).getTime())
        .slice(0, 20);

      const rows: CompletedVisitPatient[] = completed.map((visit) => {
        const detail = patientById.get(visit.patientId);
        if (detail) {
          return {
            ...toCertificatePatientInfo(detail),
            waitingId: visit.id,
            entryDate: visit.entryDate,
            symptom: visit.symptom,
          };
        }
        return {
          patientId: visit.patientId,
          patientNumber: String(visit.patientId),
          patientName: visit.patientName ?? `환자 ${visit.patientId}`,
          identityNumber: "",
          birth: "",
          gender: "",
          waitingId: visit.id,
          entryDate: visit.entryDate,
          symptom: visit.symptom,
        };
      });

      setCompletedPatients(rows);
      if (rows.length === 0) {
        setError("진료 완료 상태의 환자가 없습니다.");
      }
    } catch {
      setError("진료 완료 환자 목록을 불러오지 못했습니다.");
    } finally {
      setCompletedLoading(false);
    }
  };

  const handleSelectCompletedPatient = (patient: CompletedVisitPatient) => {
    const info: CertificatePatientInfo = {
      patientId: patient.patientId,
      patientNumber: patient.patientNumber,
      patientName: patient.patientName,
      identityNumber: patient.identityNumber,
      birth: patient.birth,
      gender: patient.gender,
    };
    setFound(info);
    setPatientNumber(info.patientNumber);
    onPatientFound(info);
  };

  return (
    <Panel className={styles.container} title="환자 조회">
      <div className={styles.body}>
        <Field label="환자번호" htmlFor="certificate-patient-number">
          <input
            id="certificate-patient-number"
            type="text"
            value={patientNumber}
            onChange={(e) => setPatientNumber(e.target.value)}
            onKeyDown={handleKeyDown}
            placeholder="환자번호 입력"
          />
        </Field>

        <div className={styles.actionsColumn}>
          <Button
            type="button"
            variant="secondary"
            onClick={handleSearch}
            disabled={loading || !patientNumber.trim()}
            loading={loading}
          >
            조회
          </Button>

          <Button
            type="button"
            variant="secondary"
            onClick={handleLoadCompletedPatients}
            disabled={completedLoading}
            loading={completedLoading}
          >
            진료 완료 환자 조회
          </Button>
        </div>

        {error && <p className={styles.error}>{error}</p>}

        {completedPatients.length > 0 && (
          <div className={styles.completedList}>
            <p className={styles.resultTitle}>진료 완료 환자</p>
            <Table dense>
              <thead>
                <tr>
                  <th scope="col">환자</th>
                  <th scope="col">접수일시</th>
                </tr>
              </thead>
              <tbody>
                {completedPatients.map((patient) => (
                  <tr
                    key={`${patient.waitingId}-${patient.patientId}`}
                    onClick={() => handleSelectCompletedPatient(patient)}
                    {...rowActivateProps(() => handleSelectCompletedPatient(patient))}
                  >
                    <td>
                      {patient.patientName} ({patient.patientNumber})
                    </td>
                    <td>{patient.entryDate.slice(0, 16).replace("T", " ")}</td>
                  </tr>
                ))}
              </tbody>
            </Table>
          </div>
        )}

        {found && (
          <div className={styles.result}>
            <p className={styles.resultTitle}>조회 결과</p>
            <div className={styles.resultRow}>
              <span className={styles.resultLabel}>환자번호</span>
              <span className={styles.resultValue}>{found.patientNumber}</span>
            </div>
            <div className={styles.resultRow}>
              <span className={styles.resultLabel}>성명</span>
              <span className={styles.resultValue}>{found.patientName}</span>
            </div>
            {found.identityNumber && (
              <div className={styles.resultRow}>
                <span className={styles.resultLabel}>주민번호</span>
                <span className={styles.resultValue}>{found.identityNumber}</span>
              </div>
            )}
            {found.birth && (
              <div className={styles.resultRow}>
                <span className={styles.resultLabel}>생년월일</span>
                <span className={styles.resultValue}>{found.birth}</span>
              </div>
            )}
          </div>
        )}
      </div>
    </Panel>
  );
}
