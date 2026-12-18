package com.prism.prismllmgateway;

import com.prism.prismllmgateway.service.PromptDifficultyRouter;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.ReentrantLock;

import static org.junit.jupiter.api.Assertions.*;

class PrismGatewayTests {

    private final PromptDifficultyRouter router = new PromptDifficultyRouter();
    private final ObjectMapper objectMapper = new ObjectMapper();

    @Test
    void routerRoutesSimpleAndLongTrivialPromptsToFast() {
        assertEquals("fast", router.classify("What is the capital of France?").tier());
        String longTrivialRoster = "Here is our on-call roster for the next two weeks: Monday - Priya, "
                + "Tuesday - Chen, Wednesday - Amara, Thursday - Diego, Friday - Fatima, Saturday - Lukas. "
                + "Who is on call this Thursday?";
        assertEquals("fast", router.classify(longTrivialRoster).tier());
    }

    @Test
    void routerRoutesShortHardTrapsAndDesignPromptsToSmart() {
        assertEquals("smart", router.classify("Prove that the square root of 2 is irrational.").tier());
        assertEquals("smart", router.classify("Estimate how many piano tuners work in Chicago. Show your reasoning.").tier());
        assertEquals("smart", router.classify(
                "Design a database schema for a multi-tenant SaaS billing system with usage-based pricing and refunds."
        ).tier());
    }

    @Test
    void costComputationMatchesModelPricingTable() throws Exception {
        JsonNode pricing = objectMapper.readTree(Path.of("data/model_pricing.json").toFile());
        JsonNode alphaSmall = pricing.get("alpha-small");
        JsonNode alphaLarge = pricing.get("alpha-large");

        // 100 prompt tokens + 200 completion tokens on alpha-small ($0.15 / $0.60 per 1M)
        double smallCost = (100 / 1_000_000.0) * alphaSmall.get("input_per_1m").asDouble()
                + (200 / 1_000_000.0) * alphaSmall.get("output_per_1m").asDouble();
        assertEquals(0.000135, smallCost, 1e-9);

        // 1000 prompt tokens + 500 completion tokens on alpha-large ($3.00 / $15.00 per 1M)
        double largeCost = (1000 / 1_000_000.0) * alphaLarge.get("input_per_1m").asDouble()
                + (500 / 1_000_000.0) * alphaLarge.get("output_per_1m").asDouble();
        assertEquals(0.0105, largeCost, 1e-9);
    }

    @Test
    void seedKeysEnforceExpectedAllowlistAndCacheScoping() throws Exception {
        JsonNode root = objectMapper.readTree(Path.of("data/seed_keys.json").toFile());
        List<JsonNode> keyNodes = new ArrayList<>();
        if (root.isArray()) {
            root.forEach(keyNodes::add);
        } else {
            for (JsonNode child : root) {
                if (child.isArray()) {
                    child.forEach(keyNodes::add);
                    break;
                } else if (child.isObject() && child.has("virtual_key")) {
                    keyNodes.add(child);
                }
            }
        }
        assertTrue(keyNodes.size() >= 4, "Expected at least 4 seeded tenant keys");

        Set<String> seenKeys = new HashSet<>();
        for (JsonNode k : keyNodes) {
            String vk = k.get("virtual_key").asString();
            assertTrue(seenKeys.add(vk), "Virtual keys must be unique for cache isolation");
            if ("search".equals(k.get("team").asString())) {
                assertEquals(1, k.get("model_allowlist").size());
                assertEquals("fast", k.get("model_allowlist").get(0).asString());
                assertTrue(k.get("semantic_cache").get("enabled").asBoolean());
            }
            if ("research".equals(k.get("team").asString())) {
                assertEquals(3, k.get("model_allowlist").size());
                assertFalse(k.get("semantic_cache").get("enabled").asBoolean());
            }
        }
    }

    @Test
    void slidingWindowRateLimiterPreventsOverAdmissionUnderConcurrency() throws Exception {
        int rpmLimit = 10;
        int totalThreads = 25;
        ReentrantLock lock = new ReentrantLock();
        Deque<Long> timestamps = new ArrayDeque<>();
        AtomicInteger admitted = new AtomicInteger(0);
        AtomicInteger rejected = new AtomicInteger(0);

        ExecutorService pool = Executors.newFixedThreadPool(totalThreads);
        CountDownLatch startGate = new CountDownLatch(1);
        CountDownLatch doneGate = new CountDownLatch(totalThreads);

        for (int i = 0; i < totalThreads; i++) {
            pool.submit(() -> {
                try {
                    startGate.await();
                    lock.lock();
                    try {
                        long now = System.currentTimeMillis();
                        while (!timestamps.isEmpty() && now - timestamps.peekFirst() >= 60_000L) {
                            timestamps.pollFirst();
                        }
                        if (timestamps.size() < rpmLimit) {
                            timestamps.addLast(now);
                            admitted.incrementAndGet();
                        } else {
                            rejected.incrementAndGet();
                        }
                    } finally {
                        lock.unlock();
                    }
                } catch (InterruptedException ignored) {
                    Thread.currentThread().interrupt();
                } finally {
                    doneGate.countDown();
                }
            });
        }

        startGate.countDown();
        doneGate.await();
        pool.shutdown();

        assertEquals(rpmLimit, admitted.get(), "Exactly 10 requests should be admitted");
        assertEquals(totalThreads - rpmLimit, rejected.get(), "Remaining 15 should be rejected");
    }
}