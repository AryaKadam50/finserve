package com.finserve.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.finserve.dto.UnderwritingResultDTO;
import com.finserve.exception.BadRequestException;
import com.finserve.exception.ResourceNotFoundException;
import com.finserve.model.*;
import com.finserve.repository.AuditEventRepository;
import com.finserve.repository.LoanRepository;
import com.finserve.repository.UnderwritingResultRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.*;

/**
 * Orchestrates the AI underwriting pipeline with Top-3 RAG policy retrieval
 * and a deterministic rule-based fallback when OpenAI is unavailable or unconfigured.
 *
 * CRITICAL INVARIANT:
 * - This service NEVER sets LoanApplication.status to APPROVED or REJECTED.
 * - The AI recommendation is advisory only; human admins make final decisions.
 */
@Service
public class UnderwritingAgentService {

    private static final Logger log = LoggerFactory.getLogger(UnderwritingAgentService.class);
    static final String FALLBACK_MODEL_NAME = "finserve-deterministic-fallback-v1";

    private static final String SYSTEM_PROMPT = """
            You are FinServe's AI underwriting assistant. Your job is to analyze loan applications \
            and return a structured risk assessment recommendation.

            You will receive:
            - Loan application financial metrics
            - Applicant financial profile
            - Loan history summary
            - Debt-to-income ratio calculation
            - Document verification results
            - Eligibility rules and retrieved lending policy context

            IMPORTANT RULES:
            - You are an ASSISTANT, not the decision maker. A human admin makes the final decision.
            - Base your recommendation ONLY on the data provided. Do not fabricate information.
            - Do NOT recommend approval for applications with DTI above the policy maximum (45%).
            - Flag applications with document mismatches for human review.
            - Be conservative: when uncertain, recommend REVIEW rather than APPROVE or REJECT.

            You MUST respond with ONLY a valid JSON object in this exact format:
            {
              "applicationId": <number>,
              "recommendation": "APPROVE" | "REVIEW" | "REJECT",
              "riskLevel": "LOW" | "MEDIUM" | "HIGH",
              "confidence": <0.0 to 1.0>,
              "reasons": ["reason1", "reason2", ...],
              "verificationIssues": ["issue1", ...],
              "policyReferences": [
                { "document": "Doc Name", "section": "Section Name", "relevance": 0.95 }
              ],
              "requiresHumanReview": true | false
            }
            """;

