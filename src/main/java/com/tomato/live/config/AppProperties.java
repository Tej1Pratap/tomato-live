package com.tomato.live.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties(prefix = "tomato")
public record AppProperties(
        String jwtSecret,
        long jwtExpireMinutes,
        String paymentWebhookSecret,
        long webhookToleranceSeconds,
        boolean enableEvalHooks,
        int dispatchWorkers,
        long offerTimeoutSeconds,
        long offerSweepIntervalMs,
        long riderOfflineSeconds,
        long riderSweepIntervalMs,
        long locationFlushIntervalMs,
        double dispatchInitialRadiusKm,
        double dispatchMaxRadiusKm,
        double batchPickupRadiusKm,
        double batchDropoffRadiusKm,
        boolean rateLimitEnabled,
        int rateLimitRequestsPerMinute,
        int rateLimitLocationPerMinute,
        long sseHeartbeatIntervalMs,
        String openaiApiKey,
        String geminiApiKey
) {
}
