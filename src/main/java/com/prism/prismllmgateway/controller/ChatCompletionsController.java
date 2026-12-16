package com.prism.prismllmgateway.controller;

import com.prism.prismllmgateway.service.GatewayService;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.servlet.mvc.method.annotation.StreamingResponseBody;

import java.nio.charset.StandardCharsets;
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

    @PostMapping("/v1/chat/completions")
    public ResponseEntity<StreamingResponseBody> chatCompletions(
            @RequestHeader(value = "Authorization", required = false) String authHeader,
            @RequestBody Map<String, Object> body
    ) {
        boolean isStream = Boolean.TRUE.equals(body.get("stream"));
        if (isStream) {
            GatewayService.StreamResult streamResult = gatewayService.handleStreamingChatCompletion(authHeader, body);
            return ResponseEntity.ok()
                    .contentType(MediaType.TEXT_EVENT_STREAM)
                    .header("x-prism-provider", streamResult.provider())
                    .header("x-prism-cache", streamResult.cacheStatus())
                    .header("x-prism-fallback", String.valueOf(streamResult.fallback()))
                    .body(streamResult.body());
        }

        GatewayService.GatewayResult result = gatewayService.handleChatCompletion(authHeader, body);
        StreamingResponseBody jsonBody = outputStream -> {
            outputStream.write(result.body().getBytes(StandardCharsets.UTF_8));
            outputStream.flush();
        };

        return ResponseEntity.status(result.statusCode())
                .contentType(MediaType.APPLICATION_JSON)
                .header("x-prism-provider", result.provider())
                .header("x-prism-cache", result.cacheStatus())
                .header("x-prism-fallback", String.valueOf(result.fallback()))
                .header("x-prism-cost-usd", result.costUsd())
                .body(jsonBody);
    }
}