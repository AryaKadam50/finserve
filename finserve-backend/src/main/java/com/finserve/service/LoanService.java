package com.finserve.service;

import com.finserve.dto.AdminDecisionRequest;
import com.finserve.dto.EligibilityRequest;
import com.finserve.dto.EligibilityResponse;
import com.finserve.dto.LoanApplicationRequest;
import com.finserve.dto.LoanApplicationResponseDTO;
import com.finserve.exception.BadRequestException;
import com.finserve.exception.ForbiddenException;
import com.finserve.exception.ResourceNotFoundException;
import com.finserve.model.AuditEvent;
import com.finserve.model.LoanApplication;
import com.finserve.model.LoanStatus;
import com.finserve.model.UnderwritingResult;
import com.finserve.model.User;
import com.finserve.repository.AuditEventRepository;
import com.finserve.repository.LoanRepository;
import com.finserve.repository.UnderwritingResultRepository;
import com.finserve.repository.UserRepository;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.util.List;
import java.util.stream.Collectors;

@Service
public class LoanService {

    private final LoanRepository loanRepository;
    private final UserRepository userRepository;
    private final AuditEventRepository auditEventRepository;
    private final UnderwritingResultRepository underwritingResultRepository;

    @Value("${policy.min.income:50000}")
    private BigDecimal minIncomeThreshold;

    public LoanService(LoanRepository loanRepository, UserRepository userRepository,
                       AuditEventRepository auditEventRepository,
                       UnderwritingResultRepository underwritingResultRepository) {
        this.loanRepository = loanRepository;
        this.userRepository = userRepository;
        this.auditEventRepository = auditEventRepository;
        this.underwritingResultRepository = underwritingResultRepository;
    }

    /**
     * Applies for a new loan and records an immutable audit event.
     */
    @Transactional
    public LoanApplicationResponseDTO applyForLoan(LoanApplicationRequest request) {
        User user = userRepository.findById(request.getUserId())
                .orElseThrow(() -> new ResourceNotFoundException("User", "id", request.getUserId()));

        LoanApplication loan = new LoanApplication();
        loan.setUser(user);
        loan.setAmount(request.getAmount());
        loan.setTenure(request.getTenure());
        loan.setMonthlyIncome(request.getMonthlyIncome());
        loan.setMonthlyExpenses(request.getMonthlyExpenses());
        loan.setExistingMonthlyEmi(request.getExistingMonthlyEmi() != null ? request.getExistingMonthlyEmi() : BigDecimal.ZERO);
        loan.setExistingLoanCount(request.getExistingLoanCount() != null ? request.getExistingLoanCount() : 0);
        loan.setYearsOfEmployment(request.getYearsOfEmployment());
        loan.setCreditScore(request.getCreditScore());
        loan.setEmploymentType(request.getEmploymentType());
        loan.setPurpose(request.getPurpose());

        BigDecimal minIncome = minIncomeThreshold != null ? minIncomeThreshold : new BigDecimal("50000");
        if (request.getMonthlyIncome().compareTo(minIncome) >= 0) {
            loan.setStatus(LoanStatus.PENDING);
        } else {
            loan.setStatus(LoanStatus.UNDER_REVIEW);
        }

        LoanApplication saved = loanRepository.save(loan);

        auditEventRepository.save(new AuditEvent(
                saved.getId(),
                "LOAN_SUBMITTED",
                "Customer submitted loan application for ₹" + saved.getAmount() + ". Initial status: " + saved.getStatus(),
                user.getId(),
                user.getName()
        ));

        return LoanApplicationResponseDTO.fromEntity(saved);
    }

    /**
     * Retrieves all loans ordered by creation date (Admin underwriting queue).
     */
    public List<LoanApplicationResponseDTO> getAllLoans() {
        return loanRepository.findAllByOrderByCreatedAtDesc().stream()
                .map(LoanApplicationResponseDTO::fromEntity)
                .collect(Collectors.toList());
    }

