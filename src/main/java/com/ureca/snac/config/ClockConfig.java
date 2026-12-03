package com.ureca.snac.config;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.time.Clock;

@Configuration
public class ClockConfig {

    // createdAt(JPA 감사)과 LocalDateTime.now()와 같은 JVM 기본 시간대. 배포 이미지는 TZ=Asia/Seoul
    @Bean
    public Clock clock() {
        return Clock.systemDefaultZone();
    }
}