"use client";

import { useEffect, useState } from "react";
import { Button, Panel } from "@/components/ui";
import styles from "./Calender.module.css";
import { getPatientHistories } from "@/services/history";
import type { HistoryEntry } from "@/types/history";

type CalenderProps = {
  employeeId: number;
  patientId?: number | null;
  refreshKey?: number;
};

function formatLocalDate(date: Date) {
  const year = date.getFullYear();
  const month = String(date.getMonth() + 1).padStart(2, "0");
  const day = String(date.getDate()).padStart(2, "0");
  return `${year}-${month}-${day}`;
}

function toDateKey(value: string | Date | null | undefined) {
  if (!value) return null;
  const date = typeof value === "string" ? new Date(value) : value;
  if (Number.isNaN(date.getTime())) {
    return null;
  }
  return formatLocalDate(date);
}

export default function Calender({ employeeId, patientId, refreshKey }: CalenderProps) {
  // 남은 위험 하나. 이 초기값도 서버/클라이언트에서 각각 평가되므로 **달이
  // 바뀌는 순간과 00:00~09:00 KST 가 겹치면** 그리드 전체가 어긋난다.
  // 아래 today 와 달리 여기를 null 로 두면 마운트 전에 달력을 못 그리므로
  // 화면 구조를 바꿔야 한다. 겹칠 확률이 낮아 지금은 두고, 그리드를 마운트
  // 이후에만 그리도록 바꿀 때 함께 정리한다.
  const [currentDate, setCurrentDate] = useState(new Date());
  const [selectedDate, setSelectedDate] = useState<Date | null>(null);
  const [historyDateSet, setHistoryDateSet] = useState<Set<string>>(() => new Set());

  const year = currentDate.getFullYear();
  const month = currentDate.getMonth();

  // 이전 달로 이동
  const goToPreviousMonth = () => {
    setCurrentDate(new Date(year, month - 1, 1));
  };

  // 다음 달로 이동
  const goToNextMonth = () => {
    setCurrentDate(new Date(year, month + 1, 1));
  };

  // 오늘로 이동
  const goToToday = () => {
    const today = new Date();
    setCurrentDate(today);
    setSelectedDate(today);
  };

  // 날짜 선택
  const handleDateClick = (date: Date) => {
    setSelectedDate(date);
  };

  // 달력 그리드 생성
  const getCalendarDays = () => {
    const firstDay = new Date(year, month, 1);
    const lastDay = new Date(year, month + 1, 0);
    const startDate = new Date(firstDay);
    startDate.setDate(startDate.getDate() - firstDay.getDay()); // 주의 시작일로 조정

    const days: Date[] = [];
    const current = new Date(startDate);

    // 6주 * 7일 = 42일
    for (let i = 0; i < 42; i++) {
      days.push(new Date(current));
      current.setDate(current.getDate() + 1);
    }

    return days;
  };

  const calendarDays = getCalendarDays();
  /**
   * ActionBar 와 같은 이유로 마운트 후에 잡는다. 컨테이너는 `TZ=UTC`,
   * 브라우저는 KST 라 00:00~09:00 KST 사이에는 "오늘" 이 하루 어긋난다.
   *
   * 여기서 어긋나면 텍스트가 아니라 `className` 이 달라지므로 증상이 더
   * 조용하다 - 하이드레이션 경고 없이 엉뚱한 날에 오늘 표시가 붙는 형태로
   * 나타날 수 있다.
   *
   * 마운트 전에는 어느 날도 오늘이 아니다. 한 프레임 뒤 표시가 붙는다.
   */
  const [today, setToday] = useState<Date | null>(null);

  useEffect(() => {
    setToday(new Date());
  }, []);

  const isToday = (date: Date) => {
    if (!today) return false;
    return (
      date.getDate() === today.getDate() &&
      date.getMonth() === today.getMonth() &&
      date.getFullYear() === today.getFullYear()
    );
  };

  const isSelected = (date: Date) => {
    if (!selectedDate) return false;
    return (
      date.getDate() === selectedDate.getDate() &&
      date.getMonth() === selectedDate.getMonth() &&
      date.getFullYear() === selectedDate.getFullYear()
    );
  };

  const isCurrentMonth = (date: Date) => {
    return date.getMonth() === month;
  };

  const getDayOfWeek = (dayIndex: number) => {
    const days = ["일", "월", "화", "수", "목", "금", "토"];
    return days[dayIndex];
  };

  const formatMonthYear = () => `${year}년 ${month + 1}월`;

  useEffect(() => {
    if (!patientId) {
      setHistoryDateSet(new Set());
      setSelectedDate(null);
      return;
    }

    const endDate = new Date();
    const startDate = new Date(endDate);
    startDate.setFullYear(startDate.getFullYear() - 5);

    const startDateStr = formatLocalDate(startDate);
    const endDateStr = formatLocalDate(endDate);

    getPatientHistories(employeeId, patientId, startDateStr, endDateStr)
      .then((res) => {
        const histories = Array.isArray(res.histories) ? res.histories : [];
        const nextSet = new Set<string>();
        histories.forEach((history: HistoryEntry) => {
          const key = toDateKey(history.entryDate);
          if (key) {
            nextSet.add(key);
          }
        });
        setHistoryDateSet(nextSet);
      })
      .catch((error) => {
        console.error("캘린더 히스토리 조회 실패:", error);
        setHistoryDateSet(new Set());
      });
  }, [employeeId, patientId, refreshKey]);

  useEffect(() => {
    if (!patientId || historyDateSet.size === 0) {
      return;
    }
    const latest = [...historyDateSet]
      .map((key) => new Date(key))
      .filter((date) => !Number.isNaN(date.getTime()))
      .sort((a, b) => b.getTime() - a.getTime())[0];

    if (latest) {
      setSelectedDate(latest);
      setCurrentDate(new Date(latest.getFullYear(), latest.getMonth(), 1));
    }
  }, [historyDateSet, patientId]);

  return (
    <Panel className={styles.container}>
      <div className={styles.header}>
        <Button type="button" variant="ghost" size="sm" onClick={goToPreviousMonth} aria-label="이전 달">
          ←
        </Button>
        <div className={styles.monthYear}>{formatMonthYear()}</div>
        <div className={styles.headerRight}>
          <Button type="button" variant="secondary" size="sm" onClick={goToToday}>
            오늘
          </Button>
          <Button type="button" variant="ghost" size="sm" onClick={goToNextMonth} aria-label="다음 달">
            →
          </Button>
        </div>
      </div>

      <div className={styles.weekdays}>
        {[0, 1, 2, 3, 4, 5, 6].map((dayIndex) => (
          <div
            key={dayIndex}
            className={`${styles.weekday} ${
              dayIndex === 0
                ? styles.sunday
                : dayIndex === 6
                ? styles.saturday
                : ""
            }`}
          >
            {getDayOfWeek(dayIndex)}
          </div>
        ))}
      </div>

      <div className={styles.daysGrid}>
        {calendarDays.map((date, index) => {
          const dayOfWeek = date.getDay();
          const dateKey = toDateKey(date);
          const hasHistory = dateKey ? historyDateSet.has(dateKey) : false;
          const isCurrent = isCurrentMonth(date);
          const isTodayDate = isToday(date);
          const isSelectedDate = isSelected(date);

          return (
            <button
              key={index}
              type="button"
              className={`${styles.day} ${
                !isCurrent ? styles.otherMonth : ""
              } ${dayOfWeek === 0 ? styles.sunday : ""} ${
                dayOfWeek === 6 ? styles.saturday : ""
              } ${isTodayDate ? styles.today : ""} ${
                isSelectedDate ? styles.selected : ""
              } ${
                hasHistory ? styles.hasHistory : ""
              }`}
              onClick={() => handleDateClick(date)}
            >
              {date.getDate().toString().padStart(2, "0")}
            </button>
          );
        })}
      </div>
    </Panel>
  );
}
