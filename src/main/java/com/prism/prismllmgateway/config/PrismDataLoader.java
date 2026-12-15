package com.prism.prismllmgateway.config;

import jakarta.annotation.PostConstruct;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.nio.file.Files;
import java.nio.file.Path;

@Component
public class PrismDataLoader {

    private final ObjectMapper objectMapper;
    private JsonNode modelPricing;
    private JsonNode seedKeys;
    private JsonNode gatewayConfig;

    public PrismDataLoader(ObjectMapper objectMapper) {
        this.objectMapper = objectMapper;
    }

    @PostConstruct
    public void loadAll() {
        try {
            this.modelPricing = objectMapper.readTree(Files.readString(Path.of("data/model_pricing.json")));
            this.seedKeys = objectMapper.readTree(Files.readString(Path.of("data/seed_keys.json")));
            this.gatewayConfig = objectMapper.readTree(Files.readString(Path.of("data/gateway_config.sample.json")));
            System.out.println("Loaded Prism data: pricing, seed_keys, gateway_config");
        } catch (Exception e) {
            throw new RuntimeException("Failed to load Prism data files from data/", e);
        }
    }

    public JsonNode getModelPricing() { return modelPricing; }
    public JsonNode getSeedKeys() { return seedKeys; }
    public JsonNode getGatewayConfig() { return gatewayConfig; }
}