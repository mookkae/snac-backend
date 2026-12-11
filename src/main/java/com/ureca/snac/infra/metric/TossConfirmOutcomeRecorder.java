package com.ureca.snac.infra.metric;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * 충전 승인 주문마다 최종 결과를 한 번 셈
 */
@Component
public class TossConfirmOutcomeRecorder {

    private final MeterRegistry meterRegistry;
    private final int maxAttempts;

    public TossConfirmOutcomeRecorder(MeterRegistry meterRegistry,
                                      @Value("${retry.toss.max-attempts}") int maxAttempts) {
        this.meterRegistry = meterRegistry;
        this.maxAttempts = maxAttempts;
    }

    public void record(TossConfirmOutcome outcome, int attempt) {
        // 재시도가 남은 실패는 아직 주문의 결과가 아님
        if (outcome.retryable() && attempt < maxAttempts) {
            return;
        }
        Counter.builder("toss_confirm_outcome_total")
                .tag("outcome", outcome.kind().label())
                .tag("code", outcome.code())
                .register(meterRegistry)
                .increment();
    }
}
