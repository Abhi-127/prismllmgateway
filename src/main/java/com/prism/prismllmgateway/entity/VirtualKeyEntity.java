package com.prism.prismllmgateway.entity;

import jakarta.persistence.*;

@Entity
@Table(name = "virtual_keys")
public class VirtualKeyEntity {

    @Id
    @Column(name = "virtual_key", length = 128)
    private String virtualKey;

    private String team;
    private double monthlyBudgetUsd;
    private double spentUsd;
    private int requestsPerMinute;
    private int tokensPerMinute;
    private String modelAllowlist; // comma-separated, e.g. "fast,smart,auto"
    private boolean cacheEnabled;
    private double similarityThreshold;

    public VirtualKeyEntity() {}

    public String getVirtualKey() { return virtualKey; }
    public void setVirtualKey(String virtualKey) { this.virtualKey = virtualKey; }
    public String getTeam() { return team; }
    public void setTeam(String team) { this.team = team; }
    public double getMonthlyBudgetUsd() { return monthlyBudgetUsd; }
    public void setMonthlyBudgetUsd(double monthlyBudgetUsd) { this.monthlyBudgetUsd = monthlyBudgetUsd; }
    public double getSpentUsd() { return spentUsd; }
    public void setSpentUsd(double spentUsd) { this.spentUsd = spentUsd; }
    public int getRequestsPerMinute() { return requestsPerMinute; }
    public void setRequestsPerMinute(int requestsPerMinute) { this.requestsPerMinute = requestsPerMinute; }
    public int getTokensPerMinute() { return tokensPerMinute; }
    public void setTokensPerMinute(int tokensPerMinute) { this.tokensPerMinute = tokensPerMinute; }
    public String getModelAllowlist() { return modelAllowlist; }
    public void setModelAllowlist(String modelAllowlist) { this.modelAllowlist = modelAllowlist; }
    public boolean isCacheEnabled() { return cacheEnabled; }
    public void setCacheEnabled(boolean cacheEnabled) { this.cacheEnabled = cacheEnabled; }
    public double getSimilarityThreshold() { return similarityThreshold; }
    public void setSimilarityThreshold(double similarityThreshold) { this.similarityThreshold = similarityThreshold; }
}
