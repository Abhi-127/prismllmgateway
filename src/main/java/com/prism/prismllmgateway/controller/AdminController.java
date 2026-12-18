package com.prism.prismllmgateway.controller;

import com.prism.prismllmgateway.entity.RequestLogEntity;
import com.prism.prismllmgateway.repository.RequestLogRepository;
import org.springframework.data.domain.PageRequest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Instant;
import java.util.*;

@RestController
@RequestMapping("/admin")
public class AdminController {

    private final RequestLogRepository logRepository;
    private final JdbcTemplate jdbcTemplate;

    public AdminController(RequestLogRepository logRepository, JdbcTemplate jdbcTemplate) {
        this.logRepository = logRepository;
        this.jdbcTemplate = jdbcTemplate;
    }

    @GetMapping("/usage")
    public Map<String, Object> getUsage(
            @RequestParam(required = false) String key,
            @RequestParam(required = false) String from,
            @RequestParam(required = false) String to) {

        Instant fromInstant = parseInstant(from);
        Instant toInstant = parseInstant(to);

        List<RequestLogEntity> allLogs = logRepository.findAll();
        List<RequestLogEntity> filtered = new ArrayList<>();
        for (RequestLogEntity log : allLogs) {
            if (key != null && !key.isBlank() && !key.equals(log.getVirtualKey())) continue;
            if (fromInstant != null && log.getCreatedAt().isBefore(fromInstant)) continue;
            if (toInstant != null && log.getCreatedAt().isAfter(toInstant)) continue;
            filtered.add(log);
        }

        Map<String, List<RequestLogEntity>> grouped = new LinkedHashMap<>();
        for (RequestLogEntity log : filtered) {
            String k = log.getVirtualKey() != null ? log.getVirtualKey() : "anonymous";
            grouped.computeIfAbsent(k, unused -> new ArrayList<>()).add(log);
        }

        List<Object> byKey = new ArrayList<>();
        for (Map.Entry<String, List<RequestLogEntity>> entry : grouped.entrySet()) {
            Map<String, Object> row = summarize(entry.getValue());
            row.put("virtual_key", entry.getKey());
            byKey.add(row);
        }

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("summary", summarize(filtered));
        result.put("by_key", byKey);
        return result;
    }

