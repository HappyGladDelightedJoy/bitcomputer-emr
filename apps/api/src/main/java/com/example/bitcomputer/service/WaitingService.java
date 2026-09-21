package com.example.bitcomputer.service;

import com.example.bitcomputer.jwt.TokenInfo;
import com.example.bitcomputer.model.WaitingDTO;

import java.util.List;

public interface WaitingService {
    TokenInfo registerWaiting(WaitingDTO waitingDTO);
    List<WaitingDTO> getWaitingList();
    // states 가 null 이거나 비어 있으면 getWaitingList() 와 동일하게(무필터) 동작한다.
    // 기본값은 그대로 전체 반환 - completed 를 무조건 빼지 않는다(완료 탭·완료 환자 조회가 이 목록에 의존한다).
    List<WaitingDTO> getWaitingList(List<String> states);
    TokenInfo updateWaitingState(int patientId);
    TokenInfo updateWaitingStateToHold(int patientId);
    TokenInfo updateWaitingStateByWaitingId(int waitingId);
    TokenInfo updateWaitingStateToHoldByWaitingId(int waitingId);
    void deleteWaitingByWaitingId(int waitingId);
}
