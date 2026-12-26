package com.ureca.snac.payment.scheduler;

import com.ureca.snac.payment.repository.PaymentRepository;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.dao.DataAccessResourceFailureException;

import java.time.Clock;
import java.time.LocalDateTime;
import java.time.ZoneId;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.BDDMockito.given;

@ExtendWith(MockitoExtension.class)
class PaymentUnresolvedAgeRefresherTest {

    private static final String CREATED_METRIC = "payment_oldest_unresolved_created_timestamp_seconds";
    private static final LocalDateTime CREATED_AT = LocalDateTime.of(2026, 12, 26, 14, 0);

    @Mock
    private PaymentRepository paymentRepository;

    private final MeterRegistry meterRegistry = new SimpleMeterRegistry();

    // 조회 전 0은 "없음"으로 읽혀 울리던 알림이 풀림
    @Test
    @DisplayName("앱이 뜬 뒤 첫 조회가 실패하면 생긴 시각을 내지 않는다")
    void exposesNothingUntilFirstQuerySucceeds() {
        // given
        PaymentUnresolvedAgeRefresher refresher = refresher();
        given(paymentRepository.findOldestCreatedAt(any()))
                .willThrow(new DataAccessResourceFailureException("DB down"));

        // when
        refresher.refresh();

        // then
        assertThat(meterRegistry.find(CREATED_METRIC).gauge()).isNull();
    }

    // 던지면 이후 갱신이 멈춤
    @Test
    @DisplayName("조회가 실패해도 예외를 던지지 않고 마지막 시각을 유지한다")
    void keepsLastTimestampWhenQueryFails() {
        // given
        PaymentUnresolvedAgeRefresher refresher = refresher();
        given(paymentRepository.findOldestCreatedAt(any()))
                .willReturn(CREATED_AT)
                .willThrow(new DataAccessResourceFailureException("DB down"));

        // when
        refresher.refresh();
        refresher.refresh();

        // then
        assertThat(meterRegistry.get(CREATED_METRIC).gauge().value())
                .isEqualTo(CREATED_AT.atZone(ZoneId.systemDefault()).toEpochSecond());
    }

    private PaymentUnresolvedAgeRefresher refresher() {
        return new PaymentUnresolvedAgeRefresher(
                paymentRepository, meterRegistry, Clock.systemDefaultZone(), 5, "0 */5 * * * ?", 5000);
    }
}