    @GetMapping("/logs")
    public Map<String, Object> getLogs(
            @RequestParam(required = false) String key,
            @RequestParam(defaultValue = "50") int limit) {

        int safeLimit = Math.max(1, Math.min(limit, 200));
        PageRequest page = PageRequest.of(0, safeLimit);

        List<RequestLogEntity> logs = (key != null && !key.isBlank())
                ? logRepository.findByVirtualKeyOrderByCreatedAtDesc(key, page)
                : logRepository.findAllByOrderByCreatedAtDesc(page);

        List<Object> items = new ArrayList<>();
        for (RequestLogEntity log : logs) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("request_id", log.getRequestId());
            m.put("virtual_key", log.getVirtualKey());
            m.put("requested_model", log.getRequestedModel());
            m.put("resolved_provider", log.getResolvedProvider());
            m.put("resolved_model", log.getResolvedModel());
            m.put("status", log.getStatus());
            m.put("prompt_tokens", log.getPromptTokens());
            m.put("completion_tokens", log.getCompletionTokens());
            m.put("cost_usd", log.getCostUsd());
            m.put("cache", log.getCache());
            m.put("fallback", log.isFallback());
            m.put("route_reason", log.getRouteReason());
            m.put("retries", log.getRetries());
            m.put("latency_ms", log.getLatencyMs());
            m.put("created_at", log.getCreatedAt().toString());
            items.add(m);
        }

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("count", items.size());
        result.put("logs", items);
        return result;
    }

    @GetMapping("/cache/stats")
    public Map<String, Object> getCacheStats() {
        List<RequestLogEntity> allLogs = logRepository.findAll();
        long hits = 0;
        long misses = 0;
        BigDecimal nonCachedCost = BigDecimal.ZERO;
        long okNonCachedCount = 0;

        for (RequestLogEntity log : allLogs) {
            if ("cache_hit".equals(log.getStatus()) || "hit".equals(log.getCache())) {
                hits++;
            } else if ("ok".equals(log.getStatus())) {
                misses++;
                okNonCachedCount++;
                if (log.getCostUsd() != null) {
                    nonCachedCost = nonCachedCost.add(log.getCostUsd());
                }
            }
        }

        long totalLookups = hits + misses;
        double hitRate = totalLookups == 0 ? 0.0 : Math.round((hits * 10000.0) / totalLookups) / 100.0;

        BigDecimal avgCost = okNonCachedCount == 0
                ? BigDecimal.ZERO
                : nonCachedCost.divide(BigDecimal.valueOf(okNonCachedCount), 8, RoundingMode.HALF_UP);
        BigDecimal estimatedSaved = avgCost.multiply(BigDecimal.valueOf(hits)).setScale(8, RoundingMode.HALF_UP);

        long cachedEntries = 0;
        try {
            Long cnt = jdbcTemplate.queryForObject("SELECT COUNT(*) FROM semantic_cache", Long.class);
            if (cnt != null) cachedEntries = cnt;
        } catch (Exception ignored) {}

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("cached_entries", cachedEntries);
        result.put("cache_hits", hits);
        result.put("cache_misses", misses);
        result.put("hit_rate_percent", hitRate);
        result.put("estimated_cost_saved_usd", estimatedSaved);
        return result;
    }

    @GetMapping("/providers/health")
    public Map<String, Object> getProvidersHealth() {
        Instant since = Instant.now().minusSeconds(60);
        List<RequestLogEntity> recent = logRepository.findByCreatedAtAfter(since);

        Map<String, List<RequestLogEntity>> byProvider = new LinkedHashMap<>();
        byProvider.put("alpha", new ArrayList<>());
        byProvider.put("beta", new ArrayList<>());

        for (RequestLogEntity log : recent) {
            String provider = log.getResolvedProvider();
            if (provider != null && !provider.isBlank()) {
                byProvider.computeIfAbsent(provider, unused -> new ArrayList<>()).add(log);
            }
        }

        List<Object> providers = new ArrayList<>();
        for (Map.Entry<String, List<RequestLogEntity>> entry : byProvider.entrySet()) {
            List<RequestLogEntity> list = entry.getValue();
            int total = list.size();
            long errors = list.stream().filter(l -> "upstream_error".equals(l.getStatus())).count();
            double errorRate = total == 0 ? 0.0 : (double) errors / total;

            List<Long> latencies = new ArrayList<>();
            for (RequestLogEntity l : list) latencies.add(l.getLatencyMs());
            Collections.sort(latencies);
            long p95 = latencies.isEmpty() ? 0 : latencies.get((int) Math.min(latencies.size() - 1, Math.ceil(latencies.size() * 0.95) - 1));

            boolean degraded = (total > 0 && errorRate >= 0.5) || p95 > 5000;

            Map<String, Object> p = new LinkedHashMap<>();
            p.put("provider", entry.getKey());
            p.put("status", degraded ? "degraded" : "healthy");
            p.put("requests_last_60s", total);
            p.put("errors_last_60s", errors);
            p.put("error_rate", Math.round(errorRate * 1000.0) / 1000.0);
            p.put("p95_latency_ms", p95);
            providers.add(p);
        }

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("window_seconds", 60);
        result.put("providers", providers);
        return result;
    }

    private Map<String, Object> summarize(List<RequestLogEntity> logs) {
        long total = logs.size();
        long ok = 0;
        long cacheHits = 0;
        long rejected = 0;
        long promptTokens = 0;
        long completionTokens = 0;
        long totalLatency = 0;
        BigDecimal cost = BigDecimal.ZERO;

        for (RequestLogEntity l : logs) {
            if ("ok".equals(l.getStatus())) ok++;
            else if ("cache_hit".equals(l.getStatus())) cacheHits++;
            else if (l.getStatus() != null && l.getStatus().startsWith("rejected")) rejected++;

            promptTokens += l.getPromptTokens();
            completionTokens += l.getCompletionTokens();
            totalLatency += l.getLatencyMs();
            if (l.getCostUsd() != null) cost = cost.add(l.getCostUsd());
        }

        Map<String, Object> m = new LinkedHashMap<>();
        m.put("total_requests", total);
        m.put("ok_requests", ok);
        m.put("cache_hits", cacheHits);
        m.put("rejected_requests", rejected);
        m.put("prompt_tokens", promptTokens);
        m.put("completion_tokens", completionTokens);
        m.put("total_tokens", promptTokens + completionTokens);
        m.put("total_cost_usd", cost.setScale(8, RoundingMode.HALF_UP));
        m.put("avg_latency_ms", total == 0 ? 0 : totalLatency / total);
        return m;
    }

    private Instant parseInstant(String value) {
        if (value == null || value.isBlank()) return null;
        try {
            return Instant.parse(value);
        } catch (Exception e) {
            return null;
        }
    }
}