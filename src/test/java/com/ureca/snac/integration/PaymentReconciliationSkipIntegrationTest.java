package com.ureca.snac.integration;

import com.ureca.snac.common.BaseCode;
import com.ureca.snac.common.exception.ExternalApiException;
import com.ureca.snac.infra.fixture.TossResponseFixture;
import com.ureca.snac.member.entity.Member;
import com.ureca.snac.money.dto.MoneyRechargeRequest;
import com.ureca.snac.money.service.MoneyService;
import com.ureca.snac.payment.entity.Payment;
import com.ureca.snac.payment.entity.PaymentMethod;
import com.ureca.snac.payment.entity.PaymentStatus;
import com.ureca.snac.payment.exception.PaymentNotFoundException;
import com.ureca.snac.payment.port.out.PaymentGatewayPort;
import com.ureca.snac.payment.port.out.dto.PaymentCancelResult;
import com.ureca.snac.payment.port.out.exception.GatewayTransientException;
import com.ureca.snac.payment.scheduler.PaymentReconciliationScheduler;
import com.ureca.snac.payment.service.PaymentService;
import com.ureca.snac.support.IntegrationTestSupport;
import com.ureca.snac.support.fixture.PaymentFixture;
import com.ureca.snac.wallet.entity.Wallet;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

/**
 * 대사가 아직 확정하지 않고 건너뛰는 결제 (기준 0분, 배치 2)
 * <p>
 * 1. 토스에 기록이 없어도 주문서를 만든 지 30분 전이면 취소하지 않고, 뒤늦은 승인이 성공한다
 * 2. 토스에 기록이 없고 주문서를 만든 지 30분이 지났으면 취소한다
 * 3. 건너뛴 행이 배치를 채워도 다음 대사에서 결과 모름 결제가 환불된다
 * 4. 건너뛴 취소 대기 결제가 배치를 채워도 다음 대사에서 결과 모름 결제와 다른 취소 대기 결제가 끝난다
 */
@DisplayName("대사가 건너뛰는 결제 통합 테스트")
@TestPropertySource(properties = {
        "reconciliation.scheduler.cron=-",
        "reconciliation.scheduler.stale-threshold-minutes=0",
        "reconciliation.scheduler.batch-size=2"
})
class PaymentReconciliationSkipIntegrationTest extends IntegrationTestSupport {

    private static final Long AMOUNT = 10_000L;

    @Autowired
    private MoneyService moneyService;

    @Autowired
    private PaymentReconciliationScheduler scheduler;

    @Autowired
    private PaymentService paymentService;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @MockitoBean
    private PaymentGatewayPort paymentGatewayPort;

    private Member member;

    @BeforeEach
    void setUp() {
        member = createMemberWithWallet("skip_");
    }

    @Test
    @DisplayName("시나리오 1 : 토스에 기록이 없어도 주문서를 만든 지 30분 전이면 취소하지 않고, 뒤늦은 승인이 성공한다")
    void scenario1_notFoundWithin30MinutesKeepsOrderAlive() {
        // given : 사용자는 아직 결제창에 있다(토스 기록 없음)
        String orderId = prepareOrder();
        String paymentKey = "pk_" + orderId;
        given(paymentGatewayPort.inquirePaymentByOrderId(orderId)).willThrow(new PaymentNotFoundException());
        given(paymentGatewayPort.confirmPayment(anyString(), anyString(), anyLong()))
                .willReturn(TossResponseFixture.createConfirmResult(paymentKey));

        // when : 대사가 돈 뒤 사용자가 인증을 마치고 승인 요청
        scheduler.reconcileStalePayments();
        Payment afterReconcile = paymentRepository.findByOrderId(orderId).orElseThrow();
        moneyService.processRechargeSuccess(paymentKey, orderId, AMOUNT, member.getEmail());

        // then
        assertThat(afterReconcile.getStatus()).isEqualTo(PaymentStatus.PENDING);
        assertThat(paymentRepository.findByOrderId(orderId).orElseThrow().getStatus()).isEqualTo(PaymentStatus.SUCCESS);
        assertThat(balance()).isEqualTo(AMOUNT);
    }

