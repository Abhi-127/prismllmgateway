package com.prism.prismllmgateway.service;

import com.prism.prismllmgateway.config.PrismDataLoader;
import com.prism.prismllmgateway.provider.ProviderAdapter;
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
    private final ObjectMapper objectMapper;

    public GatewayService(PrismDataLoader dataLoader, ProviderAdapter providerAdapter, ObjectMapper objectMapper) {
        this.dataLoader = dataLoader;
        this.providerAdapter = providerAdapter;
        this.objectMapper = objectMapper;
    }

    public GatewayResult handleChatCompletion(Map<String, Object> requestBody) {
        String requestedModel = String.valueOf(requestBody.getOrDefault("model", "fast"));
        String resolvedModel = resolvePrimaryModel(requestedModel);
        String providerName = resolvedModel.startsWith("beta") ? "beta" : "alpha";

        JsonNode providerNode = findProvider(providerName);
        String baseUrl = providerNode.get("base_url").asString();
        String apiKey = providerNode.get("api_key").asString();

        ProviderAdapter.ProviderResponse resp = providerAdapter.chatCompletion(
                providerName, baseUrl, apiKey, resolvedModel, requestBody
        );

        double cost = computeCostUsd(resolvedModel, resp.rawBody());
        String costStr = String.format(Locale.US, "%.8f", cost);

        return new GatewayResult(resp.statusCode(), resp.rawBody(), providerName, "miss", false, costStr);
    }

    private String resolvePrimaryModel(String aliasOrModel) {
        JsonNode aliases = dataLoader.getGatewayConfig().get("model_aliases");
        if (aliases.has(aliasOrModel) && aliases.get(aliasOrModel).has("primary")) {
            return aliases.get(aliasOrModel).get("primary").asString();
        }
        return aliasOrModel;
    }

    private JsonNode findProvider(String name) {
        for (JsonNode p : dataLoader.getGatewayConfig().get("providers")) {
            if (name.equals(p.get("name").asString())) {
                return p;
            }
        }
        throw new IllegalArgumentException("Unknown provider: " + name);
    }

    private double computeCostUsd(String model, String rawBody) {
        try {
            JsonNode root = objectMapper.readTree(rawBody);
            JsonNode usage = root.get("usage");
            JsonNode price = dataLoader.getModelPricing().get(model);
            if (usage == null || price == null) return 0.0;

            long promptTokens = usage.has("prompt_tokens") ? usage.get("prompt_tokens").asLong() : 0;
            long completionTokens = usage.has("completion_tokens") ? usage.get("completion_tokens").asLong() : 0;
            double inputPer1m = price.get("input_per_1m").asDouble();
            double outputPer1m = price.get("output_per_1m").asDouble();

            return (promptTokens / 1_000_000.0) * inputPer1m + (completionTokens / 1_000_000.0) * outputPer1m;
        } catch (Exception e) {
            return 0.0;
        }
    }
}