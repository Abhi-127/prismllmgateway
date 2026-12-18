package com.prism.prismllmgateway.service;

import com.prism.prismllmgateway.config.PrismDataLoader;
import com.prism.prismllmgateway.entity.RequestLogEntity;
import com.prism.prismllmgateway.entity.VirtualKeyEntity;
import com.prism.prismllmgateway.exception.PrismApiException;
import com.prism.prismllmgateway.provider.ProviderAdapter;
import com.prism.prismllmgateway.repository.RequestLogRepository;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.servlet.mvc.method.annotation.StreamingResponseBody;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;

@Service
public class GatewayService {

    public record GatewayResult(int statusCode, String body, String provider, String cacheStatus, boolean fallback, String costUsd) {}
    public record StreamResult(StreamingResponseBody body, String provider, String cacheStatus, boolean fallback) {}

    private final PrismDataLoader dataLoader;
    private final ProviderAdapter providerAdapter;
    private final TenantGuardService tenantGuard;
    private final PromptDifficultyRouter difficultyRouter;
    private final SemanticCacheService semanticCache;
    private final RequestLogRepository logRepository;
    private final ObjectMapper objectMapper;

    @Value("${prism.provider.mode:mock}")
    private String providerMode;

    @Value("${openrouter.api.key:}")
    private String openRouterApiKey;

    @Value("${openrouter.base.url:https://openrouter.ai/api/v1}")
    private String openRouterBaseUrl;

    public GatewayService(PrismDataLoader dataLoader, ProviderAdapter providerAdapter,
                          TenantGuardService tenantGuard, PromptDifficultyRouter difficultyRouter,
                          SemanticCacheService semanticCache, RequestLogRepository logRepository,
                          ObjectMapper objectMapper) {
        this.dataLoader = dataLoader;
        this.providerAdapter = providerAdapter;
        this.tenantGuard = tenantGuard;
        this.difficultyRouter = difficultyRouter;
        this.semanticCache = semanticCache;
        this.logRepository = logRepository;
        this.objectMapper = objectMapper;
    }

    public GatewayResult handleChatCompletion(String authHeader, Map<String, Object> requestBody) {
        long startMs = System.currentTimeMillis();
        String rawKey = extractBearerKey(authHeader);
        String requestedModel = String.valueOf(requestBody.getOrDefault("model", ""));

        VirtualKeyEntity tenant;
        try {
            requestedModel = validateModelName(requestBody);
            tenant = tenantGuard.authorizeAndReserve(authHeader, requestedModel);
        } catch (PrismApiException e) {
            saveLog(rawKey, requestedModel, null, null, mapRejectionStatus(e), 0, 0, 0.0, "miss", false, null, 0, startMs);
            throw e;
        }

        String promptText = extractPromptText(requestBody);
        String effectiveTier = requestedModel;
        String routeReason = null;
        if ("auto".equals(requestedModel)) {
            PromptDifficultyRouter.RoutingDecision decision = difficultyRouter.classify(promptText);
            effectiveTier = decision.tier();
            routeReason = "auto -> " + effectiveTier;
        }

        double actualCost = 0.0;
        AtomicInteger totalRetries = new AtomicInteger(0);
        try {
            if (tenant.isCacheEnabled() && !promptText.isBlank()) {
                Optional<SemanticCacheService.CacheHit> hit = semanticCache.lookup(
                        tenant.getVirtualKey(), effectiveTier, promptText, tenant.getSimilarityThreshold()
                );
                if (hit.isPresent()) {
                    saveLog(tenant.getVirtualKey(), requestedModel, null, null, "cache_hit", 0, 0, 0.0, "hit", false, routeReason, 0, startMs);
                    return new GatewayResult(200, hit.get().responseBody(), hit.get().provider(), "hit", false, "0");
                }
            }

            List<String> chain = buildCandidateChain(effectiveTier);
            for (int i = 0; i < chain.size(); i++) {
                String candidateModel = chain.get(i);
                boolean isFallback = (i > 0);
                try {
                    Target target = resolveTarget(candidateModel);
                    ProviderAdapter.ProviderResponse resp = executeWithRetry(() -> {
                        ProviderAdapter.ProviderResponse r = providerAdapter.chatCompletion(
                                target.providerName(), target.baseUrl(), target.apiKey(), target.upstreamModel(), requestBody
                        );
                        if (r.statusCode() >= 500 || r.statusCode() == 429) {
                            throw new RuntimeException("Transient status " + r.statusCode());
                        }
                        return r;
                    }, totalRetries);

                    int[] tokens = extractTokens(resp.rawBody());
                    actualCost = computeCostUsd(candidateModel, resp.rawBody());
                    String providerHeader = target.providerName() + "/" + target.upstreamModel();

                    if (tenant.isCacheEnabled() && resp.statusCode() == 200 && !promptText.isBlank()) {
                        semanticCache.store(tenant.getVirtualKey(), effectiveTier, promptText, resp.rawBody(), providerHeader);
                    }

                    saveLog(tenant.getVirtualKey(), requestedModel, target.providerName(), target.upstreamModel(),
                            "ok", tokens[0], tokens[1], actualCost, "miss", isFallback, routeReason, totalRetries.get(), startMs);

                    String costStr = String.format(Locale.US, "%.8f", actualCost);
                    return new GatewayResult(resp.statusCode(), resp.rawBody(), providerHeader, "miss", isFallback, costStr);
                } catch (Exception ignored) {
                }
            }
            saveLog(tenant.getVirtualKey(), requestedModel, null, null, "upstream_error", 0, 0, 0.0, "miss", true, routeReason, totalRetries.get(), startMs);
            throw new PrismApiException(HttpStatus.BAD_GATEWAY, "upstream_error", "All upstream providers failed");
        } finally {
            tenantGuard.reconcileCost(tenant.getVirtualKey(), actualCost);
        }
    }

