package com.prism.prismllmgateway.service;

import dev.langchain4j.data.embedding.Embedding;
import dev.langchain4j.model.embedding.EmbeddingModel;
import dev.langchain4j.model.embedding.onnx.allminilml6v2q.AllMiniLmL6V2QuantizedEmbeddingModel;
import jakarta.annotation.PostConstruct;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicLong;

@Service
public class SemanticCacheService {

    public record CacheHit(String responseBody, String provider, double similarity) {}

    private final JdbcTemplate jdbcTemplate;
    private final EmbeddingModel embeddingModel;
    private final AtomicLong totalHits = new AtomicLong(0);
    private final AtomicLong totalMisses = new AtomicLong(0);

    public SemanticCacheService(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
        this.embeddingModel = new AllMiniLmL6V2QuantizedEmbeddingModel();
    }

    @PostConstruct
    public void initPgVectorTable() {
        jdbcTemplate.execute("CREATE EXTENSION IF NOT EXISTS vector");
        jdbcTemplate.execute("""
                CREATE TABLE IF NOT EXISTS semantic_cache (
                    id BIGSERIAL PRIMARY KEY,
                    virtual_key VARCHAR(128) NOT NULL,
                    tier VARCHAR(64) NOT NULL,
                    prompt_text TEXT NOT NULL,
                    embedding vector(384) NOT NULL,
                    response_body TEXT NOT NULL,
                    provider VARCHAR(128) NOT NULL,
                    created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP
                )
                """);
        System.out.println("Initialized pgvector semantic_cache table");
    }

    public Optional<CacheHit> lookup(String virtualKey, String tier, String promptText, double threshold) {
        String vectorLiteral = toVectorLiteral(embed(promptText));
        List<CacheHit> matches = jdbcTemplate.query(
                """
                SELECT response_body, provider, 1 - (embedding <=> ?::vector) AS similarity
                FROM semantic_cache
                WHERE virtual_key = ? AND tier = ?
                ORDER BY embedding <=> ?::vector ASC
                LIMIT 1
                """,
                (rs, rowNum) -> new CacheHit(
                        rs.getString("response_body"),
                        rs.getString("provider"),
                        rs.getDouble("similarity")
                ),
                vectorLiteral, virtualKey, tier, vectorLiteral
        );

        if (!matches.isEmpty() && matches.get(0).similarity() >= threshold) {
            totalHits.incrementAndGet();
            return Optional.of(matches.get(0));
        }
        totalMisses.incrementAndGet();
        return Optional.empty();
    }

    public void store(String virtualKey, String tier, String promptText, String responseBody, String provider) {
        String vectorLiteral = toVectorLiteral(embed(promptText));
        jdbcTemplate.update(
                """
                INSERT INTO semantic_cache (virtual_key, tier, prompt_text, embedding, response_body, provider)
                VALUES (?, ?, ?, ?::vector, ?, ?)
                """,
                virtualKey, tier, promptText, vectorLiteral, responseBody, provider
        );
    }

    public long getTotalHits() { return totalHits.get(); }
    public long getTotalMisses() { return totalMisses.get(); }

    private float[] embed(String text) {
        Embedding embedding = embeddingModel.embed(text).content();
        return embedding.vector();
    }

    private String toVectorLiteral(float[] vector) {
        StringBuilder sb = new StringBuilder("[");
        for (int i = 0; i < vector.length; i++) {
            if (i > 0) sb.append(',');
            sb.append(vector[i]);
        }
        sb.append(']');
        return sb.toString();
    }
}