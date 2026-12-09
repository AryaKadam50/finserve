package com.finserve.service;

import com.finserve.model.DocumentChunk;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Automated unit tests for policy ingestion (14 chunks) and cosine similarity RAG search.
 */
public class PolicyRagTest {

    private SimpleVectorStore vectorStore;
    private OpenAiEmbeddingClient embeddingClient;
    private PolicyIngestionService ingestionService;

    @BeforeEach
    void setUp() {
        vectorStore = new SimpleVectorStore();
        embeddingClient = new OpenAiEmbeddingClient();
        ingestionService = new PolicyIngestionService(vectorStore, embeddingClient);
        ingestionService.ingestPoliciesOnStartup();
    }

    @Test
    void ingestPoliciesOnStartup_Loads14Chunks() {
        assertEquals(14, vectorStore.size(), "Expected 14 non-empty policy chunks across the 4 policy documents");
    }

    @Test
    void cosineSimilarityAndTop3Search_ReturnsRelevantChunks() {
        float[] dtiQuery = embeddingClient.getEmbedding("Debt to income ratio DTI 45% ceiling and EMI obligations");
        assertEquals(1536, dtiQuery.length);

        List<SimpleVectorStore.SearchResult> top3 = vectorStore.search(dtiQuery, 3);
        assertEquals(3, top3.size());
        assertTrue(top3.get(0).getScore() >= top3.get(1).getScore());
        assertTrue(top3.get(1).getScore() >= top3.get(2).getScore());
        assertTrue(
                top3.stream().anyMatch(r -> r.getChunk().getDocumentName().toLowerCase().contains("dti")
                        || r.getChunk().getContent().toLowerCase().contains("dti")),
                "Top-3 RAG results should include DTI policy guidance"
        );
    }

    @Test
    void vectorStore_CosineSimilarityMath_IdenticalAndOrthogonal() {
        SimpleVectorStore store = new SimpleVectorStore();
        store.addChunk(new DocumentChunk("DocA", "Sec1", "Identical vector", new float[]{1f, 0f, 0f}));
        store.addChunk(new DocumentChunk("DocB", "Sec2", "Orthogonal vector", new float[]{0f, 1f, 0f}));

        List<SimpleVectorStore.SearchResult> results = store.search(new float[]{1f, 0f, 0f}, 2);
        assertEquals(2, results.size());
        assertEquals("DocA", results.get(0).getChunk().getDocumentName());
        assertEquals(1.0, results.get(0).getScore(), 1e-6);
        assertEquals(0.0, results.get(1).getScore(), 1e-6);
    }
}
