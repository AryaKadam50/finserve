package com.finserve.service;

import com.finserve.dto.UnderwritingResultDTO;
import com.finserve.model.*;
import com.finserve.repository.AuditEventRepository;
import com.finserve.repository.LoanRepository;
import com.finserve.repository.UnderwritingResultRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
public class UnderwritingAgentServiceTest {

    @Mock private AgentToolsService agentTools;
    @Mock private OpenAiClientService openAiClient;
    @Mock private UnderwritingResultRepository underwritingResultRepository;
    @Mock private SimpleVectorStoreService vectorStore;
    @Mock private OpenAiEmbeddingClientService embeddingClient;
    @Mock private AuditEventRepository auditEventRepository;
    @Mock private LoanRepository loanRepository;

    @InjectMocks
    private UnderwritingAgentService underwritingAgentService;

    @BeforeEach
    void setUp() {
        ReflectionTestUtils.setField(underwritingAgentService, "confidenceThreshold", 0.70);
        ReflectionTestUtils.setField(underwritingAgentService, "model", "gpt-4o-mini");

        lenient().when(agentTools.getLoanApplication(anyLong(), anyString())).thenReturn(new HashMap<>());
        lenient().when(agentTools.getApplicantFinancialProfile(anyLong(), anyString())).thenReturn(defaultHealthyProfile());
        lenient().when(agentTools.getApplicantLoanHistory(anyLong(), anyString())).thenReturn(new HashMap<>());
        lenient().when(agentTools.calculateDebtToIncomeRatio(anyLong(), anyString())).thenReturn(defaultHealthyDti());
        lenient().when(agentTools.getEligibilityRules()).thenReturn(defaultRules());

        lenient().when(embeddingClient.getEmbedding(anyString())).thenReturn(new float[1536]);
        lenient().when(vectorStore.search(any(), anyInt())).thenReturn(new ArrayList<>());
        lenient().when(openAiClient.isConfigured()).thenReturn(true);

        lenient().when(underwritingResultRepository.save(any(UnderwritingResult.class)))
                .thenAnswer(inv -> {
                    UnderwritingResult res = inv.getArgument(0);
                    res.setId(999L);
                    res.setCreatedAt(java.time.LocalDateTime.now());
                    return res;
                });
        lenient().when(loanRepository.findById(anyLong())).thenReturn(Optional.of(new LoanApplication()));
    }

    @Test
    void analyze_ValidResponse_HighConfidence_NoDocIssues_Succeeds() {
        Map<String, Object> docs = Map.of("anyFlagged", false, "anyFailed", false, "totalDocuments", 2);
        when(agentTools.getDocumentVerificationResults(1L, "ADMIN")).thenReturn(docs);

        String llmResponse = """
            {
              "applicationId": 1,
              "recommendation": "APPROVE",
              "riskLevel": "LOW",
              "confidence": 0.85,
              "reasons": ["Good income", "Low DTI"],
              "verificationIssues": [],
              "policyReferences": [],
              "requiresHumanReview": false
            }
            """;
        when(openAiClient.chat(anyString(), anyString())).thenReturn(llmResponse);

        UnderwritingResultDTO result = underwritingAgentService.analyze(1L, "ADMIN");

        assertNotNull(result);
        assertEquals(UnderwritingRecommendation.APPROVE, result.getRecommendation());
        assertEquals(0.85, result.getConfidence());
        assertEquals(false, result.getRequiresHumanReview());
        assertEquals("gpt-4o-mini", result.getAiModel());
    }

    @Test
    void analyze_LowConfidence_ForcesHumanReview() {
        Map<String, Object> docs = Map.of("anyFlagged", false, "anyFailed", false, "totalDocuments", 2);
        when(agentTools.getDocumentVerificationResults(1L, "ADMIN")).thenReturn(docs);

        String llmResponse = """
            {
              "applicationId": 1,
              "recommendation": "APPROVE",
              "riskLevel": "MEDIUM",
              "confidence": 0.65,
              "reasons": ["Borderline income"],
              "verificationIssues": [],
              "policyReferences": [],
              "requiresHumanReview": false
            }
            """;
        when(openAiClient.chat(anyString(), anyString())).thenReturn(llmResponse);

        UnderwritingResultDTO result = underwritingAgentService.analyze(1L, "ADMIN");

        assertEquals(UnderwritingRecommendation.REVIEW, result.getRecommendation());
        assertEquals(true, result.getRequiresHumanReview());
    }