    /**
     * Retrieves a loan by ID with borrower isolation check.
     */
    public LoanApplicationResponseDTO getLoanById(Long id, Long requesterId, boolean isAdmin) {
        LoanApplication loan = getLoanEntityById(id);
        if (!isAdmin && !loan.getUser().getId().equals(requesterId)) {
            throw new ForbiddenException("Access denied: You do not own this loan application.");
        }
        return LoanApplicationResponseDTO.fromEntity(loan);
    }

    /**
     * Retrieves a loan by ID (internal/admin use).
     */
    public LoanApplicationResponseDTO getLoanById(Long id) {
        return LoanApplicationResponseDTO.fromEntity(getLoanEntityById(id));
    }

    private LoanApplication getLoanEntityById(Long id) {
        return loanRepository.findById(id)
                .orElseThrow(() -> new ResourceNotFoundException("LoanApplication", "id", id));
    }

    /**
     * Retrieves loans for a specific user.
     */
    public List<LoanApplicationResponseDTO> getUserLoans(Long userId) {
        if (!userRepository.existsById(userId)) {
            throw new ResourceNotFoundException("User", "id", userId);
        }
        return loanRepository.findByUserId(userId).stream()
                .map(LoanApplicationResponseDTO::fromEntity)
                .collect(Collectors.toList());
    }

    /**
     * Updates the status of a loan via admin decision, enforcing AI override justification
     * and recording an immutable audit event.
     */
    @Transactional
    public LoanApplicationResponseDTO updateLoanStatus(Long id, AdminDecisionRequest request, Long adminId, String adminName) {
        LoanApplication loan = getLoanEntityById(id);

        List<UnderwritingResult> aiResults = underwritingResultRepository.findByApplicationIdOrderByCreatedAtDesc(id);
        boolean isOverride = false;
        if (!aiResults.isEmpty()) {
            UnderwritingResult latestAi = aiResults.get(0);
            if (latestAi.getRecommendation().name().equals("REJECT") && request.getStatus() == LoanStatus.APPROVED) {
                isOverride = true;
            } else if (latestAi.getRecommendation().name().equals("APPROVE") && request.getStatus() == LoanStatus.REJECTED) {
                isOverride = true;
            }

            if (isOverride && (request.getOverrideReason() == null || request.getOverrideReason().trim().isEmpty())) {
                throw new BadRequestException("An override reason is required when making a decision contrary to the AI recommendation.");
            }
        }

        loan.setStatus(request.getStatus());
        LoanApplication savedLoan = loanRepository.save(loan);

        boolean hasReason = request.getOverrideReason() != null && !request.getOverrideReason().trim().isEmpty();
        String actionType = (isOverride || hasReason)
                ? "ADMIN_OVERRIDE_" + request.getStatus().name()
                : "ADMIN_DECISION_" + request.getStatus().name();
        String desc = "Admin changed status to " + request.getStatus().name();
        if (hasReason) {
            desc += ". Override Reason: " + request.getOverrideReason().trim();
        }

        auditEventRepository.save(new AuditEvent(id, actionType, desc, adminId, adminName));

        return LoanApplicationResponseDTO.fromEntity(savedLoan);
    }

    public List<AuditEvent> getAuditEvents(Long applicationId) {
        getLoanEntityById(applicationId);
        return auditEventRepository.findByApplicationIdOrderByCreatedAtAsc(applicationId);
    }

    public void deleteLoan(Long id) {
        LoanApplication loan = getLoanEntityById(id);
        loanRepository.delete(loan);
    }

    public EligibilityResponse checkEligibility(EligibilityRequest request) {
        BigDecimal minIncome = minIncomeThreshold != null ? minIncomeThreshold : new BigDecimal("50000");
        if (request.getMonthlyIncome().compareTo(minIncome) >= 0) {
            return new EligibilityResponse(true, "Congratulations! You are eligible for the loan.");
        } else {
            return new EligibilityResponse(false, "Your application needs further review based on income criteria.");
        }
    }
}