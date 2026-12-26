package com.ureca.snac.integration;

import com.ureca.snac.infra.fixture.TossResponseFixture;
import com.ureca.snac.member.entity.Member;
import com.ureca.snac.payment.entity.Payment;
import com.ureca.snac.payment.entity.PaymentMethod;
import com.ureca.snac.payment.entity.PaymentStatus;
import com.ureca.snac.payment.port.out.PaymentGatewayPort;
import com.ureca.snac.payment.port.out.exception.GatewayNotCancelableException;
import com.ureca.snac.payment.port.out.exception.GatewayTransientException;
import com.ureca.snac.payment.scheduler.PaymentReconciliationScheduler;
import com.ureca.snac.payment.service.PaymentService;
import com.ureca.snac.support.IntegrationTestSupport;
import com.ureca.snac.support.fixture.PaymentFixture;
import com.ureca.snac.wallet.entity.Wallet;
import com.ureca.snac.wallet.service.WalletService;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.doThrow;

/** 취소 대기 결제의 취소 요청 시각 지표 (기준 0분) */
@DisplayName("취소 대기 결제 시각 지표 통합 테스트")
@TestPropertySource(properties = {
        "reconciliation.scheduler.cron=-",
        "reconciliation.scheduler.stale-threshold-minutes=0",
        "reconciliation.unresolved-age.refresh-ms=200"
})
class PaymentCancelWaitAgeIntegrationTest extends IntegrationTestSupport {

    private static final String REQUESTED_METRIC = "payment_oldest_cancel_requested_timestamp_seconds";
    private static final Long AMOUNT = 10_000L;

    @Autowired
    private PaymentService paymentService;

    @Autowired
    private PaymentReconciliationScheduler scheduler;

    @Autowired
    private MeterRegistry meterRegistry;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @MockitoBean
    private PaymentGatewayPort paymentGatewayPort;

    @MockitoSpyBean
    private WalletService walletService;

    private Member member;

    @BeforeEach
    void setUp() {
        member = createMemberWithWallet("cancel_age_");
    }

    @ParameterizedTest(name = "끝내지 못하는 이유 : {0}")
    @EnumSource(Stuck.class)
    @DisplayName("대사가 끝내지 못한 취소 대기 결제는 결제 시각이 아니라 취소를 요청한 시각을 낸다")
    void exposesCancelRequestedAt(Stuck stuck) {
        // given : 50분 전 충전
        Payment payment = saveChargedPayment();
        jdbcTemplate.update("UPDATE payment SET created_at = ? WHERE payment_id = ?",
                LocalDateTime.now().minusMinutes(50), payment.getId());
        stuck.arrange(paymentGatewayPort, walletService, payment);

        // given : 토스 취소 결과 모름
        long before = Instant.now().getEpochSecond();
        assertThat(paymentService.cancelPayment(payment.getPaymentKey(), "고객 요청", member.getEmail()).processing())
                .isTrue();
        long after = Instant.now().getEpochSecond();

        // when : 대사 세 번
        for (int i = 0; i < 3; i++) {
            scheduler.reconcileStalePayments();
        }

        // then : 동결 그대로
        assertThat(paymentRepository.findById(payment.getId()).orElseThrow().getStatus())
                .isNotIn(PaymentStatus.CANCELED, PaymentStatus.SUCCESS);
        Wallet wallet = walletRepository.findByMemberId(member.getId()).orElseThrow();
        assertThat(wallet.getMoneyBalance()).isZero();
        assertThat(wallet.getMoneyOwned() - wallet.getMoneyBalance()).isEqualTo(AMOUNT);
        // then : 방금 요청한 시각
        await().atMost(Duration.ofSeconds(5))
                .untilAsserted(() -> assertThat(gauge()).isBetween((double) before, (double) after));
    }

    // 머니 1만이 있는 결제
    private Payment saveChargedPayment() {
        String orderId = "snac_order_" + System.nanoTime();
        Payment saved = paymentRepository.save(PaymentFixture.builder()
                .member(member).orderId(orderId).amount(AMOUNT)
                .status(PaymentStatus.SUCCESS).method(PaymentMethod.CARD)
                .paymentKey("pk_" + orderId).paidAt(OffsetDateTime.now())
                .build());
        Wallet wallet = walletRepository.findByMemberId(member.getId()).orElseThrow();
        wallet.depositMoney(AMOUNT);
        walletRepository.save(wallet);
        return saved;
    }

    private double gauge() {
        Gauge gauge = meterRegistry.find(REQUESTED_METRIC).gauge();
        assertThat(gauge).as(REQUESTED_METRIC + " 지표").isNotNull();
        return gauge.value();
    }

    enum Stuck {
        토스_조회_계속_일시_오류 {
            @Override
            void arrange(PaymentGatewayPort port, WalletService walletService, Payment payment) {
                givenCancelAlwaysUnknown(port);
                given(port.inquirePayment(payment.getPaymentKey()))
                        .willThrow(new GatewayTransientException(new RuntimeException("timeout")));
            }
        },
        토스_취소_계속_일시_오류 {
            @Override
            void arrange(PaymentGatewayPort port, WalletService walletService, Payment payment) {
                givenCancelAlwaysUnknown(port);
                givenTossStatus(port, payment, "DONE");
            }
        },
        토스_계속_진행_중 {
            @Override
            void arrange(PaymentGatewayPort port, WalletService walletService, Payment payment) {
                givenCancelAlwaysUnknown(port);
                givenTossStatus(port, payment, "IN_PROGRESS");
            }
        },
        토스_거절_뒤_해제_계속_실패 {
            @Override
            void arrange(PaymentGatewayPort port, WalletService walletService, Payment payment) {
                // 요청은 결과 모름, 대사는 거절
                given(port.cancelPaymentByUser(anyString(), anyString()))
                        .willThrow(new GatewayTransientException(new RuntimeException("timeout")));
                given(port.cancelPaymentAttempt(anyString(), anyString(), anyString()))
                        .willThrow(new GatewayNotCancelableException());
                givenTossStatus(port, payment, "DONE");
                doThrow(new DataAccessResourceFailureException("해제 DB 실패"))
                        .when(walletService).unfreezeMoney(anyLong(), anyLong());
            }
        };

        abstract void arrange(PaymentGatewayPort port, WalletService walletService, Payment payment);

        private static void givenCancelAlwaysUnknown(PaymentGatewayPort port) {
            given(port.cancelPaymentByUser(anyString(), anyString()))
                    .willThrow(new GatewayTransientException(new RuntimeException("timeout")));
            given(port.cancelPaymentAttempt(anyString(), anyString(), anyString()))
                    .willThrow(new GatewayTransientException(new RuntimeException("timeout")));
        }

        private static void givenTossStatus(PaymentGatewayPort port, Payment payment, String status) {
            given(port.inquirePayment(payment.getPaymentKey()))
                    .willReturn(TossResponseFixture.createInquiryResult(payment.getPaymentKey(), payment.getOrderId(), status));
        }
    }
}
