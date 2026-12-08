package com.ureca.snac.infra.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.time.Duration;

/**
 * 토스 승인 차단기와 동시 상한 설정
 */
@ConfigurationProperties(prefix = "payments.toss.resilience")
public record TossResilienceProperties(
        int slidingWindowSize,
        int minimumNumberOfCalls,
        float failureRateThreshold,
        float slowCallRateThreshold,
        Duration slowCallDuration,
        Duration waitInOpen,
        int maxConcurrentConfirms
) {
}
