package com.tomato.live.common;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.util.List;

@ConfigurationProperties(prefix = "app")
public record AppProperties(
        Jwt jwt,
        Admin admin,
        Eval eval,
        Payments payments,
        Dispatch dispatch,
        Location location,
        Eta eta,
        Support support,
        RateLimit ratelimit) {

    public record Jwt(String secret, int ttlHours) {}
    public record Admin(String email, String password) {}
    public record Eval(boolean hooksEnabled) {}
    public record Payments(String webhookSecret, long toleranceSeconds, boolean autoAcceptOnPayment) {}
    public record Dispatch(int offerTimeoutSeconds, List<Integer> radiiMeters, long retryDelayMs,
                           long workerPollMs, int workerBatch, double surgeThreshold, boolean batchingEnabled,
                           int maxWaitMinutes) {}
    public record Location(int offlineAfterSeconds) {}
    public record Eta(double roadFactor, double defaultSpeedMps, int handoverSeconds) {}
    public record Support(String geminiApiKey, String geminiModel, String geminiBaseUrl, int promisedMinutes) {}
    public record RateLimit(boolean enabled, int ordersPerMinute, int supportPerMinute, int locationPerMinute) {}
}
