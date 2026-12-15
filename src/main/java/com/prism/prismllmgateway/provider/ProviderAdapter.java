package com.prism.prismllmgateway.provider;

import java.util.Map;

public interface ProviderAdapter {
    record ProviderResponse(int statusCode, String rawBody, String providerName, String resolvedModel) {}

    ProviderResponse chatCompletion(
            String providerName,
            String baseUrl,
            String apiKey,
            String resolvedModel,
            Map<String, Object> requestBody
    );
}