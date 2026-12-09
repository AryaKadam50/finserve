# FinServe — Digital Loan Origination & Underwriting Platform

FinServe is a full-stack digital lending and underwriting platform powered by **Java 17, Spring Boot, Spring MVC, Spring Security, and stateless JWT authentication**, paired with a **React + Vite** frontend and **MySQL** persistence (with an H2 standalone local/test profile).

---

## Architecture & Tech Stack

```
Borrower / Admin Browser
           │
           ▼
 React + Vite Frontend (Port 5173)
           │
           │  (REST API calls / Proxied via Vite with Bearer JWT)
           ▼
 Spring Boot Backend (Port 8080)
   ├── Spring Security (Stateless JWT Filter, BCrypt, RBAC: USER / ADMIN)
   ├── Spring MVC Controllers & Validation
   ├── Document Verification Engine (Deterministic 5% Income Tolerance)
   ├── Policy RAG (In-Memory 1536-dim Cosine Similarity over 14 Chunks)
   └── AI Underwriting Agent (OpenAI gpt-4o-mini + Deterministic Fallback)
           │
           ▼
 MySQL 8 (Spring Data JPA / Hibernate) — or H2 (local / test profile)
```

| Layer | Technology | Details |
|---|---|---|
| **Backend** | Java 17, Spring Boot 3.2, Spring MVC | Layered architecture (`controller`, `service`, `repository`, `security`, `model`, `dto`, `exception`) |
| **Security & Auth** | Spring Security, JJWT (HS256), BCrypt | Stateless `JwtAuthenticationFilter`, BCrypt password hashing, RBAC across `USER` (borrower) & `ADMIN` |
| **Database & ORM** | MySQL 8 / Spring Data JPA (H2 for tests) | Entities: `User`, `LoanApplication`, `Document`, `VerificationResult`, `UnderwritingResult`, `AuditEvent` |
| **Document Verification** | Spring Multipart + Rule Engine | 10MB limit, PDF/PNG/JPG validation, $\pm 5\%$ income tolerance matching |
| **AI Underwriting** | OpenAI API (`gpt-4o-mini`) + Policy RAG | Top-3 cosine similarity retrieval over 14 policy chunks with deterministic fallback |
| **Rate Limiting & Ops** | Bucket4j, Spring Boot Actuator, Micrometer | 10 req/min rate limit on underwriting analysis, Prometheus metrics |
| **Frontend** | React 18, Vite, React Router, Axios | Dark glassmorphic UI, borrower dashboard, admin underwriting queue |

---

## Key Features

### 1. Borrower Lifecycle & Application Tracking
- **Account Management:** Self-service borrower registration and login with BCrypt password hashing and signed stateless JWT tokens.
- **Loan Origination:** Captures loan amount, tenure, monthly income, expenses, existing EMIs, existing loan count, credit score, and employment details.
- **Document Ingestion & Verification:** Uploads Salary Slips and Employment Proof (`.pdf`, `.png`, `.jpg`, `.jpeg`) and verifies extracted values deterministically with a $\pm 5\%$ income tolerance (`MATCH`, `MISMATCH`, `NOT_FOUND`).
- **Tracked Application Statuses:** `PENDING`, `UNDER_REVIEW`, `AI_RECOMMENDED`, `PENDING_HUMAN_REVIEW`, `INFO_REQUESTED`, `APPROVED`, `REJECTED`.

### 2. Financial Ratios & AI-Assisted Underwriting (with Deterministic Fallback)
- **EMI & DTI Rules:** Calculates proposed monthly EMI at **12% p.a.** reducing balance and evaluates total Debt-to-Income (DTI) ratio against a **45% ceiling**.
- **Top-3 Policy RAG:** Ingests `dti-policy.md`, `income-requirements.md`, `credit-score.md`, and `manual-review.md` into **14 vector chunks** (1536-dimensional embeddings) and retrieves the top-3 policy sections via cosine similarity.
- **OpenAI + Deterministic Fallback:** Calls OpenAI `gpt-4o-mini` when `OPENAI_API_KEY` is configured; automatically falls back to the deterministic policy engine when no API key is set or if OpenAI is unreachable.
- **Non-Autonomous Guardrail & Override Auditing:** AI never directly approves or rejects loans (`AI_RECOMMENDED` / `PENDING_HUMAN_REVIEW`). Admins overriding an AI recommendation must supply an explicit justification, persisted to an immutable `audit_events` trail.

---

## Local Setup & Development

### Prerequisites
- **Java 17+**
- **Maven 3.9+**
- **Node.js 18+** (for `finserve-frontend`)
- **MySQL 8** (optional if using the standalone `local` H2 profile)

### 1. Start the Spring Boot Backend

**Option A: Standalone Local Mode (H2 in-memory database, zero external DB setup):**
```bash
cd finserve-backend
mvn spring-boot:run -Dspring-boot.run.profiles=local
```

**Option B: With MySQL (or Docker Compose):**
```bash
# Ensure MySQL is running on localhost:3306 (or run `docker compose up -d db`)
cd finserve-backend
mvn spring-boot:run
```

The backend runs on **`http://localhost:8080`**, ingests all **14 policy chunks** into vector memory on startup, and seeds the default Admin account (`admin@finserve.com` / `admin123`).

### 2. Start the Frontend
```bash
cd finserve-frontend
npm install
npm run dev
```
The frontend runs on **`http://localhost:5173`** and proxies `/api/*` requests to `http://localhost:8080`.

---

## Running Automated Tests & Postman

Run the JUnit 5 & Spring Boot MockMvc test suite (covering JWT auth, RBAC, EMI math at 12% p.a., 5% income tolerance verification, 14-chunk RAG cosine search, deterministic underwriting fallback, and immutable audit trail):

```bash
cd finserve-backend
mvn test
```

Import [`postman/FinServe.postman_collection.json`](postman/FinServe.postman_collection.json) into Postman to test all REST endpoints with automatic Bearer JWT token capture.

---

## Project Structure

```
finserve/
├── finserve-backend/
│   ├── pom.xml
│   └── src/
│       ├── main/java/com/finserve/
│       │   ├── config/          # SecurityConfig, CorsConfig, RateLimitingInterceptor, AdminSeeder
│       │   ├── controller/      # UserController, LoanController, DocumentController, UnderwritingController, HealthController
│       │   ├── dto/             # Request/Response DTOs and ApiResponse wrapper
│       │   ├── exception/       # GlobalExceptionHandler & custom HTTP exceptions
│       │   ├── model/           # JPA Entities (User, LoanApplication, Document, VerificationResult, UnderwritingResult, AuditEvent)
│       │   ├── repository/      # Spring Data JPA repositories
│       │   ├── security/        # JwtService, JwtAuthenticationFilter, FinServeUserPrincipal
│       │   └── service/         # Business logic, VerificationService, RAG, OpenAI & Deterministic Underwriting
│       ├── main/resources/
│       │   ├── policies/        # 4 markdown policy documents (14 RAG chunks)
│       │   ├── application.properties
│       │   └── application-local.properties
│       └── test/java/com/finserve/
│           ├── security/        # JwtServiceTest
│           ├── service/         # AgentToolsTest, VerificationServiceTest, DocumentServiceTest, PolicyRagTest, UnderwritingAgentServiceTest
│           └── SecurityAndWorkflowIntegrationTest.java
├── finserve-frontend/           # React 18 + Vite frontend
├── postman/                     # Postman API collection
├── docker-compose.yml
├── schema.sql
└── README.md
```
