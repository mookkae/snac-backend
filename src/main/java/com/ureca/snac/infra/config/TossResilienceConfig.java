package com.ureca.snac.infra.config;

import com.ureca.snac.infra.exception.TossRetryableException;
import com.ureca.snac.payment.event.alert.TossConfirmCircuitOpenedEvent;
import io.github.resilience4j.bulkhead.Bulkhead;
import io.github.resilience4j.bulkhead.BulkheadConfig;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.circuitbreaker.CircuitBreakerConfig;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import io.github.resilience4j.micrometer.tagged.TaggedCircuitBreakerMetrics;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.client.ResourceAccessException;

import java.time.Duration;

@Configuration
@EnableConfigurationProperties(TossResilienceProperties.class)
public class TossResilienceConfig {

    @Bean
    public CircuitBreaker tossConfirmCircuitBreaker(TossResilienceProperties props,
                                                    ApplicationEventPublisher eventPublisher,
                                                    MeterRegistry meterRegistry) {
        CircuitBreakerRegistry registry = CircuitBreakerRegistry.of(CircuitBreakerConfig.custom()
                .slidingWindowType(CircuitBreakerConfig.SlidingWindowType.COUNT_BASED)
                .slidingWindowSize(props.slidingWindowSize())
                .minimumNumberOfCalls(props.minimumNumberOfCalls())
                .failureRateThreshold(props.failureRateThreshold())
                .slowCallRateThreshold(props.slowCallRateThreshold())
                .slowCallDurationThreshold(props.slowCallDuration())
                .waitDurationInOpenState(props.waitInOpen())
                // 카드 거절 같은 4xx는 손님 쪽 정상 업무라 세지 않음
                .recordExceptions(TossRetryableException.class, ResourceAccessException.class)
                .build());
        CircuitBreaker breaker = registry.circuitBreaker("tossConfirm");
        breaker.getEventPublisher().onStateTransition(event -> {
            if (event.getStateTransition().getToState() == CircuitBreaker.State.OPEN) {
                eventPublisher.publishEvent(new TossConfirmCircuitOpenedEvent());
            }
        });
        TaggedCircuitBreakerMetrics.ofCircuitBreakerRegistry(registry).bindTo(meterRegistry);
        return breaker;
    }

    @Bean
    public Bulkhead tossConfirmBulkhead(TossResilienceProperties props) {
        return Bulkhead.of("tossConfirm", BulkheadConfig.custom()
                .maxConcurrentCalls(props.maxConcurrentConfirms())
                // 기다리면 그동안 요청 스레드를 쥐어 상한의 뜻이 없어짐
                .maxWaitDuration(Duration.ZERO)
                .build());
    }
}
