package com.prism.prismllmgateway.provider;

import org.springframework.stereotype.Component;
import tools.jackson.databind.ObjectMapper;

import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.HashMap;
import java.util.Map;

@Component
public class OpenAiCompatibleProviderAdapter implements ProviderAdapter {

    private final ObjectMapper objectMapper;
    private final HttpClient httpClient;

    public OpenAiCompatibleProviderAdapter(ObjectMapper objectMapper) {
        this.objectMapper = objectMapper;
        this.httpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(5))
                .build();
    }

    @Override
    public ProviderResponse chatCompletion(
            String providerName, String baseUrl, String apiKey, String resolvedModel, Map<String, Object> requestBody
    ) {
        try {
            Map<String, Object> upstreamBody = new HashMap<>(requestBody);
            upstreamBody.put("model", resolvedModel);
            upstreamBody.put("stream", false);

            HttpRequest request = HttpRequest.newBuilder()
                    .uri(URI.create(baseUrl + "/chat/completions"))
                    .timeout(Duration.ofSeconds(15))
                    .header("Content-Type", "application/json")
                    .header("Authorization", "Bearer " + apiKey)
                    .POST(HttpRequest.BodyPublishers.ofString(objectMapper.writeValueAsString(upstreamBody)))
                    .build();

            HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
            return new ProviderResponse(response.statusCode(), response.body(), providerName, resolvedModel);
        } catch (Exception e) {
            throw new RuntimeException("Upstream call failed for " + providerName, e);
        }
    }

    @Override
    public InputStream streamChatCompletion(
            String providerName, String baseUrl, String apiKey, String resolvedModel, Map<String, Object> requestBody
    ) {
        try {
            Map<String, Object> upstreamBody = new HashMap<>(requestBody);
            upstreamBody.put("model", resolvedModel);
            upstreamBody.put("stream", true);
            upstreamBody.put("stream_options", Map.of("include_usage", true));

            HttpRequest request = HttpRequest.newBuilder()
                    .uri(URI.create(baseUrl + "/chat/completions"))
                    .timeout(Duration.ofSeconds(30))
                    .header("Content-Type", "application/json")
                    .header("Authorization", "Bearer " + apiKey)
                    .POST(HttpRequest.BodyPublishers.ofString(objectMapper.writeValueAsString(upstreamBody)))
                    .build();

            HttpResponse<InputStream> response = httpClient.send(request, HttpResponse.BodyHandlers.ofInputStream());
            if (response.statusCode() >= 400) {
                response.body().close();
                throw new RuntimeException("Upstream HTTP " + response.statusCode());
            }
            return response.body();
        } catch (Exception e) {
            throw new RuntimeException("Upstream stream failed for " + providerName, e);
        }
    }
}