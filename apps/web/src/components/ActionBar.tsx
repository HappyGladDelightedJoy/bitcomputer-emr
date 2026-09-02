"use client";

import { useEffect, useState } from "react";
import { Button } from "@/components/ui";
import styles from "./ActionBar.module.css";
import SearchPatientModal from "./SearchPatientModal";
import { PatientInfo } from "./PatientInfoBar";

type ActionBarProps = {
  onPatientSelect: (patient: PatientInfo, visit?: unknown) => void;
  onRegisterClick?: () => void;
  isRegisterPrimary?: boolean;
};

export default function ActionBar({ onPatientSelect, onRegisterClick, isRegisterPrimary = false }: ActionBarProps) {
  const [isSearchModalOpen, setIsSearchModalOpen] = useState(false);

  /**
   * 오늘 날짜는 **마운트 후에** 계산한다.
   *
   * 렌더 중에 `new Date()` 를 부르면 서버와 브라우저가 서로 다른 문자열을
   * 만든다. 컨테이너는 `TZ=UTC` 로 뜨고(감사 로그를 UTC-naive 로 저장하기
   * 위한 의도적 설정) 브라우저는 KST 라, 00:00~09:00 KST 사이에는 날짜가
   * 하루 어긋난다. 그러면 하이드레이션이 깨진다:
   *
   *   Minified React error 418  (args[]=text)
   *
   * "use client" 여도 Next.js 는 이 컴포넌트를 서버에서 한 번 렌더하므로
   * 클라이언트 컴포넌트라는 것만으로는 안전하지 않다.
   *
   * 서버는 빈 문자열을 그리고 클라이언트가 채운다. 서버에는 사용자의
   * 시간대를 알 방법이 없으므로, 어느 쪽 값을 쓸지 고를 수 있는 시점이
   * 마운트 이후뿐이다.
   */
  const [today, setToday] = useState("");

  useEffect(() => {
    setToday(
      new Date().toLocaleDateString("ko-KR", {
        year: "numeric",
        month: "long",
        day: "numeric",
        weekday: "long",
      }),
    );
  }, []);

  const handleSearchClick = () => {
    setIsSearchModalOpen(true);
  };

  const closeSearchModal = () => {
    setIsSearchModalOpen(false);
  };

  return (
    <>
      <div className={styles.actionBar}>
        <div className={styles.leftSection}>
          <span className={styles.date}>{today}</span>
        </div>

        <div className={styles.rightSection}>
          <Button
            type="button"
            variant={isRegisterPrimary ? "primary" : "secondary"}
            onClick={onRegisterClick}
          >
            환자 등록
          </Button>
          <Button type="button" variant="secondary" onClick={handleSearchClick}>
            환자 조회
          </Button>
        </div>
      </div>

      <SearchPatientModal
        open={isSearchModalOpen}
        onClose={closeSearchModal}
        title="환자 조회"
        onSelectPatient={(patient) => {
          onPatientSelect(patient);
        }}
      />
    </>
  );
}
