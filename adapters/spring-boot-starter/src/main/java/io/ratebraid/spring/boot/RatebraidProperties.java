package io.ratebraid.spring.boot;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;

/** Trusted startup configuration. Disabled unless explicitly enabled. */
@ConfigurationProperties("ratebraid")
public class RatebraidProperties {

    private boolean enabled;
    private String policyLocation;
    private String secret;
    private int shardCapacity = 65_536;
    private int sketchDepth = 4;
    private int sketchWidth = 65_536;
    private Duration rotationPeriod = Duration.ofSeconds(1);
    private int maxPolicies = 32;
    private Double quotaShare;
    private Double leasedCeiling;
    private Boolean emptyStart;
    private Map<String, Long> memberWeights = new LinkedHashMap<>();
    private String memberId;
    private final Escrow escrow = new Escrow();
    private final Mvc mvc = new Mvc();

    public boolean isEnabled() {
        return enabled;
    }

    public void setEnabled(boolean enabled) {
        this.enabled = enabled;
    }

    public String getPolicyLocation() {
        return policyLocation;
    }

    public void setPolicyLocation(String policyLocation) {
        this.policyLocation = policyLocation;
    }

    public String getSecret() {
        return secret;
    }

    public void setSecret(String secret) {
        this.secret = secret;
    }

    public int getShardCapacity() {
        return shardCapacity;
    }

    public void setShardCapacity(int shardCapacity) {
        this.shardCapacity = shardCapacity;
    }

    public int getSketchDepth() {
        return sketchDepth;
    }

    public void setSketchDepth(int sketchDepth) {
        this.sketchDepth = sketchDepth;
    }

    public int getSketchWidth() {
        return sketchWidth;
    }

    public void setSketchWidth(int sketchWidth) {
        this.sketchWidth = sketchWidth;
    }

    public Duration getRotationPeriod() {
        return rotationPeriod;
    }

    public void setRotationPeriod(Duration rotationPeriod) {
        this.rotationPeriod = rotationPeriod;
    }

    public int getMaxPolicies() {
        return maxPolicies;
    }

    public void setMaxPolicies(int maxPolicies) {
        this.maxPolicies = maxPolicies;
    }

    public Double getQuotaShare() {
        return quotaShare;
    }

    public void setQuotaShare(Double quotaShare) {
        this.quotaShare = quotaShare;
    }

    public Double getLeasedCeiling() {
        return leasedCeiling;
    }

    public void setLeasedCeiling(Double leasedCeiling) {
        this.leasedCeiling = leasedCeiling;
    }

    public Boolean getEmptyStart() {
        return emptyStart;
    }

    public void setEmptyStart(Boolean emptyStart) {
        this.emptyStart = emptyStart;
    }

    public Map<String, Long> getMemberWeights() {
        return memberWeights;
    }

    public void setMemberWeights(Map<String, Long> memberWeights) {
        this.memberWeights = new LinkedHashMap<>(memberWeights);
    }

    public String getMemberId() {
        return memberId;
    }

    public void setMemberId(String memberId) {
        this.memberId = memberId;
    }

    public Escrow getEscrow() {
        return escrow;
    }

    public Mvc getMvc() {
        return mvc;
    }

    public static class Escrow {
        private int workers;
        private long reclaimTokens = 16;
        private boolean adaptive = true;
        private long minimumBurstPerWorker = 8;

        public int getWorkers() {
            return workers;
        }

        public void setWorkers(int workers) {
            this.workers = workers;
        }

        public long getReclaimTokens() {
            return reclaimTokens;
        }

        public void setReclaimTokens(long reclaimTokens) {
            this.reclaimTokens = reclaimTokens;
        }

        public boolean isAdaptive() {
            return adaptive;
        }

        public void setAdaptive(boolean adaptive) {
            this.adaptive = adaptive;
        }

        public long getMinimumBurstPerWorker() {
            return minimumBurstPerWorker;
        }

        public void setMinimumBurstPerWorker(long minimumBurstPerWorker) {
            this.minimumBurstPerWorker = minimumBurstPerWorker;
        }
    }

    public static class Mvc {
        private boolean enabled = true;
        private int order;

        public boolean isEnabled() {
            return enabled;
        }

        public void setEnabled(boolean enabled) {
            this.enabled = enabled;
        }

        public int getOrder() {
            return order;
        }

        public void setOrder(int order) {
            this.order = order;
        }
    }
}
