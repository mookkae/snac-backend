package com.ureca.snac.integration;

import com.ureca.snac.member.entity.Member;
import com.ureca.snac.money.dto.MoneyRechargeRequest;
import com.ureca.snac.money.service.MoneyService;
import com.ureca.snac.payment.entity.Payment;
import com.ureca.snac.payment.entity.PaymentMethod;
import com.ureca.snac.payment.entity.PaymentStatus;
import com.ureca.snac.payment.scheduler.PaymentReconciliationScheduler;
import com.ureca.snac.payment.service.PaymentService;
import com.ureca.snac.support.TossHttpIntegrationTestSupport;
import com.ureca.snac.support.fixture.PaymentFixture;
import com.ureca.snac.wallet.entity.Wallet;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.jdbc.core.JdbcTemplate;

import java.time.LocalDateTime;
import java.time.OffsetDateTime;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.doThrow;

/** 토스가 같은 멱등키에 첫 실패를 다시 줄 때 대사가 환불과 취소를 끝내는지 */
@DisplayName("같은 멱등키 재생에서 대사 마무리 통합 테스트")
class PaymentReconciliationKeyReplayIntegrationTest extends TossHttpIntegrationTestSupport {

    private static final long AMOUNT = 10_000L;

    @Autowired
    private MoneyService moneyService;

    @Autowired
    private PaymentService paymentService;

    @Autowired
    private PaymentReconciliationScheduler scheduler;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    private Member member;

    @BeforeEach
    void setUp() {
        TOSS.reset();
        member = createMemberWithWallet("replay_");
    }

    @Test
    @DisplayName("충전 1 : 자동 환불이 토스 장애로 실패해도 토스가 회복되면 대사가 환불한다")
    void recharge_refundedAfterTossRecovers() {
        // given : 자동 환불 3번 동안 장애
        TOSS.failFirstCancels(3);
        String orderId = chargeWithDepositFailure();

        // when
        reconcile(1);

        // then
        assertThat(TOSS.executedCancels()).isEqualTo(1);
        assertThat(paymentRepository.findByOrderId(orderId).orElseThrow().getStatus()).isEqualTo(PaymentStatus.CANCELED);
        assertThat(balance()).isZero();
    }

    @Test
    @DisplayName("충전 2 : 대사의 첫 환불도 장애에 걸리면 다음 대사가 환불한다")
    void recharge_refundedWhenFirstReconcileAlsoFails() {
        // given : 자동 환불 3번 + 대사 1회차 3번 동안 장애
        TOSS.failFirstCancels(6);
        String orderId = chargeWithDepositFailure();

        // when
        reconcile(2);

        // then
        assertThat(TOSS.executedCancels()).isEqualTo(1);
        assertThat(paymentRepository.findByOrderId(orderId).orElseThrow().getStatus()).isEqualTo(PaymentStatus.CANCELED);
        assertThat(balance()).isZero();
    }

    @Test
    @DisplayName("취소 1 : 사용자 취소가 토스 장애로 결과를 모르고 끝나도 토스가 회복되면 대사가 취소한다")
    void cancel_completedAfterTossRecovers() {
        // given : 사용자 취소 3번 동안 장애
        TOSS.failFirstCancels(3);
        Payment payment = cancelWithUnknownResult();

        // when
        reconcile(1);

        // then
        assertThat(TOSS.executedCancels()).isEqualTo(1);
        assertThat(paymentRepository.findById(payment.getId()).orElseThrow().getStatus()).isEqualTo(PaymentStatus.CANCELED);
        assertThat(balance()).isZero();
        assertThat(frozen()).isZero();
    }

    @Test
    @DisplayName("취소 2 : 대사의 첫 취소도 장애에 걸리면 다음 대사가 취소한다")
    void cancel_completedWhenFirstReconcileAlsoFails() {
        // given : 사용자 취소 3번 + 대사 1회차 3번 동안 장애
        TOSS.failFirstCancels(6);
        Payment payment = cancelWithUnknownResult();

        // when
        reconcile(2);

        // then
        assertThat(TOSS.executedCancels()).isEqualTo(1);
        assertThat(paymentRepository.findById(payment.getId()).orElseThrow().getStatus()).isEqualTo(PaymentStatus.CANCELED);
        assertThat(balance()).isZero();
        assertThat(frozen()).isZero();
    }

    // 토스 승인 뒤 입금이 DB에서 실패해 자동 환불로 넘어간 충전
    private String chargeWithDepositFailure() {
        doThrow(new DataAccessResourceFailureException("입금 DB 실패"))
                .when(walletService).depositMoney(anyLong(), anyLong());
        String orderId = moneyService.prepareRecharge(new MoneyRechargeRequest(AMOUNT), member.getEmail()).orderId();
        assertThatThrownBy(() -> moneyService.processRechargeSuccess("pk_" + orderId, orderId, AMOUNT, member.getEmail()));
        makeStale(orderId);
        return orderId;
    }

    // 1만 원 충전 뒤 취소했지만 토스 취소 결과를 몰라 동결로 남은 결제
    private Payment cancelWithUnknownResult() {
        String orderId = "snac_order_" + System.nanoTime();
        Payment payment = paymentRepository.save(PaymentFixture.builder()
                .member(member).orderId(orderId).amount(AMOUNT)
                .status(PaymentStatus.SUCCESS).method(PaymentMethod.CARD)
                .paymentKey("pk_" + orderId).paidAt(OffsetDateTime.now())
                .build());
        TOSS.approved(orderId);
        Wallet wallet = walletRepository.findByMemberId(member.getId()).orElseThrow();
        wallet.depositMoney(AMOUNT);
        walletRepository.save(wallet);
        assertThat(paymentService.cancelPayment(payment.getPaymentKey(), "고객 요청", member.getEmail()).processing())
                .isTrue();
        makeStale(orderId);
        return payment;
    }

    private void makeStale(String orderId) {
        jdbcTemplate.update("UPDATE payment SET updated_at = ? WHERE order_id = ?",
                LocalDateTime.now().minusMinutes(1), orderId);
    }

    private void reconcile(int times) {
        for (int i = 0; i < times; i++) {
            scheduler.reconcileStalePayments();
        }
    }

    private long balance() {
        return walletRepository.findByMemberId(member.getId()).orElseThrow().getMoneyBalance();
    }

    private long frozen() {
        Wallet wallet = walletRepository.findByMemberId(member.getId()).orElseThrow();
        return wallet.getMoneyOwned() - wallet.getMoneyBalance();
    }
}