    private final AgentToolsService agentTools;
    private final OpenAiClientService openAiClient;
    private final UnderwritingResultRepository underwritingResultRepository;
    private final SimpleVectorStoreService vectorStore;
    private final OpenAiEmbeddingClientService embeddingClient;
    private final AuditEventRepository auditEventRepository;
    private final LoanRepository loanRepository;
    private final ObjectMapper mapper = new ObjectMapper()
            .registerModule(new JavaTimeModule())
            .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);

    @Value("${ai.openai.model:gpt-4o-mini}")
    private String model;

    @Value("${ai.underwriting.confidence.threshold:0.70}")
    private double confidenceThreshold;

    public UnderwritingAgentService(AgentToolsService agentTools,
                                    OpenAiClientService openAiClient,
                                    UnderwritingResultRepository underwritingResultRepository,
                                    SimpleVectorStoreService vectorStore,
                                    OpenAiEmbeddingClientService embeddingClient,
                                    AuditEventRepository auditEventRepository,
                                    LoanRepository loanRepository) {
        this.agentTools = agentTools;
        this.openAiClient = openAiClient;
        this.underwritingResultRepository = underwritingResultRepository;
        this.vectorStore = vectorStore;
        this.embeddingClient = embeddingClient;
        this.auditEventRepository = auditEventRepository;
        this.loanRepository = loanRepository;
    }

    /**
     * Runs the complete underwriting pipeline for a loan application.
     */
    @Transactional
    public UnderwritingResultDTO analyze(Long applicationId, String callerRole) {
        log.info("Starting underwriting analysis for applicationId={}", applicationId);

        Map<String, Object> loanData = agentTools.getLoanApplication(applicationId, callerRole);
        Map<String, Object> financialProfile = agentTools.getApplicantFinancialProfile(applicationId, callerRole);
        Map<String, Object> loanHistory = agentTools.getApplicantLoanHistory(applicationId, callerRole);
        Map<String, Object> dtiData = agentTools.calculateDebtToIncomeRatio(applicationId, callerRole);
        Map<String, Object> docVerification = agentTools.getDocumentVerificationResults(applicationId, callerRole);
        Map<String, Object> eligibility = agentTools.getEligibilityRules();

        // Top-3 RAG retrieval over policy chunks
        String query = String.format("Applicant DTI %s, Credit Score %s, Employment %s, Income %s",
                dtiData.get("debtToIncomeRatio"),
                financialProfile.get("creditScore"),
                financialProfile.get("employmentType"),
                financialProfile.get("monthlyIncome"));

        float[] queryVector = embeddingClient.getEmbedding(query);
        List<SimpleVectorStore.SearchResult> retrievedPolicies = vectorStore.search(queryVector, 3);

        StringBuilder policyContextBuilder = new StringBuilder();
        for (SimpleVectorStore.SearchResult res : retrievedPolicies) {
            policyContextBuilder.append(String.format("Document: %s | Section: %s | Relevance: %.2f\n%s\n\n",
                    res.getChunk().getDocumentName(), res.getChunk().getSectionName(), res.getScore(), res.getChunk().getContent()));
        }
        String retrievedPolicyContext = policyContextBuilder.toString();

        UnderwritingResult result;
        if (openAiClient.isConfigured()) {
            String userPrompt = buildPrompt(applicationId, loanData, financialProfile, loanHistory,
                    dtiData, docVerification, eligibility, retrievedPolicyContext);
            try {
                String rawResponse = openAiClient.chat(SYSTEM_PROMPT, userPrompt);
                result = parseAndValidate(rawResponse, applicationId);
                result.setAiModel(model);
            } catch (Exception e) {
                log.warn("OpenAI underwriting unavailable for applicationId={} ({}); falling back to deterministic engine",
                        applicationId, e.getMessage());
                result = runDeterministicFallback(applicationId, financialProfile, dtiData, docVerification, eligibility, retrievedPolicies);
            }
        } else {
            log.info("OPENAI_API_KEY not configured — running deterministic underwriting fallback for applicationId={}", applicationId);
            result = runDeterministicFallback(applicationId, financialProfile, dtiData, docVerification, eligibility, retrievedPolicies);
        }

        // Confidence threshold guardrail in Java
        if (result.getConfidence() < confidenceThreshold) {
            log.info("Confidence {} below threshold {} — forcing human review for applicationId={}",
                    result.getConfidence(), confidenceThreshold, applicationId);
            result.setRequiresHumanReview(true);
            if (result.getRecommendation() != UnderwritingRecommendation.REJECT) {
                result.setRecommendation(UnderwritingRecommendation.REVIEW);
            }
        }

        // Document verification guardrail
        boolean docsHaveIssues = Boolean.TRUE.equals(docVerification.get("anyFlagged"))
                || Boolean.TRUE.equals(docVerification.get("anyFailed"));
        if (docsHaveIssues && !Boolean.TRUE.equals(result.getRequiresHumanReview())) {
            log.info("Document issues detected — forcing human review for applicationId={}", applicationId);
            result.setRequiresHumanReview(true);
        }

        UnderwritingResult saved = underwritingResultRepository.save(result);

        LoanApplication loan = loanRepository.findById(applicationId)
                .orElseThrow(() -> new ResourceNotFoundException("LoanApplication", "id", applicationId));

        // Non-autonomous guardrail: never directly APPROVE or REJECT
        LoanStatus newStatus = Boolean.TRUE.equals(result.getRequiresHumanReview())
                ? LoanStatus.PENDING_HUMAN_REVIEW
                : LoanStatus.AI_RECOMMENDED;
        loan.setStatus(newStatus);
        loanRepository.save(loan);

        String desc = String.format("AI Analysis complete (%s). Recommendation: %s (Risk: %s, Confidence: %.0f%%). %s",
                result.getAiModel(),
                result.getRecommendation(),
                result.getRiskLevel(),
                result.getConfidence() * 100,
                Boolean.TRUE.equals(result.getRequiresHumanReview()) ? "Flagged for human review." : "Ready for admin decision.");

        auditEventRepository.save(new AuditEvent(
                applicationId,
                "AI_UNDERWRITING_COMPLETED",
                desc,
                null,
                "AI Agent"
        ));

        return UnderwritingResultDTO.fromEntity(saved);
    }

    /**
     * Deterministic rule-based underwriting fallback matching FinServe's policy rules.
     */
    public UnderwritingResult runDeterministicFallback(Long applicationId,
                                                       Map<String, Object> financialProfile,
                                                       Map<String, Object> dtiData,
                                                       Map<String, Object> docVerification,
                                                       Map<String, Object> eligibility,
                                                       List<SimpleVectorStore.SearchResult> retrievedPolicies) {
        List<String> reasons = new ArrayList<>();
        List<String> verificationIssues = new ArrayList<>();

        UnderwritingRecommendation recommendation = UnderwritingRecommendation.APPROVE;
        RiskLevel riskLevel = RiskLevel.LOW;
        double confidence = 0.90;
        boolean requiresHumanReview = false;

        double monthlyIncome = toDouble(financialProfile.get("monthlyIncome"), 0.0);
        double minIncome = toDouble(eligibility.get("minimumMonthlyIncome"), 50000.0);
        if (monthlyIncome < minIncome) {
            recommendation = UnderwritingRecommendation.REJECT;
            riskLevel = RiskLevel.HIGH;
            reasons.add(String.format("Monthly income (₹%.0f) falls below minimum policy threshold of ₹%.0f.", monthlyIncome, minIncome));
        }

        double dtiRatio = toDouble(dtiData.get("debtToIncomeRatio"), 0.0);
        double maxAllowedDti = toDouble(dtiData.get("maxAllowedDti"), 0.45);
        boolean dtiExceeds = Boolean.TRUE.equals(dtiData.get("dtiExceedsLimit"));
        if (dtiExceeds) {
            if (recommendation != UnderwritingRecommendation.REJECT) {
                recommendation = UnderwritingRecommendation.REVIEW;
                riskLevel = RiskLevel.HIGH;
            }
            reasons.add(String.format("Estimated DTI ratio of %.1f%% exceeds the maximum allowed limit of %.0f%%.",
                    dtiRatio * 100, maxAllowedDti * 100));
        } else {
            reasons.add(String.format("DTI ratio of %.1f%% is within the %.0f%% policy ceiling.", dtiRatio * 100, maxAllowedDti * 100));
        }

        Integer creditScore = financialProfile.get("creditScore") != null
                ? ((Number) financialProfile.get("creditScore")).intValue()
                : null;
        int minCreditScore = eligibility.get("minimumCreditScore") != null
                ? ((Number) eligibility.get("minimumCreditScore")).intValue()
                : 650;

        if (creditScore != null) {
            if (creditScore < minCreditScore) {
                if (recommendation == UnderwritingRecommendation.APPROVE) {
                    recommendation = UnderwritingRecommendation.REVIEW;
                }
                riskLevel = RiskLevel.HIGH;
                reasons.add(String.format("Credit score (%d) is below standard benchmark (%d).", creditScore, minCreditScore));
            } else {
                reasons.add(String.format("Applicant has an acceptable credit score of %d.", creditScore));
            }
        }

        int existingLoans = financialProfile.get("existingLoanCount") != null
                ? ((Number) financialProfile.get("existingLoanCount")).intValue()
                : 0;
        if (existingLoans >= 3) {
            requiresHumanReview = true;
            if (recommendation == UnderwritingRecommendation.APPROVE) {
                recommendation = UnderwritingRecommendation.REVIEW;
            }
            if (riskLevel == RiskLevel.LOW) {
                riskLevel = RiskLevel.MEDIUM;
            }
            reasons.add(String.format("Applicant holds %d existing loans, triggering manual review policy.", existingLoans));
        }

        boolean anyFlagged = Boolean.TRUE.equals(docVerification.get("anyFlagged"));
        boolean anyFailed = Boolean.TRUE.equals(docVerification.get("anyFailed"));
        int totalDocs = docVerification.get("totalDocuments") != null
                ? ((Number) docVerification.get("totalDocuments")).intValue()
                : 0;

        if (anyFlagged || anyFailed) {
            requiresHumanReview = true;
            if (recommendation == UnderwritingRecommendation.APPROVE) {
                recommendation = UnderwritingRecommendation.REVIEW;
            }
            if (riskLevel == RiskLevel.LOW) {
                riskLevel = RiskLevel.MEDIUM;
            }
            verificationIssues.add("Discrepancies or unverified fields detected in uploaded proof documents.");
        } else if (totalDocs == 0) {
            requiresHumanReview = true;
            if (recommendation == UnderwritingRecommendation.APPROVE) {
                recommendation = UnderwritingRecommendation.REVIEW;
            }
            verificationIssues.add("No income verification documents uploaded by applicant.");
        } else {
            reasons.add("All submitted verification documents verified successfully.");
        }

        if (recommendation == UnderwritingRecommendation.REVIEW) {
            requiresHumanReview = true;
        }

        List<Map<String, Object>> policyRefs = new ArrayList<>();
        if (retrievedPolicies != null && !retrievedPolicies.isEmpty()) {
            for (SimpleVectorStore.SearchResult sr : retrievedPolicies) {
                Map<String, Object> ref = new LinkedHashMap<>();
                ref.put("document", sr.getChunk().getDocumentName());
                ref.put("section", sr.getChunk().getSectionName());
                ref.put("relevance", Math.round(sr.getScore() * 100.0) / 100.0);
                policyRefs.add(ref);
            }
        } else {
            policyRefs.add(Map.of("document", "Debt-to-Income (DTI) Policy", "section", "2. Standard Thresholds"));
            policyRefs.add(Map.of("document", "Income Requirements", "section", "1. Minimum Income"));
        }

        UnderwritingResult result = new UnderwritingResult();
        result.setApplicationId(applicationId);
        result.setRecommendation(recommendation);
        result.setRiskLevel(riskLevel);
        result.setConfidence(confidence);
        result.setRequiresHumanReview(requiresHumanReview);
        result.setAiModel(FALLBACK_MODEL_NAME);

        try {
            result.setReasons(mapper.writeValueAsString(reasons));
            result.setVerificationIssues(mapper.writeValueAsString(verificationIssues));
            result.setPolicyReferences(mapper.writeValueAsString(policyRefs));
        } catch (Exception e) {
            throw new RuntimeException("Failed to serialize fallback underwriting result", e);
        }

        return result;
    }

    private double toDouble(Object value, double defaultValue) {
        if (value instanceof Number num) {
            return num.doubleValue();
        }
        return defaultValue;
    }

    private String buildPrompt(Long appId, Map<String, Object> loan, Map<String, Object> financial,
                               Map<String, Object> history, Map<String, Object> dti,
                               Map<String, Object> docs, Map<String, Object> eligibility,
                               String policyContext) {
        try {
            StringBuilder sb = new StringBuilder();
            sb.append("APPLICATION ID: ").append(appId).append("\n\n");
            sb.append("=== LOAN DETAILS ===\n").append(mapper.writeValueAsString(loan)).append("\n\n");
            sb.append("=== FINANCIAL PROFILE ===\n").append(mapper.writeValueAsString(financial)).append("\n\n");
            sb.append("=== LOAN HISTORY ===\n").append(mapper.writeValueAsString(history)).append("\n\n");
            sb.append("=== DEBT-TO-INCOME ANALYSIS ===\n").append(mapper.writeValueAsString(dti)).append("\n\n");
            sb.append("=== DOCUMENT VERIFICATION ===\n").append(mapper.writeValueAsString(docs)).append("\n\n");
            sb.append("=== ELIGIBILITY RULES ===\n").append(mapper.writeValueAsString(eligibility)).append("\n\n");
            sb.append("=== RETRIEVED POLICY CONTEXT ===\n").append(policyContext).append("\n\n");
            sb.append("Provide your underwriting recommendation as a JSON object.");
            return sb.toString();
        } catch (Exception e) {
            throw new RuntimeException("Failed to build underwriting prompt", e);
        }
    }

    private UnderwritingResult parseAndValidate(String rawResponse, Long applicationId) {
        try {
            JsonNode root = mapper.readTree(rawResponse);

            String recommendationStr = root.path("recommendation").asText();
            String riskLevelStr = root.path("riskLevel").asText();
            double confidence = root.path("confidence").asDouble(-1);

            if (recommendationStr.isBlank() || riskLevelStr.isBlank() || confidence < 0) {
                throw new IllegalArgumentException("AI response missing required fields: recommendation, riskLevel, or confidence");
            }

            UnderwritingRecommendation recommendation = UnderwritingRecommendation.valueOf(recommendationStr);
            RiskLevel riskLevel = RiskLevel.valueOf(riskLevelStr);
            confidence = Math.max(0.0, Math.min(1.0, confidence));

            String reasonsJson = mapper.writeValueAsString(root.path("reasons"));
            String issuesJson = mapper.writeValueAsString(root.path("verificationIssues"));
            String policyRefJson = mapper.writeValueAsString(root.path("policyReferences"));
            boolean humanReview = root.path("requiresHumanReview").asBoolean(false);

            UnderwritingResult result = new UnderwritingResult();
            result.setApplicationId(applicationId);
            result.setRecommendation(recommendation);
            result.setRiskLevel(riskLevel);
            result.setConfidence(confidence);
            result.setReasons(reasonsJson);
            result.setVerificationIssues(issuesJson);
            result.setPolicyReferences(policyRefJson);
            result.setRequiresHumanReview(humanReview);

            return result;

        } catch (IllegalArgumentException e) {
            log.error("AI response validation failed: {}", e.getMessage());
            throw new BadRequestException("AI returned invalid structured response: " + e.getMessage());
        } catch (Exception e) {
            log.error("Failed to parse AI response: {}", e.getMessage());
            throw new RuntimeException("Malformed AI response — could not parse JSON: " + e.getMessage(), e);
        }
    }
}
