package com.prism.prismllmgateway.service;

import com.prism.prismllmgateway.config.PrismDataLoader;
import com.prism.prismllmgateway.entity.VirtualKeyEntity;
import com.prism.prismllmgateway.exception.PrismApiException;
import com.prism.prismllmgateway.provider.ProviderAdapter;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.servlet.mvc.method.annotation.StreamingResponseBody;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.*;

@Service
public class GatewayService {

    public record GatewayResult(int statusCode, String body, String provider, String cacheStatus, boolean fallback, String costUsd) {}
    public record StreamResult(StreamingResponseBody body, String provider, String cacheStatus, boolean fallback) {}

    private final PrismDataLoader dataLoader;
    private final ProviderAdapter providerAdapter;
    private final TenantGuardService tenantGuard;
    private final PromptDifficultyRouter difficultyRouter;
    private final SemanticCacheService semanticCache;
    private final ObjectMapper objectMapper;

    @Value("${prism.provider.mode:mock}")
    private String providerMode;

    @Value("${openrouter.api.key:}")
    private String openRouterApiKey;

    @Value("${openrouter.base.url:https://openrouter.ai/api/v1}")
    private String openRouterBaseUrl;

    public GatewayService(PrismDataLoader dataLoader, ProviderAdapter providerAdapter,
                          TenantGuardService tenantGuard, PromptDifficultyRouter difficultyRouter,
                          SemanticCacheService semanticCache, ObjectMapper objectMapper) {
        this.dataLoader = dataLoader;
        this.providerAdapter = providerAdapter;
        this.tenantGuard = tenantGuard;
        this.difficultyRouter = difficultyRouter;
        this.semanticCache = semanticCache;
        this.objectMapper = objectMapper;
    }

    public GatewayResult handleChatCompletion(String authHeader, Map<String, Object> requestBody) {
        String requestedModel = validateModelName(requestBody);
        VirtualKeyEntity tenant = tenantGuard.authorizeAndReserve(authHeader, requestedModel);
        String promptText = extractPromptText(requestBody);

        String effectiveTier = requestedModel;
        if ("auto".equals(requestedModel)) {
            PromptDifficultyRouter.RoutingDecision decision = difficultyRouter.classify(promptText);
            effectiveTier = decision.tier();
        }

        double actualCost = 0.0;
        try {
            // 1. Semantic Cache Check (per virtual key & tier)
            if (tenant.isCacheEnabled() && !promptText.isBlank()) {
                Optional<SemanticCacheService.CacheHit> hit = semanticCache.lookup(
                        tenant.getVirtualKey(), effectiveTier, promptText, tenant.getSimilarityThreshold()
                );
                if (hit.isPresent()) {
                    return new GatewayResult(200, hit.get().responseBody(), hit.get().provider(), "hit", false, "0");
                }
            }

            // 2. Upstream Provider Call with Retries + Failover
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
                    });

                    actualCost = computeCostUsd(candidateModel, resp.rawBody());
                    String providerHeader = target.providerName() + "/" + target.upstreamModel();

                    if (tenant.isCacheEnabled() && resp.statusCode() == 200 && !promptText.isBlank()) {
                        semanticCache.store(tenant.getVirtualKey(), effectiveTier, promptText, resp.rawBody(), providerHeader);
                    }

                    String costStr = String.format(Locale.US, "%.8f", actualCost);
                    return new GatewayResult(resp.statusCode(), resp.rawBody(), providerHeader, "miss", isFallback, costStr);
                } catch (Exception ignored) {
                }
            }
            throw new PrismApiException(HttpStatus.BAD_GATEWAY, "upstream_error", "All upstream providers failed");
        } finally {
            tenantGuard.reconcileCost(tenant.getVirtualKey(), actualCost);
        }
    }

    public StreamResult handleStreamingChatCompletion(String authHeader, Map<String, Object> requestBody) {
        String requestedModel = validateModelName(requestBody);
        VirtualKeyEntity tenant = tenantGuard.authorizeAndReserve(authHeader, requestedModel);
        String effectiveTier = "auto".equals(requestedModel)
                ? difficultyRouter.classify(extractPromptText(requestBody)).tier()
                : requestedModel;

        List<String> chain = buildCandidateChain(effectiveTier);
        for (int i = 0; i < chain.size(); i++) {
            String candidateModel = chain.get(i);
            boolean isFallback = (i > 0);
            try {
                Target target = resolveTarget(candidateModel);
                InputStream upstreamStream = executeWithRetry(() ->
                        providerAdapter.streamChatCompletion(
                                target.providerName(), target.baseUrl(), target.apiKey(), target.upstreamModel(), requestBody
                        )
                );

                StreamingResponseBody responseBody = outputStream -> {
                    double finalCost = 0.0;
                    try (BufferedReader reader = new BufferedReader(new InputStreamReader(upstreamStream, StandardCharsets.UTF_8))) {
                        String line;
                        while ((line = reader.readLine()) != null) {
                            if (line.isBlank()) continue;
                            outputStream.write((line + "\n\n").getBytes(StandardCharsets.UTF_8));
                            outputStream.flush();
                            if (line.startsWith("data: ") && !line.equals("data: [DONE]")) {
                                double chunkCost = computeCostUsd(candidateModel, line.substring(6));
                                if (chunkCost > 0) finalCost = chunkCost;
                            }
                        }
                    } finally {
                        tenantGuard.reconcileCost(tenant.getVirtualKey(), finalCost);
                    }
                };
                return new StreamResult(responseBody, target.providerName() + "/" + target.upstreamModel(), "miss", isFallback);
            } catch (Exception ignored) {
            }
        }
        tenantGuard.reconcileCost(tenant.getVirtualKey(), 0.0);
        throw new PrismApiException(HttpStatus.BAD_GATEWAY, "upstream_error", "All upstream providers failed for streaming");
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

    private <T> T executeWithRetry(java.util.concurrent.Callable<T> action) throws Exception {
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