    public StreamResult handleStreamingChatCompletion(String authHeader, Map<String, Object> requestBody) {
        long startMs = System.currentTimeMillis();
        String rawKey = extractBearerKey(authHeader);
        String requestedModel = String.valueOf(requestBody.getOrDefault("model", ""));

        VirtualKeyEntity tenant;
        try {
            requestedModel = validateModelName(requestBody);
            tenant = tenantGuard.authorizeAndReserve(authHeader, requestedModel);
        } catch (PrismApiException e) {
            saveLog(rawKey, requestedModel, null, null, mapRejectionStatus(e), 0, 0, 0.0, "miss", false, null, 0, startMs);
            throw e;
        }

        String effectiveTier = requestedModel;
        String routeReason = null;
        if ("auto".equals(requestedModel)) {
            effectiveTier = difficultyRouter.classify(extractPromptText(requestBody)).tier();
            routeReason = "auto -> " + effectiveTier;
        }

        final String finalRequestedModel = requestedModel;
        final String finalRouteReason = routeReason;
        AtomicInteger totalRetries = new AtomicInteger(0);
        List<String> chain = buildCandidateChain(effectiveTier);

        for (int i = 0; i < chain.size(); i++) {
            String candidateModel = chain.get(i);
            boolean isFallback = (i > 0);
            try {
                Target target = resolveTarget(candidateModel);
                InputStream upstreamStream = executeWithRetry(() ->
                        providerAdapter.streamChatCompletion(
                                target.providerName(), target.baseUrl(), target.apiKey(), target.upstreamModel(), requestBody
                        ), totalRetries
                );

                StreamingResponseBody responseBody = outputStream -> {
                    double finalCost = 0.0;
                    int[] finalTokens = new int[]{0, 0};
                    try (BufferedReader reader = new BufferedReader(new InputStreamReader(upstreamStream, StandardCharsets.UTF_8))) {
                        String line;
                        while ((line = reader.readLine()) != null) {
                            if (line.isBlank()) continue;
                            outputStream.write((line + "\n\n").getBytes(StandardCharsets.UTF_8));
                            outputStream.flush();
                            if (line.startsWith("data: ") && !line.equals("data: [DONE]")) {
                                String jsonPart = line.substring(6);
                                double chunkCost = computeCostUsd(candidateModel, jsonPart);
                                if (chunkCost > 0) {
                                    finalCost = chunkCost;
                                    finalTokens = extractTokens(jsonPart);
                                }
                            }
                        }
                    } finally {
                        tenantGuard.reconcileCost(tenant.getVirtualKey(), finalCost);
                        saveLog(tenant.getVirtualKey(), finalRequestedModel, target.providerName(), target.upstreamModel(),
                                "ok", finalTokens[0], finalTokens[1], finalCost, "miss", isFallback, finalRouteReason, totalRetries.get(), startMs);
                    }
                };
                return new StreamResult(responseBody, target.providerName() + "/" + target.upstreamModel(), "miss", isFallback);
            } catch (Exception ignored) {
            }
        }
        tenantGuard.reconcileCost(tenant.getVirtualKey(), 0.0);
        saveLog(tenant.getVirtualKey(), requestedModel, null, null, "upstream_error", 0, 0, 0.0, "miss", true, routeReason, totalRetries.get(), startMs);
        throw new PrismApiException(HttpStatus.BAD_GATEWAY, "upstream_error", "All upstream providers failed for streaming");
    }

