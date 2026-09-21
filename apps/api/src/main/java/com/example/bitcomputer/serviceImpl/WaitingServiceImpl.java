package com.example.bitcomputer.serviceImpl;

import com.example.bitcomputer.Repository.DeptRepository;
import com.example.bitcomputer.Repository.WaitingRepository;
import com.example.bitcomputer.entity.Role;
import com.example.bitcomputer.entity.Waiting;
import com.example.bitcomputer.jwt.JwtTokenProvider;
import com.example.bitcomputer.jwt.TokenInfo;
import com.example.bitcomputer.model.WaitingDTO;
import com.example.bitcomputer.observability.BusinessSpan;
import com.example.bitcomputer.observability.DomainRuleMetrics;
import com.example.bitcomputer.service.WaitingService;
import jakarta.transaction.Transactional;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.time.LocalDate;
import java.time.LocalTime;
import java.util.List;
import java.util.Optional;
import java.util.stream.Collectors;

@Service
public class WaitingServiceImpl implements WaitingService {
    private final WaitingRepository waitingRepository;
    private final DeptRepository deptRepository;
    private final JwtTokenProvider jwtTokenProvider;

    public WaitingServiceImpl(WaitingRepository waitingRepository,
                              DeptRepository deptRepository,
                              JwtTokenProvider jwtTokenProvider) {
        this.waitingRepository = waitingRepository;
        this.deptRepository = deptRepository;
        this.jwtTokenProvider = jwtTokenProvider;
    }

    @Override
    @Transactional
    public TokenInfo registerWaiting(WaitingDTO waitingDTO) {
        BusinessSpan.operation("reception.register");
        Waiting waiting = new Waiting();
        waiting.setPatientId(waitingDTO.getPatientId());
        waiting.setDeptId(resolveDeptId(waitingDTO.getDeptId()));
        waiting.setSymptom(waitingDTO.getSymptom());
        waiting.setDepartment(waitingDTO.getDepartment());
        waiting.setDoctor(waitingDTO.getDoctor());
        waiting.setVisitTime(waitingDTO.getVisitTime());
        waiting.setVisitType(waitingDTO.getVisitType());
        waiting.setVisitReason(waitingDTO.getVisitReason());
        waiting.setVisitRoute(waitingDTO.getVisitRoute());
        waiting.setTreatmentType(waitingDTO.getTreatmentType());
        waiting.setMemo(waitingDTO.getMemo());
        waiting.setEntryDate(resolveEntryDate(waitingDTO));
        waiting.setState(waitingDTO.getState() != null ? waitingDTO.getState() : "waiting");

        // 저장
        Waiting savedWaiting = waitingRepository.save(waiting);
        BusinessSpan.success();

        // JWT 토큰 생성
        String patientIdStr = String.valueOf(savedWaiting.getPatientId());
        String accessToken = jwtTokenProvider.generateAccessToken(patientIdStr, Role.DEFAULT);
        String refreshToken = jwtTokenProvider.generateRefreshToken(patientIdStr);

        return new TokenInfo("Bearer", accessToken, refreshToken);
    }

    @Override
    public List<WaitingDTO> getWaitingList() {
        BusinessSpan.operation("reception.list");
        List<Waiting> waitingList = waitingRepository.findAll();
        // 필터가 없으므로 itemCount 는 테이블 전체 행 수와 같다(completed 포함).
        BusinessSpan.itemCount(waitingList.size());
        BusinessSpan.success();

        return waitingList.stream()
                .map(this::convertToDTO)
                .collect(Collectors.toList());
    }

    @Override
    public List<WaitingDTO> getWaitingList(List<String> states) {
        // completed 를 무조건 빼지 않는다 - 완료 탭·완료 환자 조회가 이 목록에 의존한다.
        // 값이 없으면 지금까지와 같은 findAll() 경로를 그대로 탄다(하위 호환).
        if (states == null || states.isEmpty()) {
            return getWaitingList();
        }

        BusinessSpan.operation("reception.list");
        List<Waiting> waitingList = waitingRepository.findByStateIn(states);
        // state 필터가 있으므로 itemCount 는 findAll() 전체가 아니라 필터를 통과한 건수다.
        BusinessSpan.itemCount(waitingList.size());
        BusinessSpan.success();

        return waitingList.stream()
                .map(this::convertToDTO)
                .collect(Collectors.toList());
    }

