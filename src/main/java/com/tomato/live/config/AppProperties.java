package com.tomato.live.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties(prefix = "tomato")
public record AppProperties(
        String jwtSecret,
        int jwtExpiryHours,
        boolean evalHooksEnabled,
        String paymentWebhookSecret,
        long webhookToleranceSeconds,
        int offerTimeoutSeconds,
        int riderOfflineSeconds,
        int dispatchMaxRadiusM,
        String geminiApiKey,
        String geminiModel,
        String geminiFallbackModel,
        boolean rateLimitEnabled,
        boolean pubsubEnabled,
        boolean batchingEnabled,
        boolean surgeEnabled,
        String corsOrigins
) {
}
