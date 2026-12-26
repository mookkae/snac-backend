package com.ureca.snac.integration;

import com.ureca.snac.member.entity.Member;
import com.ureca.snac.money.dto.MoneyRechargeRequest;
import com.ureca.snac.money.service.MoneyService;
import com.ureca.snac.payment.port.out.PaymentGatewayPort;
import com.ureca.snac.support.IntegrationTestSupport;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import java.time.Duration;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/** 미확정 결제가 생긴 시각과 정상 최대 나이 지표 (기준 5분, 주기 5분) */
@DisplayName("미확정 결제 시각 지표 통합 테스트")
@TestPropertySource(properties = {
        "reconciliation.scheduler.cron=0 */5 * * * ?",
        "reconciliation.scheduler.stale-threshold-minutes=5",
        "reconciliation.unresolved-age.refresh-ms=200"
})
class PaymentUnresolvedAgeIntegrationTest extends IntegrationTestSupport {

    private static final String CREATED_METRIC = "payment_oldest_unresolved_created_timestamp_seconds";
    private static final String EXPECTED_MAX_METRIC = "payment_unresolved_expected_max_seconds";
    private static final Long AMOUNT = 10_000L;

    @Autowired
    private MoneyService moneyService;

    @Autowired
    private MeterRegistry meterRegistry;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    // cron이 켜져 있어 대사가 토스를 부르지 않게
    @MockitoBean
    private PaymentGatewayPort paymentGatewayPort;

    private Member member;

    @BeforeEach
    void setUp() {
        member = createMemberWithWallet("age_");
    }

    @Test
    @DisplayName("시나리오 1 : 미확정 결제 중 가장 오래된 주문서가 생긴 시각을 낸다")
    void scenario1_oldestUnresolvedCreatedAt() {
        // given : 50분 된 PENDING, 10분 된 RECONCILING
        String old = prepareOrder();
        LocalDateTime oldCreatedAt = setCreatedAt(old, 50);
        String reconciling = prepareOrder();
        setCreatedAt(reconciling, 10);
        jdbcTemplate.update("UPDATE payment SET status = 'RECONCILING' WHERE order_id = ?", reconciling);

        // when & then
        await().atMost(Duration.ofSeconds(5))
                .untilAsserted(() -> assertThat(gauge(CREATED_METRIC))
                        .isEqualTo(oldCreatedAt.atZone(ZoneId.systemDefault()).toEpochSecond()));
    }

    @Test
    @DisplayName("시나리오 2 : 확정된 결제는 세지 않는다")
    void scenario2_resolvedPaymentsNotCounted() {
        // given : 50분 된 결제가 이미 취소됨
        String canceled = prepareOrder();
        setCreatedAt(canceled, 50);
        jdbcTemplate.update("UPDATE payment SET status = 'CANCELED' WHERE order_id = ?", canceled);

        // when & then
        await().pollDelay(Duration.ofMillis(500)).atMost(Duration.ofSeconds(5))
                .untilAsserted(() -> assertThat(gauge(CREATED_METRIC)).isZero());
    }

    @Test
    @DisplayName("시나리오 3 : 정상 결제가 미확정으로 머물 수 있는 가장 긴 나이를 낸다")
    void scenario3_expectedMaxAge() {
        // 승인 마감 40분 + 기준 5분 + 주기 5분 = 50분
        assertThat(gauge(EXPECTED_MAX_METRIC)).isEqualTo(3000.0);
    }

    @Test
    @DisplayName("시나리오 4 : 정상 취소가 대기로 머물 수 있는 가장 긴 나이를 낸다")
    void scenario4_cancelExpectedMaxAge() {
        // 기준 5분 + 주기 5분 = 10분
        assertThat(gauge("payment_cancel_pending_expected_max_seconds")).isEqualTo(600.0);
    }

    private String prepareOrder() {
        return moneyService.prepareRecharge(new MoneyRechargeRequest(AMOUNT), member.getEmail()).orderId();
    }

    private LocalDateTime setCreatedAt(String orderId, int minutesAgo) {
        LocalDateTime past = LocalDateTime.now().minusMinutes(minutesAgo).truncatedTo(ChronoUnit.SECONDS);
        jdbcTemplate.update("UPDATE payment SET created_at = ?, updated_at = ? WHERE order_id = ?", past, past, orderId);
        return past;
    }

    private double gauge(String name) {
        Gauge gauge = meterRegistry.find(name).gauge();
        assertThat(gauge).as(name + " 지표").isNotNull();
        return gauge.value();
    }
}