    @Override
    @Transactional
    public TokenInfo updateWaitingState(int patientId) {
        BusinessSpan.operation("reception.complete");
        // 상태에 관계없이 최신 대기 정보를 찾음 (completed가 아닌 경우)
        Optional<Waiting> optionalWaiting = waitingRepository.findFirstByPatientIdOrderByIdDesc(patientId);

        if (optionalWaiting.isEmpty()) {
            BusinessSpan.failure("WAITING_NOT_FOUND");
            throw new IllegalArgumentException("해당 환자의 대기 정보를 찾을 수 없습니다.");
        }

        Waiting waiting = optionalWaiting.get();

        // 이미 완료된 경우는 변경하지 않음
        if ("completed".equals(waiting.getState())) {
            BusinessSpan.failure("WAITING_ALREADY_COMPLETED");
            DomainRuleMetrics.rejected("waiting", "already_completed");
            throw new IllegalArgumentException("이미 완료된 진료입니다.");
        }

        waiting.setState("completed");

        Waiting updatedWaiting = waitingRepository.save(waiting);
        BusinessSpan.success();

        // JWT 토큰 생성
        String patientIdStr = String.valueOf(updatedWaiting.getPatientId());
        String accessToken = jwtTokenProvider.generateAccessToken(patientIdStr, Role.DEFAULT);
        String refreshToken = jwtTokenProvider.generateRefreshToken(patientIdStr);

        return new TokenInfo("Bearer", accessToken, refreshToken);

    }

    @Override
    @Transactional
    public TokenInfo updateWaitingStateToHold(int patientId) {
        BusinessSpan.operation("reception.hold");
        // 상태에 관계없이 최신 대기 정보를 찾음 (completed가 아닌 경우)
        Optional<Waiting> optionalWaiting = waitingRepository.findFirstByPatientIdOrderByIdDesc(patientId);

        if (optionalWaiting.isEmpty()) {
            BusinessSpan.failure("WAITING_NOT_FOUND");
            throw new IllegalArgumentException("해당 환자의 대기 정보를 찾을 수 없습니다.");
        }

        Waiting waiting = optionalWaiting.get();

        // 이미 완료된 경우는 변경하지 않음
        if ("completed".equals(waiting.getState())) {
            BusinessSpan.failure("WAITING_ALREADY_COMPLETED");
            DomainRuleMetrics.rejected("waiting", "already_completed");
            throw new IllegalArgumentException("이미 완료된 진료는 보류로 변경할 수 없습니다.");
        }

        waiting.setState("hold");

        Waiting updatedWaiting = waitingRepository.save(waiting);
        BusinessSpan.success();

        // JWT 토큰 생성
        String patientIdStr = String.valueOf(updatedWaiting.getPatientId());
        String accessToken = jwtTokenProvider.generateAccessToken(patientIdStr, Role.DEFAULT);
        String refreshToken = jwtTokenProvider.generateRefreshToken(patientIdStr);

        return new TokenInfo("Bearer", accessToken, refreshToken);
    }

    @Override
    @Transactional
    public TokenInfo updateWaitingStateByWaitingId(int waitingId) {
        BusinessSpan.operation("reception.complete");
        Waiting waiting = waitingRepository.findById(waitingId)
                .orElseThrow(() -> {
                    BusinessSpan.failure("WAITING_NOT_FOUND");
                    return new IllegalArgumentException("해당 대기 정보를 찾을 수 없습니다.");
                });

        if ("completed".equals(waiting.getState())) {
            BusinessSpan.failure("WAITING_ALREADY_COMPLETED");
            DomainRuleMetrics.rejected("waiting", "already_completed");
            throw new IllegalArgumentException("이미 완료된 진료입니다.");
        }

        waiting.setState("completed");
        Waiting updatedWaiting = waitingRepository.save(waiting);
        BusinessSpan.success();

        String patientIdStr = String.valueOf(updatedWaiting.getPatientId());
        String accessToken = jwtTokenProvider.generateAccessToken(patientIdStr, Role.DEFAULT);
        String refreshToken = jwtTokenProvider.generateRefreshToken(patientIdStr);
        return new TokenInfo("Bearer", accessToken, refreshToken);
    }