    @Test
    @DisplayName("시나리오 2 : 토스에 기록이 없고 주문서를 만든 지 30분이 지났으면 취소한다")
    void scenario2_notFoundAfter30MinutesCancels() {
        // given
        String orderId = prepareOrder();
        age(orderId, 31);
        given(paymentGatewayPort.inquirePaymentByOrderId(orderId)).willThrow(new PaymentNotFoundException());

        // when
        scheduler.reconcileStalePayments();

        // then : 토스 기록이 없으니 환불 없이 로컬만 취소
        assertThat(paymentRepository.findByOrderId(orderId).orElseThrow().getStatus()).isEqualTo(PaymentStatus.CANCELED);
        verify(paymentGatewayPort, never()).cancelPayment(anyString(), anyString());
    }

    @ParameterizedTest(name = "건너뛰는 이유 : {0}")
    @EnumSource(SkipReason.class)
    @DisplayName("시나리오 3 : 건너뛴 행이 배치를 채워도 다음 대사에서 결과 모름 결제가 환불된다")
    void scenario3_skippedRowsDoNotStarveUnknownPayment(SkipReason reason) {
        // given : 건너뛸 주문 2개(배치 크기)가 결과 모름 결제보다 오래됐다
        List<String> skipped = List.of(prepareOrder(), prepareOrder());
        skipped.forEach(orderId -> age(orderId, 20));
        // given : 결과 모름 결제는 토스상 승인됨
        String unknown = prepareOrder();
        age(unknown, 10);
        String unknownKey = "pk_" + unknown;

        given(paymentGatewayPort.inquirePaymentByOrderId(anyString())).willAnswer(inv -> {
            String orderId = inv.getArgument(0);
            if (orderId.equals(unknown)) {
                return TossResponseFixture.createInquiryResult(unknownKey, orderId, "DONE");
            }
            return reason.answer(orderId);
        });
        given(paymentGatewayPort.cancelPayment(anyString(), anyString()))
                .willReturn(new PaymentCancelResult(unknownKey, AMOUNT, OffsetDateTime.now(), "대사"));

        // when
        scheduler.reconcileStalePayments();
        scheduler.reconcileStalePayments();

        // then
        verify(paymentGatewayPort).cancelPayment(eq(unknownKey), anyString());
        assertThat(paymentRepository.findByOrderId(unknown).orElseThrow().getStatus()).isEqualTo(PaymentStatus.CANCELED);
        skipped.forEach(orderId -> assertThat(paymentRepository.findByOrderId(orderId).orElseThrow().getStatus())
                .isEqualTo(PaymentStatus.PENDING));
    }

    enum SkipReason {
        토스_진행_중 {
            @Override
            Object answer(String orderId) {
                return TossResponseFixture.createInquiryResult("pk_" + orderId, orderId, "IN_PROGRESS");
            }
        },
        토스_조회_오류 {
            @Override
            Object answer(String orderId) {
                throw new GatewayTransientException(new RuntimeException("timeout"));
            }
        },
        토스_기록_없음_30분_전 {
            @Override
            Object answer(String orderId) {
                throw new PaymentNotFoundException();
            }
        };

        abstract Object answer(String orderId);
    }

    @ParameterizedTest(name = "건너뛰는 이유 : {0}")
    @EnumSource(CancelSkipReason.class)
    @DisplayName("시나리오 4 : 건너뛴 취소 대기 결제가 배치를 채워도 다음 대사에서 결과 모름 결제와 다른 취소 대기 결제가 끝난다")
    void scenario4_skippedCancelWaitDoesNotStarveOthers(CancelSkipReason reason) {
        // given : 요청의 토스 취소는 결과 모름
        String unknown = prepareOrder();
        String unknownKey = "pk_" + unknown;
        given(paymentGatewayPort.cancelPayment(anyString(), anyString())).willAnswer(inv -> {
            if (inv.getArgument(0).equals(unknownKey)) {
                return new PaymentCancelResult(unknownKey, AMOUNT, OffsetDateTime.now(), "대사");
            }
            return reason.cancel();
        });
        // given : 건너뛸 취소 대기 2개가 가장 오래됨, 회원별 지갑
        List<Payment> skipped = List.of(cancelWaiting("skip_block_a_"), cancelWaiting("skip_block_b_"));
        skipped.forEach(p -> age(p.getOrderId(), 20));
        // given : 결과 모름 충전(토스 승인)과 다른 취소 대기(토스 취소)
        age(unknown, 10);
        Payment otherCancel = cancelWaiting("skip_other_");
        age(otherCancel.getOrderId(), 10);

        given(paymentGatewayPort.inquirePaymentByOrderId(anyString())).willAnswer(inv -> {
            String orderId = inv.getArgument(0);
            if (orderId.equals(unknown)) {
                return TossResponseFixture.createInquiryResult(unknownKey, orderId, "DONE");
            }
            if (orderId.equals(otherCancel.getOrderId())) {
                return TossResponseFixture.createInquiryResult(otherCancel.getPaymentKey(), orderId, "CANCELED");
            }
            return reason.inquiry(orderId);
        });

        // when
        scheduler.reconcileStalePayments();
        scheduler.reconcileStalePayments();

        // then : 충전은 환불·취소
        verify(paymentGatewayPort).cancelPayment(eq(unknownKey), anyString());
        assertThat(paymentRepository.findByOrderId(unknown).orElseThrow().getStatus()).isEqualTo(PaymentStatus.CANCELED);
        // then : 다른 취소 대기는 완결
        assertThat(paymentRepository.findByOrderId(otherCancel.getOrderId()).orElseThrow().getStatus())
                .isEqualTo(PaymentStatus.CANCELED);
        assertThat(moneyOf(otherCancel)).containsExactly(0L, 0L);
        // then : 건너뛴 결제는 동결 그대로
        skipped.forEach(p -> {
            assertThat(paymentRepository.findByOrderId(p.getOrderId()).orElseThrow().getStatus())
                    .isNotIn(PaymentStatus.CANCELED, PaymentStatus.SUCCESS);
            assertThat(moneyOf(p)).containsExactly(0L, AMOUNT);
        });
    }

