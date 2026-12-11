package com.ureca.snac.infra.metric;

import com.ureca.snac.infra.exception.TossFailure;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;

import static org.assertj.core.api.Assertions.assertThat;

class TossConfirmOutcomeRecorderTest {

    private static final int MAX_ATTEMPTS = 3;

    private SimpleMeterRegistry registry;
    private TossConfirmOutcomeRecorder recorder;

    @BeforeEach
    void setUp() {
        registry = new SimpleMeterRegistry();
        recorder = new TossConfirmOutcomeRecorder(registry, MAX_ATTEMPTS);
    }

    @Test
    @DisplayName("재시도가 남은 실패는 아직 주문의 결과가 아니라 세지 않는다")
    void doesNotCountFailureWithRetriesLeft() {
        // given
        TossConfirmOutcome outcome = TossConfirmOutcome.failed(
                TossFailure.of(HttpStatus.INTERNAL_SERVER_ERROR, "FAILED_INTERNAL_SYSTEM_PROCESSING"));

        // when : 3번 중 2번째 시도
        recorder.record(outcome, 2);

        // then
        assertThat(registry.find("toss_confirm_outcome_total").counters()).isEmpty();
    }

    @Test
    @DisplayName("마지막 시도의 결제사 쪽 오류는 코드와 함께 provider_error로 한 번 센다")
    void countsProviderErrorOnLastAttempt() {
        // given
        TossConfirmOutcome outcome = TossConfirmOutcome.failed(
                TossFailure.of(HttpStatus.BAD_REQUEST, "CARD_PROCESSING_ERROR"));

        // when
        recorder.record(outcome, MAX_ATTEMPTS);

        // then
        Counter counter = registry.find("toss_confirm_outcome_total")
                .tags("outcome", "provider_error", "code", "CARD_PROCESSING_ERROR").counter();
        assertThat(counter).isNotNull();
        assertThat(counter.count()).isEqualTo(1.0);
    }

    @Test
    @DisplayName("재시도가 끝난 손님 쪽 실패(목록 밖 403)는 declined로 센다")
    void countsCustomerSideFailureAsDeclined() {
        // given : NOT_AVAILABLE_BANK는 목록 밖이라 재시도되고 끝까지 같은 403
        TossConfirmOutcome outcome = TossConfirmOutcome.failed(
                TossFailure.of(HttpStatus.FORBIDDEN, "NOT_AVAILABLE_BANK"));

        // when
        recorder.record(outcome, MAX_ATTEMPTS);

        // then
        assertThat(registry.find("toss_confirm_outcome_total").tags("outcome", "declined").counter()).isNotNull();
        assertThat(registry.find("toss_confirm_outcome_total").tags("outcome", "provider_error").counters()).isEmpty();
    }
}
