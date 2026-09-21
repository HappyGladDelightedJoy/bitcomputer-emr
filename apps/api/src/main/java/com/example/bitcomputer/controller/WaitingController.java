package com.example.bitcomputer.controller;
import org.springframework.web.bind.annotation.*;

import com.example.bitcomputer.jwt.TokenInfo;
import com.example.bitcomputer.model.WaitingDTO;
import com.example.bitcomputer.service.WaitingService;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;

import java.util.Arrays;
import java.util.List;
import java.util.stream.Collectors;

@RestController
@RequestMapping("/api/waiting")
public class WaitingController {

    private final WaitingService waitingService;

    public WaitingController(WaitingService waitingService) {
        this.waitingService = waitingService;
    }

    @PostMapping("/register")
    public ResponseEntity<TokenInfo> registerWaiting(@RequestBody WaitingDTO waitingDTO) {
        try {
            // 필수 필드 검증
            if (waitingDTO.getPatientId() <= 0) {
                return ResponseEntity.status(HttpStatus.BAD_REQUEST).body(null);
            }

            // 접수 등록
            TokenInfo tokenInfo = waitingService.registerWaiting(waitingDTO);

            if (tokenInfo != null) {
                return ResponseEntity.ok(tokenInfo);
            } else {
                return ResponseEntity.status(HttpStatus.UNAUTHORIZED).body(null);
            }

        } catch (IllegalArgumentException e) {
            return ResponseEntity.status(HttpStatus.BAD_REQUEST).body(null);
        } catch (Exception e) {
            return  ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR).body(null);
        }
    }

    // state 파라미터는 선택이다. 생략하면 지금까지와 같이 completed 를 포함한 전체를
    // 반환한다(하위 호환) - 완료 탭·완료 환자 조회가 이 기본 동작에 의존한다.
    // 콤마로 여러 state 를 함께 넘길 수 있다(예: state=waiting,hold).
    @GetMapping("/get_list")
    public ResponseEntity<List<WaitingDTO>> getWaitingList(
            @RequestParam(value = "state", required = false) String state) {
        try {
            List<WaitingDTO> waitingList = (state == null || state.isBlank())
                    ? waitingService.getWaitingList()
                    : waitingService.getWaitingList(parseStates(state));

            // 빈 목록도 정상 응답으로 처리
            return ResponseEntity.ok(waitingList);

        } catch (Exception e) {
            return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR).body(null);
        }
    }

    private List<String> parseStates(String state) {
        return Arrays.stream(state.split(","))
                .map(String::trim)
                .filter(s -> !s.isEmpty())
                .collect(Collectors.toList());
    }

    @PutMapping("{patientid}/complete")
    public ResponseEntity<TokenInfo> updateWaitingState(@PathVariable("patientid") int patientid) {
        try {
            // 필수 필드 검증
            if (patientid <= 0) {
                return ResponseEntity.status(HttpStatus.BAD_REQUEST).body(null);
            }

            // 대기 상태 변경
            TokenInfo tokenInfo = waitingService.updateWaitingState(patientid);

            if (tokenInfo != null) {
                return ResponseEntity.ok(tokenInfo);
            } else {
                return ResponseEntity.status(HttpStatus.UNAUTHORIZED).body(null);
            }

        } catch (IllegalArgumentException e) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).body(null);
        } catch (Exception e) {
            return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR).body(null);
        }
    }

    @PutMapping("entry/{waitingId}/complete")
    public ResponseEntity<TokenInfo> updateWaitingEntryState(@PathVariable("waitingId") int waitingId) {
        try {
            if (waitingId <= 0) {
                return ResponseEntity.status(HttpStatus.BAD_REQUEST).body(null);
            }
            TokenInfo tokenInfo = waitingService.updateWaitingStateByWaitingId(waitingId);
            return ResponseEntity.ok(tokenInfo);
        } catch (IllegalArgumentException e) {
            return ResponseEntity.status(HttpStatus.BAD_REQUEST).body(null);
        } catch (Exception e) {
            return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR).body(null);
        }
    }

    @PutMapping("{patientid}/hold")
    public ResponseEntity<TokenInfo> updateWaitingStateToHold(@PathVariable("patientid") int patientid) {
        try {
            // 필수 필드 검증
            if (patientid <= 0) {
                return ResponseEntity.status(HttpStatus.BAD_REQUEST).body(null);
            }

            // 대기 상태를 보류로 변경
            TokenInfo tokenInfo = waitingService.updateWaitingStateToHold(patientid);

            if (tokenInfo != null) {
                return ResponseEntity.ok(tokenInfo);
            } else {
                return ResponseEntity.status(HttpStatus.UNAUTHORIZED).body(null);
            }

        } catch (IllegalArgumentException e) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).body(null);
        } catch (Exception e) {
            return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR).body(null);
        }
    }

    @PutMapping("entry/{waitingId}/hold")
    public ResponseEntity<TokenInfo> updateWaitingEntryStateToHold(@PathVariable("waitingId") int waitingId) {
        try {
            if (waitingId <= 0) {
                return ResponseEntity.status(HttpStatus.BAD_REQUEST).body(null);
            }
            TokenInfo tokenInfo = waitingService.updateWaitingStateToHoldByWaitingId(waitingId);
            return ResponseEntity.ok(tokenInfo);
        } catch (IllegalArgumentException e) {
            return ResponseEntity.status(HttpStatus.BAD_REQUEST).body(null);
        } catch (Exception e) {
            return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR).body(null);
        }
    }

    @DeleteMapping("entry/{waitingId}")
    public ResponseEntity<Void> deleteWaitingEntry(@PathVariable("waitingId") int waitingId) {
        try {
            if (waitingId <= 0) {
                return ResponseEntity.badRequest().build();
            }
            waitingService.deleteWaitingByWaitingId(waitingId);
            return ResponseEntity.noContent().build();
        } catch (IllegalArgumentException e) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND).build();
        } catch (Exception e) {
            return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR).build();
        }
    }
}
