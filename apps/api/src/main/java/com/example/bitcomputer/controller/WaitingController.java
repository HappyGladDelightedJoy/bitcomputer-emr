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
    //
    // state 생략과 "state 는 있지만 파싱 결과가 빈 값"(예: state=",", state=", ,")은
    // 서로 다른 요청이다. 전자는 무필터를 요청한 것이고, 후자는 필터를 요청했으나 값이
    // 잘못된 것이다. 후자를 무필터로 처리하면 호출자가 좁힌 결과를 기대했는데 completed
    // 를 포함한 전체가 돌아오는 fail-open 이 된다. 그래서 후자는 400 으로 거부한다.
    @GetMapping("/get_list")
    public ResponseEntity<List<WaitingDTO>> getWaitingList(
            @RequestParam(value = "state", required = false) String state) {
        try {
            if (state == null || state.isBlank()) {
                return ResponseEntity.ok(waitingService.getWaitingList());
            }

            List<String> states = parseStates(state);
            if (states.isEmpty()) {
                // state 파라미터는 주어졌지만 의미 있는 값이 하나도 남지 않았다.
                // 무필터로 폴백하지 않고 잘못된 요청으로 거부한다.
                return ResponseEntity.badRequest().body(null);
            }

            // 빈 목록도 정상 응답으로 처리
            return ResponseEntity.ok(waitingService.getWaitingList(states));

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
