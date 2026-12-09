package com.finserve;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.finserve.model.AuditEvent;
import com.finserve.model.User;
import com.finserve.repository.AuditEventRepository;
import com.finserve.repository.UserRepository;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
public class SecurityAndWorkflowIntegrationTest {

    @Autowired private MockMvc mockMvc;
    @Autowired private ObjectMapper objectMapper;
    @Autowired private UserRepository userRepository;
    @Autowired private AuditEventRepository auditEventRepository;

    @Test
    void fullLoanLifecycle_WithStatelessJwtRbacOverrideAndImmutableAuditTrail() throws Exception {
        // 1. Unauthenticated access to protected route returns 401
        mockMvc.perform(get("/api/loans"))
                .andExpect(status().isUnauthorized());

        // 2. Register borrower -> BCrypt hashed password + JWT issued
        String registerPayload = """
                {
                  "name": "Riya Patel",
                  "email": "riya@example.com",
                  "password": "password123",
                  "phone": "9876543210"
                }
                """;
        MvcResult regRes = mockMvc.perform(post("/api/users/register")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(registerPayload))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.success").value(true))
                .andExpect(jsonPath("$.data.token").isNotEmpty())
                .andExpect(jsonPath("$.data.role").value("USER"))
                .andReturn();

        JsonNode regJson = objectMapper.readTree(regRes.getResponse().getContentAsString()).path("data");
        long borrowerId = regJson.path("id").asLong();
        String borrowerToken = regJson.path("token").asText();

        User savedBorrower = userRepository.findByEmail("riya@example.com").orElseThrow();
        assertNotEquals("password123", savedBorrower.getPassword());
        assertTrue(savedBorrower.getPassword().startsWith("$2"));

        // 3. Register second borrower to verify data isolation
        String registerOther = """
                {
                  "name": "Other User",
                  "email": "other@example.com",
                  "password": "password123",
                  "phone": "9111111111"
                }
                """;
        MvcResult otherRes = mockMvc.perform(post("/api/users/register")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(registerOther))
                .andExpect(status().isCreated())
                .andReturn();
        String otherToken = objectMapper.readTree(otherRes.getResponse().getContentAsString())
                .path("data").path("token").asText();

        // 4. Borrower submits low-income loan (status -> UNDER_REVIEW)
        String loanPayload = """
                {
                  "amount": 500000,
                  "tenure": 24,
                  "monthlyIncome": 30000,
                  "monthlyExpenses": 10000,
                  "existingMonthlyEmi": 5000,
                  "existingLoanCount": 0,
                  "employmentType": "Salaried",
                  "yearsOfEmployment": 3,
                  "creditScore": 740,
                  "purpose": "Home renovation"
                }
                """;
        MvcResult loanRes = mockMvc.perform(post("/api/loans")
                        .header("Authorization", "Bearer " + borrowerToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(loanPayload))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.status").value("UNDER_REVIEW"))
                .andReturn();
        long loanId = objectMapper.readTree(loanRes.getResponse().getContentAsString()).path("id").asLong();

        // 5. Borrower isolation: other borrower cannot read Riya's loan or loans list
        mockMvc.perform(get("/api/loans/" + loanId)
                        .header("Authorization", "Bearer " + otherToken))
                .andExpect(status().isForbidden());

        mockMvc.perform(get("/api/users/" + borrowerId + "/loans")
                        .header("Authorization", "Bearer " + otherToken))
                .andExpect(status().isForbidden());

        // 6. RBAC: Borrower cannot access admin queue or trigger underwriting
        mockMvc.perform(get("/api/loans")
                        .header("Authorization", "Bearer " + borrowerToken))
                .andExpect(status().isForbidden());

        mockMvc.perform(post("/api/underwriting/" + loanId + "/analyze")
                        .header("Authorization", "Bearer " + borrowerToken))
                .andExpect(status().isForbidden());

        // 7. Borrower uploads Salary Slip -> deterministic verification within 5% tolerance
        MockMultipartFile salarySlip = new MockMultipartFile(
                "file", "salary-slip.pdf", "application/pdf", "pdf-content".getBytes());
        mockMvc.perform(multipart("/api/loans/" + loanId + "/documents")
                        .file(salarySlip)
                        .param("type", "SALARY_SLIP")
                        .header("Authorization", "Bearer " + borrowerToken))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.data.verificationStatus").value("VERIFIED"));

        // 8. Admin logs in and obtains JWT
        String adminLogin = """
                {
                  "email": "admin@finserve.com",
                  "password": "admin123"
                }
                """;
        MvcResult adminRes = mockMvc.perform(post("/api/users/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(adminLogin))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.role").value("ADMIN"))
                .andExpect(jsonPath("$.data.token").isNotEmpty())
                .andReturn();
        String adminToken = objectMapper.readTree(adminRes.getResponse().getContentAsString())
                .path("data").path("token").asText();

        // 9. Admin runs AI underwriting (deterministic fallback since OPENAI_API_KEY is unset in test)
        // Income 30k < 50k minimum -> recommends REJECT
        mockMvc.perform(post("/api/underwriting/" + loanId + "/analyze")
                        .header("Authorization", "Bearer " + adminToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.recommendation").value("REJECT"))
                .andExpect(jsonPath("$.data.policyReferences").isArray());

        // 10. Admin tries to override AI REJECT -> APPROVED without justification -> 400 Bad Request
        mockMvc.perform(put("/api/loans/" + loanId + "/status")
                        .header("Authorization", "Bearer " + adminToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"status\": \"APPROVED\"}"))
                .andExpect(status().isBadRequest());

        // 11. Admin overrides with mandatory justification -> 200 OK & immutable audit trail recorded
        mockMvc.perform(put("/api/loans/" + loanId + "/status")
                        .header("Authorization", "Bearer " + adminToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"status\": \"APPROVED\", \"overrideReason\": \"Strong collateral verified offline\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("APPROVED"));

        mockMvc.perform(get("/api/loans/" + loanId + "/audit-events")
                        .header("Authorization", "Bearer " + adminToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[?(@.actionType == 'ADMIN_OVERRIDE_APPROVED')]").exists());

        // 12. Verify audit event immutability at persistence layer
        AuditEvent evt = auditEventRepository.findByApplicationIdOrderByCreatedAtAsc(loanId).get(0);
        String originalDescription = evt.getDescription();
        evt.setDescription("tampered");
        auditEventRepository.saveAndFlush(evt);
        AuditEvent reloaded = auditEventRepository.findById(evt.getId()).orElseThrow();
        assertEquals(originalDescription, reloaded.getDescription());
        assertThrows(Exception.class, () -> {
            auditEventRepository.deleteById(evt.getId());
            auditEventRepository.flush();
        });
    }
}
