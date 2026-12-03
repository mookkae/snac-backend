package com.ureca.snac.config;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.ZoneId;
import java.util.TimeZone;

import static org.assertj.core.api.Assertions.assertThat;

class ClockConfigTest {

    private final TimeZone original = TimeZone.getDefault();

    @AfterEach
    void restore() {
        TimeZone.setDefault(original);
    }

    // createdAt과 LocalDateTime.now()가 JVM 시간대라 시계도 같아야 견줄 수 있다
    @Test
    @DisplayName("시계는 JVM 기본 시간대를 따른다")
    void followsJvmDefaultZone() {
        // given
        TimeZone.setDefault(TimeZone.getTimeZone("UTC"));

        // when & then
        assertThat(new ClockConfig().clock().getZone()).isEqualTo(ZoneId.of("UTC"));
    }
}
