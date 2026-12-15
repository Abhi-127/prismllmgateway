package com.prism.prismllmgateway.service;

import com.prism.prismllmgateway.config.PrismDataLoader;
import com.prism.prismllmgateway.entity.VirtualKeyEntity;
import com.prism.prismllmgateway.exception.PrismApiException;
import com.prism.prismllmgateway.repository.VirtualKeyRepository;
import jakarta.annotation.PostConstruct;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import tools.jackson.databind.JsonNode;

import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;

@Service
public class TenantGuardService {

    private static final double MIN_ESTIMATED_COST_USD = 0.000012;

    private final VirtualKeyRepository repository;
    private final PrismDataLoader dataLoader;
    private final ConcurrentHashMap<String, ReentrantLock> keyLocks = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Deque<Long>> requestTimestamps = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Double> inFlightReservedUsd = new ConcurrentHashMap<>();

    public TenantGuardService(VirtualKeyRepository repository, PrismDataLoader dataLoader) {
        this.repository = repository;
        this.dataLoader = dataLoader;
    }

    @PostConstruct
    public void seedTenantsIfMissing() {
        JsonNode tenants = dataLoader.getSeedKeys().get("tenants");
        for (JsonNode t : tenants) {
            String key = t.get("virtual_key").asString();
            if (!repository.existsById(key)) {
                VirtualKeyEntity entity = new VirtualKeyEntity();
                entity.setVirtualKey(key);
                entity.setTeam(t.get("team").asString());
                entity.setMonthlyBudgetUsd(t.get("monthly_budget_usd").asDouble());
                entity.setSpentUsd(0.0);
                entity.setRequestsPerMinute(t.get("rate_limit").get("requests_per_minute").asInt());
                entity.setTokensPerMinute(t.get("rate_limit").get("tokens_per_minute").asInt());

                List<String> models = new ArrayList<>();
                for (JsonNode m : t.get("model_allowlist")) models.add(m.asString());
                entity.setModelAllowlist(String.join(",", models));

                JsonNode cache = t.get("semantic_cache");
                entity.setCacheEnabled(cache.get("enabled").asBoolean());
                entity.setSimilarityThreshold(cache.has("similarity_threshold") ? cache.get("similarity_threshold").asDouble() : 0.90);

                repository.save(entity);
            }
        }
        System.out.println("Seeded virtual keys into PostgreSQL: " + repository.count() + " tenants");
    }

    public VirtualKeyEntity authorizeAndReserve(String authHeader, String requestedModel) {
        if (authHeader == null || !authHeader.startsWith("Bearer ")) {
            throw new PrismApiException(HttpStatus.UNAUTHORIZED, "authentication_error", "Missing or invalid Authorization header");
        }
        String apiKey = authHeader.substring(7).trim();

        ReentrantLock lock = keyLocks.computeIfAbsent(apiKey, k -> new ReentrantLock());
        lock.lock();
        try {
            VirtualKeyEntity tenant = repository.findById(apiKey)
                    .orElseThrow(() -> new PrismApiException(HttpStatus.UNAUTHORIZED, "authentication_error", "Invalid virtual key"));

            // 1. Model allowlist check
            List<String> allowed = Arrays.asList(tenant.getModelAllowlist().split(","));
            if (!allowed.contains(requestedModel)) {
                throw new PrismApiException(HttpStatus.FORBIDDEN, "model_not_allowed",
                        "Model '" + requestedModel + "' is not allowed for team '" + tenant.getTeam() + "'");
            }

            // 2. Sliding-window RPM rate limit check (60 seconds)
            long now = System.currentTimeMillis();
            Deque<Long> window = requestTimestamps.computeIfAbsent(apiKey, k -> new ArrayDeque<>());
            while (!window.isEmpty() && now - window.peekFirst() >= 60_000L) {
                window.pollFirst();
            }
            if (window.size() >= tenant.getRequestsPerMinute()) {
                throw new PrismApiException(HttpStatus.TOO_MANY_REQUESTS, "rate_limit_exceeded",
                        "Rate limit of " + tenant.getRequestsPerMinute() + " requests/min exceeded");
            }

            // 3. Monthly budget check + atomic reservation
            double reserved = inFlightReservedUsd.getOrDefault(apiKey, 0.0);
            if (tenant.getSpentUsd() + reserved + MIN_ESTIMATED_COST_USD > tenant.getMonthlyBudgetUsd()) {
                throw new PrismApiException(HttpStatus.PAYMENT_REQUIRED, "budget_exceeded",
                        String.format(Locale.US, "Monthly budget of $%.5f exhausted for this key", tenant.getMonthlyBudgetUsd()));
            }

            window.addLast(now);
            inFlightReservedUsd.put(apiKey, reserved + MIN_ESTIMATED_COST_USD);
            return tenant;
        } finally {
            lock.unlock();
        }
    }

    public void reconcileCost(String apiKey, double actualCostUsd) {
        ReentrantLock lock = keyLocks.computeIfAbsent(apiKey, k -> new ReentrantLock());
        lock.lock();
        try {
            double reserved = inFlightReservedUsd.getOrDefault(apiKey, 0.0);
            inFlightReservedUsd.put(apiKey, Math.max(0.0, reserved - MIN_ESTIMATED_COST_USD));

            repository.findById(apiKey).ifPresent(tenant -> {
                tenant.setSpentUsd(tenant.getSpentUsd() + actualCostUsd);
                repository.save(tenant);
            });
        } finally {
            lock.unlock();
        }
    }
}
