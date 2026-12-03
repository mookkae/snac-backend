package com.ureca.snac.payment.scheduler;

import com.ureca.snac.payment.repository.PaymentRepository;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.dao.DataAccessResourceFailureException;

import java.time.Clock;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.BDDMockito.given;

@ExtendWith(MockitoExtension.class)
class PaymentUnresolvedAgeRefresherTest {

    @Mock
    private PaymentRepository paymentRepository;

    // 예외가 밖으로 나가면 갱신이 멈춰 알림이 끝없이 울린다
    @Test
    @DisplayName("조회가 실패해도 예외를 밖으로 던지지 않는다")
    void refreshSwallowsQueryFailure() {
        // given
        PaymentUnresolvedAgeRefresher refresher = refresher("0 */5 * * * ?");
        given(paymentRepository.findOldestCreatedAt(any()))
                .willThrow(new DataAccessResourceFailureException("DB down"));

        // when & then
        assertThatCode(refresher::refresh).doesNotThrowAnyException();
    }

    private PaymentUnresolvedAgeRefresher refresher(String cron) {
        return new PaymentUnresolvedAgeRefresher(
                paymentRepository, new SimpleMeterRegistry(), Clock.systemDefaultZone(), 5, cron, 5000);
    }
}
