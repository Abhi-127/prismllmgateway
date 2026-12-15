package com.prism.prismllmgateway.service;

import com.prism.prismllmgateway.config.PrismDataLoader;
import com.prism.prismllmgateway.entity.VirtualKeyEntity;
import com.prism.prismllmgateway.exception.PrismApiException;
import com.prism.prismllmgateway.provider.ProviderAdapter;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.Locale;
import java.util.Map;

@Service
public class GatewayService {

    public record GatewayResult(int statusCode, String body, String provider, String cacheStatus, boolean fallback, String costUsd) {}

    private final PrismDataLoader dataLoader;
    private final ProviderAdapter providerAdapter;
    private final TenantGuardService tenantGuard;
    private final ObjectMapper objectMapper;

    public GatewayService(PrismDataLoader dataLoader, ProviderAdapter providerAdapter,
                          TenantGuardService tenantGuard, ObjectMapper objectMapper) {
        this.dataLoader = dataLoader;
        this.providerAdapter = providerAdapter;
        this.tenantGuard = tenantGuard;
        this.objectMapper = objectMapper;
    }

    public GatewayResult handleChatCompletion(String authHeader, Map<String, Object> requestBody) {
        String requestedModel = String.valueOf(requestBody.getOrDefault("model", ""));
        if (requestedModel.isBlank()) {
            throw new PrismApiException(HttpStatus.NOT_FOUND, "not_found_error", "Missing model name");
        }

        VirtualKeyEntity tenant = tenantGuard.authorizeAndReserve(authHeader, requestedModel);
        double actualCost = 0.0;
        try {
            String resolvedModel = resolvePrimaryModel(requestedModel);
            String providerName = resolvedModel.startsWith("beta") ? "beta" : "alpha";

            JsonNode providerNode = findProvider(providerName);
            ProviderAdapter.ProviderResponse resp = providerAdapter.chatCompletion(
                    providerName,
                    providerNode.get("base_url").asString(),
                    providerNode.get("api_key").asString(),
                    resolvedModel,
                    requestBody
            );

            actualCost = computeCostUsd(resolvedModel, resp.rawBody());
            String costStr = String.format(Locale.US, "%.8f", actualCost);
            return new GatewayResult(resp.statusCode(), resp.rawBody(), providerName + "/" + resolvedModel, "miss", false, costStr);
        } finally {
            tenantGuard.reconcileCost(tenant.getVirtualKey(), actualCost);
        }
    }

    private String resolvePrimaryModel(String aliasOrModel) {
        JsonNode aliases = dataLoader.getGatewayConfig().get("model_aliases");
        if (aliases.has(aliasOrModel) && aliases.get(aliasOrModel).has("primary")) {
            return aliases.get(aliasOrModel).get("primary").asString();
        }
        if (dataLoader.getModelPricing().has(aliasOrModel)) {
            return aliasOrModel;
        }
        throw new PrismApiException(HttpStatus.NOT_FOUND, "not_found_error", "Unknown model or alias: " + aliasOrModel);
    }

    private JsonNode findProvider(String name) {
        for (JsonNode p : dataLoader.getGatewayConfig().get("providers")) {
            if (name.equals(p.get("name").asString())) return p;
        }
        throw new PrismApiException(HttpStatus.BAD_GATEWAY, "upstream_error", "Unknown provider: " + name);
    }

    private double computeCostUsd(String model, String rawBody) {
        try {
            JsonNode root = objectMapper.readTree(rawBody);
            JsonNode usage = root.get("usage");
            JsonNode price = dataLoader.getModelPricing().get(model);
            if (usage == null || price == null) return 0.0;

            long promptTokens = usage.has("prompt_tokens") ? usage.get("prompt_tokens").asLong() : 0;
            long completionTokens = usage.has("completion_tokens") ? usage.get("completion_tokens").asLong() : 0;
            return (promptTokens / 1_000_000.0) * price.get("input_per_1m").asDouble()
                    + (completionTokens / 1_000_000.0) * price.get("output_per_1m").asDouble();
        } catch (Exception e) {
            return 0.0;
        }
    }
}