    @Override
    @Transactional
    public TokenInfo updateWaitingStateToHoldByWaitingId(int waitingId) {
        BusinessSpan.operation("reception.hold");
        Waiting waiting = waitingRepository.findById(waitingId)
                .orElseThrow(() -> {
                    BusinessSpan.failure("WAITING_NOT_FOUND");
                    return new IllegalArgumentException("해당 대기 정보를 찾을 수 없습니다.");
                });

        if ("completed".equals(waiting.getState())) {
            BusinessSpan.failure("WAITING_ALREADY_COMPLETED");
            DomainRuleMetrics.rejected("waiting", "already_completed");
            throw new IllegalArgumentException("이미 완료된 진료는 보류로 변경할 수 없습니다.");
        }

        waiting.setState("hold");
        Waiting updatedWaiting = waitingRepository.save(waiting);
        BusinessSpan.success();

        String patientIdStr = String.valueOf(updatedWaiting.getPatientId());
        String accessToken = jwtTokenProvider.generateAccessToken(patientIdStr, Role.DEFAULT);
        String refreshToken = jwtTokenProvider.generateRefreshToken(patientIdStr);
        return new TokenInfo("Bearer", accessToken, refreshToken);
    }

    @Override
    @Transactional
    public void deleteWaitingByWaitingId(int waitingId) {
        BusinessSpan.operation("reception.cancel");
        Waiting waiting = waitingRepository.findById(waitingId)
                .orElseThrow(() -> {
                    BusinessSpan.failure("WAITING_NOT_FOUND");
                    return new IllegalArgumentException("해당 대기 정보를 찾을 수 없습니다.");
                });
        waitingRepository.delete(waiting);
        BusinessSpan.success();
    }

    private WaitingDTO convertToDTO(Waiting waiting) {
        WaitingDTO dto = new WaitingDTO();
        dto.setId(waiting.getId());
        dto.setPatientId(waiting.getPatientId());
        dto.setDeptId(waiting.getDeptId());
        dto.setSymptom(waiting.getSymptom());
        dto.setDepartment(waiting.getDepartment());
        dto.setDoctor(waiting.getDoctor());
        dto.setVisitTime(waiting.getVisitTime());
        dto.setVisitType(waiting.getVisitType());
        dto.setVisitReason(waiting.getVisitReason());
        dto.setVisitRoute(waiting.getVisitRoute());
        dto.setTreatmentType(waiting.getTreatmentType());
        dto.setMemo(waiting.getMemo());
        dto.setEntryDate(waiting.getEntryDate());
        dto.setState(waiting.getState());
        return dto;
    }

    private LocalDateTime resolveEntryDate(WaitingDTO waitingDTO) {
        LocalDate date = waitingDTO.getEntryDate() != null
                ? waitingDTO.getEntryDate().toLocalDate()
                : LocalDate.now();
        LocalTime time = LocalTime.now();
        if (waitingDTO.getVisitTime() != null && !waitingDTO.getVisitTime().isBlank()) {
            try {
                time = LocalTime.parse(waitingDTO.getVisitTime());
            } catch (Exception ignored) {
                // 잘못된 접수시간은 현재 시간으로 저장한다.
            }
        }
        return LocalDateTime.of(date, time);
    }

    private int resolveDeptId(int requestedDeptId) {
        int deptId = requestedDeptId > 0 ? requestedDeptId : 1;
        if (deptRepository.existsById(deptId)) {
            return deptId;
        }
        return deptRepository.existsById(1) ? 1 : deptId;
    }


}
