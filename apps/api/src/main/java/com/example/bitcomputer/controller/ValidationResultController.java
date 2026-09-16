package com.example.bitcomputer.controller;

import com.example.bitcomputer.Repository.HistoryRepository;
import com.example.bitcomputer.Repository.ValidationResultRepository;
import com.example.bitcomputer.entity.History;
import com.example.bitcomputer.entity.ValidationResult;
import com.example.bitcomputer.model.ValidationResultDTO;
import com.example.bitcomputer.observability.AuditEvents;
import com.example.bitcomputer.observability.BusinessSpan;
import jakarta.persistence.EntityNotFoundException;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

@RestController
@RequestMapping("/api/histories")
public class ValidationResultController {

    private final HistoryRepository historyRepository;
    private final ValidationResultRepository validationResultRepository;

    public ValidationResultController(
            HistoryRepository historyRepository,
            ValidationResultRepository validationResultRepository) {
        this.historyRepository = historyRepository;
        this.validationResultRepository = validationResultRepository;
    }

    @GetMapping("/{historyId}/validation_results")
    public ResponseEntity<List<ValidationResultDTO>> getValidationResults(
            @PathVariable int historyId,
            @RequestParam("employeeId") int employeeId) {
        BusinessSpan.operation("validation_result.view");
        History history = historyRepository.findById(historyId)
                .orElseThrow(() -> {
                    AuditEvents.linkDenied("VALIDATION_RESULTS_VIEW", "HISTORY_NOT_FOUND");
                    BusinessSpan.failure("HISTORY_NOT_FOUND");
                    return new EntityNotFoundException("History not found with id " + historyId);
                });
        if (history.getEmployeeId() != employeeId) {
            AuditEvents.linkDenied("VALIDATION_RESULTS_VIEW", "EMPLOYEE_NOT_HISTORY_OWNER");
            BusinessSpan.failure("EMPLOYEE_NOT_HISTORY_OWNER");
            throw new org.springframework.security.access.AccessDeniedException("Forbidden");
        }

        List<ValidationResultDTO> results = validationResultRepository
                .findByHistoryIdOrderByCreatedAtDesc(historyId)
                .stream()
                .map(this::toDto)
                .toList();
        BusinessSpan.success();
        return ResponseEntity.ok(results);
    }

    private ValidationResultDTO toDto(ValidationResult result) {
        return ValidationResultDTO.builder()
                .id(result.getId())
                .eventId(result.getEventId())
                .historyId(result.getHistoryId())
                .overallStatus(result.getOverallStatus())
                .summary(result.getSummary())
                .resultJson(result.getResultJson())
                .shouldNotifyDoctor(result.isShouldNotifyDoctor())
                .shouldBlockAutoPrescription(result.isShouldBlockAutoPrescription())
                .createdAt(result.getCreatedAt())
                .build();
    }
}
