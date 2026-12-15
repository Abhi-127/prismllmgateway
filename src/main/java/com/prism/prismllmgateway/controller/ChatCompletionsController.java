package com.prism.prismllmgateway.controller;

import com.prism.prismllmgateway.service.GatewayService;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.Map;

@RestController
public class ChatCompletionsController {

    private final GatewayService gatewayService;

    public ChatCompletionsController(GatewayService gatewayService) {
        this.gatewayService = gatewayService;
    }

    @GetMapping("/health")
    public Map<String, String> health() {
        return Map.of("status", "ok");
    }

    @PostMapping(value = "/v1/chat/completions", produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<String> chatCompletions(
            @RequestHeader(value = "Authorization", required = false) String authHeader,
            @RequestBody Map<String, Object> body
    ) {
        GatewayService.GatewayResult result = gatewayService.handleChatCompletion(authHeader, body);

        return ResponseEntity.status(result.statusCode())
                .header("x-prism-provider", result.provider())
                .header("x-prism-cache", result.cacheStatus())
                .header("x-prism-fallback", String.valueOf(result.fallback()))
                .header("x-prism-cost-usd", result.costUsd())
                .body(result.body());
    }
}