    @Test
    void analyze_DocumentIssues_ForcesHumanReview() {
        Map<String, Object> docs = Map.of("anyFlagged", true, "anyFailed", false, "totalDocuments", 1);
        when(agentTools.getDocumentVerificationResults(1L, "ADMIN")).thenReturn(docs);

        String llmResponse = """
            {
              "applicationId": 1,
              "recommendation": "APPROVE",
              "riskLevel": "LOW",
              "confidence": 0.90,
              "reasons": ["Looks good"],
              "verificationIssues": [],
              "policyReferences": [],
              "requiresHumanReview": false
            }
            """;
        when(openAiClient.chat(anyString(), anyString())).thenReturn(llmResponse);

        UnderwritingResultDTO result = underwritingAgentService.analyze(1L, "ADMIN");

        assertEquals(true, result.getRequiresHumanReview());
    }

    @Test
    void analyze_OpenAiNotConfigured_UsesDeterministicFallback() {
        when(openAiClient.isConfigured()).thenReturn(false);
        Map<String, Object> docs = Map.of("anyFlagged", false, "anyFailed", false, "totalDocuments", 2);
        when(agentTools.getDocumentVerificationResults(1L, "ADMIN")).thenReturn(docs);

        UnderwritingResultDTO result = underwritingAgentService.analyze(1L, "ADMIN");

        assertNotNull(result);
        assertEquals(UnderwritingAgentService.FALLBACK_MODEL_NAME, result.getAiModel());
        assertEquals(UnderwritingRecommendation.APPROVE, result.getRecommendation());
        assertEquals(RiskLevel.LOW, result.getRiskLevel());
        assertEquals(false, result.getRequiresHumanReview());
        verify(openAiClient, never()).chat(anyString(), anyString());
    }

    @Test
    void analyze_OpenAiFails_FallsBackToDeterministicEngine() {
        Map<String, Object> docs = Map.of("anyFlagged", false, "anyFailed", false, "totalDocuments", 2);
        when(agentTools.getDocumentVerificationResults(1L, "ADMIN")).thenReturn(docs);
        when(agentTools.getApplicantFinancialProfile(1L, "ADMIN")).thenReturn(Map.of(
                "monthlyIncome", 20000,
                "creditScore", 620,
                "existingLoanCount", 0
        ));
        when(agentTools.calculateDebtToIncomeRatio(1L, "ADMIN")).thenReturn(Map.of(
                "debtToIncomeRatio", 0.55,
                "maxAllowedDti", 0.45,
                "dtiExceedsLimit", true
        ));
        when(openAiClient.chat(anyString(), anyString())).thenThrow(new RuntimeException("API Timeout"));

        UnderwritingResultDTO result = underwritingAgentService.analyze(1L, "ADMIN");

        assertNotNull(result);
        assertEquals(UnderwritingAgentService.FALLBACK_MODEL_NAME, result.getAiModel());
        assertEquals(UnderwritingRecommendation.REJECT, result.getRecommendation());
        assertEquals(RiskLevel.HIGH, result.getRiskLevel());
    }

    private Map<String, Object> defaultHealthyProfile() {
        Map<String, Object> map = new HashMap<>();
        map.put("monthlyIncome", 80000);
        map.put("creditScore", 760);
        map.put("existingLoanCount", 0);
        return map;
    }

    private Map<String, Object> defaultHealthyDti() {
        Map<String, Object> map = new HashMap<>();
        map.put("debtToIncomeRatio", 0.25);
        map.put("maxAllowedDti", 0.45);
        map.put("dtiExceedsLimit", false);
        return map;
    }

    private Map<String, Object> defaultRules() {
        Map<String, Object> map = new HashMap<>();
        map.put("minimumMonthlyIncome", 50000.0);
        map.put("minimumCreditScore", 650);
        map.put("maximumDebtToIncomeRatio", 0.45);
        return map;
    }
}