    enum CancelSkipReason {
        토스_조회_일시_오류 {
            @Override
            Object inquiry(String orderId) {
                throw new GatewayTransientException(new RuntimeException("timeout"));
            }
        },
        토스_조회_분류_불가 {
            @Override
            Object inquiry(String orderId) {
                throw new ExternalApiException(BaseCode.PAYMENT_GATEWAY_API_ERROR, "토스 오류");
            }
        },
        토스_진행_중 {
            @Override
            Object inquiry(String orderId) {
                return TossResponseFixture.createInquiryResult("pk_" + orderId, orderId, "IN_PROGRESS");
            }
        },
        토스_취소_일시_오류 {
            @Override
            Object inquiry(String orderId) {
                return TossResponseFixture.createInquiryResult("pk_" + orderId, orderId, "DONE");
            }
        },
        토스_취소_분류_불가 {
            @Override
            Object inquiry(String orderId) {
                return TossResponseFixture.createInquiryResult("pk_" + orderId, orderId, "DONE");
            }

            @Override
            Object cancel() {
                throw new ExternalApiException(BaseCode.PAYMENT_GATEWAY_API_ERROR, "토스 오류");
            }
        };

        abstract Object inquiry(String orderId);

        Object cancel() {
            throw new GatewayTransientException(new RuntimeException("timeout"));
        }
    }

    // 토스 취소 결과를 몰라 동결 1만으로 남은 결제
    private Payment cancelWaiting(String prefix) {
        Member owner = createMemberWithWallet(prefix);
        String orderId = "snac_order_" + System.nanoTime();
        Payment payment = paymentRepository.save(PaymentFixture.builder()
                .member(owner).orderId(orderId).amount(AMOUNT)
                .status(PaymentStatus.SUCCESS).method(PaymentMethod.CARD)
                .paymentKey("pk_" + orderId).paidAt(OffsetDateTime.now())
                .build());
        Wallet wallet = walletRepository.findByMemberId(owner.getId()).orElseThrow();
        wallet.depositMoney(AMOUNT);
        walletRepository.save(wallet);
        assertThat(paymentService.cancelPayment(payment.getPaymentKey(), "고객 요청", owner.getEmail()).processing())
                .isTrue();
        return payment;
    }

    // [가용, 동결]
    private List<Long> moneyOf(Payment payment) {
        Wallet wallet = walletRepository.findByMemberId(payment.getMember().getId()).orElseThrow();
        return List.of(wallet.getMoneyBalance(), wallet.getMoneyOwned() - wallet.getMoneyBalance());
    }

    private String prepareOrder() {
        return moneyService.prepareRecharge(new MoneyRechargeRequest(AMOUNT), member.getEmail()).orderId();
    }

    // 주문서를 minutes분 전에 만들고 그 뒤 아무도 다루지 않은 것으로 둔다
    private void age(String orderId, int minutes) {
        LocalDateTime past = LocalDateTime.now().minusMinutes(minutes);
        jdbcTemplate.update("UPDATE payment SET created_at = ?, updated_at = ? WHERE order_id = ?", past, past, orderId);
    }

    private long balance() {
        return walletRepository.findByMemberId(member.getId()).orElseThrow().getMoneyBalance();
    }
}