    private void saveLog(String virtualKey, String requestedModel, String resolvedProvider, String resolvedModel,
                         String status, int promptTokens, int completionTokens, double costUsd,
                         String cache, boolean fallback, String routeReason, int retries, long startMs) {
        try {
            RequestLogEntity log = new RequestLogEntity();
            log.setRequestId("req_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12));
            log.setVirtualKey(virtualKey);
            log.setRequestedModel(requestedModel);
            log.setResolvedProvider(resolvedProvider);
            log.setResolvedModel(resolvedModel);
            log.setStatus(status);
            log.setPromptTokens(promptTokens);
            log.setCompletionTokens(completionTokens);
            log.setCostUsd(BigDecimal.valueOf(costUsd).setScale(8, RoundingMode.HALF_UP));
            log.setCache(cache);
            log.setFallback(fallback);
            log.setRouteReason(routeReason);
            log.setRetries(retries);
            log.setLatencyMs(Math.max(1, System.currentTimeMillis() - startMs));
            log.setCreatedAt(Instant.now());
            logRepository.save(log);
        } catch (Exception ignored) {
        }
    }

    private String extractBearerKey(String authHeader) {
        if (authHeader == null || !authHeader.startsWith("Bearer ")) return null;
        return authHeader.substring(7).trim();
    }

    private String mapRejectionStatus(PrismApiException e) {
        String msg = e.getMessage() != null ? e.getMessage().toLowerCase(Locale.ROOT) : "";
        if (msg.contains("budget")) return "rejected_budget";
        if (msg.contains("rate") || msg.contains("limit")) return "rejected_rate_limit";
        if (msg.contains("allow") || msg.contains("model")) return "rejected_allowlist";
        if (msg.contains("key") || msg.contains("auth") || msg.contains("bearer")) return "rejected_auth";
        return "rejected";
    }

    private int[] extractTokens(String rawJson) {
        try {
            JsonNode usage = objectMapper.readTree(rawJson).get("usage");
            if (usage == null || usage.isNull()) return new int[]{0, 0};
            int p = usage.has("prompt_tokens") ? usage.get("prompt_tokens").asInt() : 0;
            int c = usage.has("completion_tokens") ? usage.get("completion_tokens").asInt() : 0;
            return new int[]{p, c};
        } catch (Exception e) {
            return new int[]{0, 0};
        }
    }

    @SuppressWarnings("unchecked")
    private String extractPromptText(Map<String, Object> requestBody) {
        Object msgsObj = requestBody.get("messages");
        if (!(msgsObj instanceof List<?> list)) return "";
        StringBuilder sb = new StringBuilder();
        for (Object item : list) {
            if (item instanceof Map<?, ?> m && m.get("content") != null) {
                if (!sb.isEmpty()) sb.append("\n");
                sb.append(m.get("content"));
            }
        }
        return sb.toString().trim();
    }

    private String validateModelName(Map<String, Object> requestBody) {
        String model = String.valueOf(requestBody.getOrDefault("model", ""));
        if (model.isBlank()) throw new PrismApiException(HttpStatus.NOT_FOUND, "not_found_error", "Missing model name");
        return model;
    }

    private List<String> buildCandidateChain(String aliasOrModel) {
        JsonNode aliases = dataLoader.getGatewayConfig().get("model_aliases");
        if (aliases.has(aliasOrModel) && aliases.get(aliasOrModel).has("primary")) {
            List<String> chain = new ArrayList<>();
            chain.add(aliases.get(aliasOrModel).get("primary").asString());
            if (aliases.get(aliasOrModel).has("fallbacks")) {
                for (JsonNode fb : aliases.get(aliasOrModel).get("fallbacks")) chain.add(fb.asString());
            }
            return chain;
        }
        if (dataLoader.getModelPricing().has(aliasOrModel)) return List.of(aliasOrModel);
        throw new PrismApiException(HttpStatus.NOT_FOUND, "not_found_error", "Unknown model or alias: " + aliasOrModel);
    }

    private record Target(String providerName, String baseUrl, String apiKey, String upstreamModel) {}

    private Target resolveTarget(String pricingModel) {
        if ("openrouter".equalsIgnoreCase(providerMode) && openRouterApiKey != null && !openRouterApiKey.isBlank()) {
            String orModel = pricingModel.contains("large") ? "openai/gpt-4o" : "openai/gpt-4o-mini";
            return new Target("openrouter", openRouterBaseUrl, openRouterApiKey, orModel);
        }
        String providerName = pricingModel.startsWith("beta") ? "beta" : "alpha";
        for (JsonNode p : dataLoader.getGatewayConfig().get("providers")) {
            if (providerName.equals(p.get("name").asString())) {
                return new Target(providerName, p.get("base_url").asString(), p.get("api_key").asString(), pricingModel);
            }
        }
        throw new PrismApiException(HttpStatus.BAD_GATEWAY, "upstream_error", "Unknown provider: " + providerName);
    }

    private <T> T executeWithRetry(java.util.concurrent.Callable<T> action, AtomicInteger retryCounter) throws Exception {
        int maxAttempts = dataLoader.getGatewayConfig().get("retry").get("max_attempts").asInt(3);
        long delayMs = dataLoader.getGatewayConfig().get("retry").get("initial_backoff_ms").asLong(200);
        int multiplier = dataLoader.getGatewayConfig().get("retry").get("backoff_multiplier").asInt(2);

        Exception lastEx = null;
        for (int attempt = 1; attempt <= maxAttempts; attempt++) {
            try {
                return action.call();
            } catch (Exception e) {
                lastEx = e;
                if (attempt < maxAttempts) {
                    retryCounter.incrementAndGet();
                    Thread.sleep(delayMs);
                    delayMs *= multiplier;
                }
            }
        }
        throw lastEx;
    }

    private double computeCostUsd(String model, String rawJson) {
        try {
            JsonNode root = objectMapper.readTree(rawJson);
            JsonNode usage = root.get("usage");
            JsonNode price = dataLoader.getModelPricing().get(model);
            if (usage == null || usage.isNull() || price == null) return 0.0;

            long promptTokens = usage.has("prompt_tokens") ? usage.get("prompt_tokens").asLong() : 0;
            long completionTokens = usage.has("completion_tokens") ? usage.get("completion_tokens").asLong() : 0;
            return (promptTokens / 1_000_000.0) * price.get("input_per_1m").asDouble()
                    + (completionTokens / 1_000_000.0) * price.get("output_per_1m").asDouble();
        } catch (Exception e) {
            return 0.0;
        }
    }
}