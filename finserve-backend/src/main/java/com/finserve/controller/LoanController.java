package com.finserve.controller;

import com.finserve.dto.AdminDecisionRequest;
import com.finserve.dto.EligibilityRequest;
import com.finserve.dto.EligibilityResponse;
import com.finserve.dto.LoanApplicationRequest;
import com.finserve.dto.LoanApplicationResponseDTO;
import com.finserve.exception.ForbiddenException;
import com.finserve.model.AuditEvent;
import com.finserve.security.FinServeUserPrincipal;
import com.finserve.service.LoanService;
import jakarta.validation.Valid;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

import java.util.List;

@RestController
@RequestMapping("/api/loans")
public class LoanController {

    private final LoanService loanService;

    public LoanController(LoanService loanService) {
        this.loanService = loanService;
    }

    @PostMapping
    public ResponseEntity<LoanApplicationResponseDTO> applyForLoan(
            @Valid @RequestBody LoanApplicationRequest request,
            @AuthenticationPrincipal FinServeUserPrincipal principal) {
        if (request.getUserId() == null) {
            request.setUserId(principal.getId());
        } else if (!principal.isAdmin() && !principal.getId().equals(request.getUserId())) {
            throw new ForbiddenException("Access denied: You can only submit loan applications for yourself.");
        }
        return new ResponseEntity<>(loanService.applyForLoan(request), HttpStatus.CREATED);
    }

    @GetMapping
    @PreAuthorize("hasRole('ADMIN')")
    public ResponseEntity<List<LoanApplicationResponseDTO>> getAllLoans() {
        return ResponseEntity.ok(loanService.getAllLoans());
    }

    @GetMapping("/{id}")
    public ResponseEntity<LoanApplicationResponseDTO> getLoanById(
            @PathVariable Long id,
            @AuthenticationPrincipal FinServeUserPrincipal principal) {
        return ResponseEntity.ok(loanService.getLoanById(id, principal.getId(), principal.isAdmin()));
    }

    @PutMapping("/{id}/status")
    @PreAuthorize("hasRole('ADMIN')")
    public ResponseEntity<LoanApplicationResponseDTO> updateLoanStatus(
            @PathVariable Long id,
            @Valid @RequestBody AdminDecisionRequest request,
            @AuthenticationPrincipal FinServeUserPrincipal principal) {
        String adminName = principal.getName() != null ? principal.getName() : "Admin User (ID: " + principal.getId() + ")";
        return ResponseEntity.ok(loanService.updateLoanStatus(id, request, principal.getId(), adminName));
    }

    @GetMapping("/{id}/audit-events")
    @PreAuthorize("hasRole('ADMIN')")
    public ResponseEntity<List<AuditEvent>> getAuditEvents(@PathVariable Long id) {
        return ResponseEntity.ok(loanService.getAuditEvents(id));
    }

    @DeleteMapping("/{id}")
    @PreAuthorize("hasRole('ADMIN')")
    public ResponseEntity<Void> deleteLoan(@PathVariable Long id) {
        loanService.deleteLoan(id);
        return ResponseEntity.noContent().build();
    }

    @PostMapping("/check-eligibility")
    public ResponseEntity<EligibilityResponse> checkEligibility(@Valid @RequestBody EligibilityRequest request) {
        return ResponseEntity.ok(loanService.checkEligibility(request));
    }
}