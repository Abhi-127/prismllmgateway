package com.prism.prismllmgateway.service;

import org.springframework.stereotype.Service;

import java.util.List;
import java.util.Locale;

@Service
public class PromptDifficultyRouter {

    public record RoutingDecision(String tier, String reason) {}

    private static final List<String> HARD_SIGNALS = List.of(
            "prove ", "prove or disprove", "disprove", "irrational", "theorem",
            "estimate how many", "show your reasoning", "plausible mechanisms",
            "design a ", "trade-offs", "tradeoffs", "compare ", "recommend ",
            "justification", "algorithm", "o(n", "o(log", "longest palindromic",
            "consistency guarantees", "quorum", "network partition", "anomaly",
            "distributed system", "p99", "p95", "migration plan", "zero-downtime",
            "roll back", "rollback", "most likely causes", "how you would confirm",
            "event sourcing", "proration", "architecture", "scalability"
    );

    private static final List<String> EASY_SIGNALS = List.of(
            "capital of", "convert ", "translate ", "one-line", "what does ",
            "extract the ", "rewrite the following", "divisible by",
            "who is on call", "what is the timestamp"
    );

    public RoutingDecision classify(String prompt) {
        if (prompt == null || prompt.isBlank()) {
            return new RoutingDecision("fast", "empty prompt");
        }
        String lower = prompt.toLowerCase(Locale.ROOT);

        int hardScore = 0;
        String matchedHard = "";
        for (String signal : HARD_SIGNALS) {
            if (lower.contains(signal)) {
                hardScore += 2;
                if (matchedHard.isEmpty()) matchedHard = signal.trim();
            }
        }

        int easyScore = 0;
        String matchedEasy = "";
        for (String signal : EASY_SIGNALS) {
            if (lower.contains(signal)) {
                easyScore += 2;
                if (matchedEasy.isEmpty()) matchedEasy = signal.trim();
            }
        }

        if (hardScore > 0 && hardScore >= easyScore) {
            return new RoutingDecision("smart", "complex signal: " + matchedHard);
        }
        if (easyScore > 0) {
            return new RoutingDecision("fast", "simple signal: " + matchedEasy);
        }
        return new RoutingDecision("fast", "default simple tier");
    }
}