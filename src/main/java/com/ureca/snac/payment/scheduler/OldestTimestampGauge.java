package com.ureca.snac.payment.scheduler;

import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;

import java.time.LocalDateTime;
import java.time.ZoneId;

/** 가장 오래된 건의 시각(초) 지표. 없으면 0(빼면 알림 규칙이 끝난 건의 시각을 계속 씀) */
class OldestTimestampGauge {

    private final String name;
    private final String description;
    private final MeterRegistry meterRegistry;
    private final ZoneId zone;
    private volatile double epochSeconds;
    private boolean registered;

    OldestTimestampGauge(String name, String description, MeterRegistry meterRegistry, ZoneId zone) {
        this.name = name;
        this.description = description;
        this.meterRegistry = meterRegistry;
        this.zone = zone;
    }

    void update(LocalDateTime oldest) {
        epochSeconds = oldest == null ? 0 : oldest.atZone(zone).toEpochSecond();
        registerOnce();
    }

    // 조회 전 0은 "없음"으로 읽혀 울리던 알림이 풀림
    private void registerOnce() {
        if (registered) {
            return;
        }
        Gauge.builder(name, this, gauge -> gauge.epochSeconds)
                .description(description)
                .register(meterRegistry);
        registered = true;
    }
}
