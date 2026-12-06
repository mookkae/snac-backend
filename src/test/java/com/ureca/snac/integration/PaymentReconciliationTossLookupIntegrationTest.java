package com.ureca.snac.integration;

import com.ureca.snac.member.entity.Member;
import com.ureca.snac.money.dto.MoneyRechargeRequest;
import com.ureca.snac.money.service.MoneyService;
import com.ureca.snac.payment.entity.PaymentStatus;
import com.ureca.snac.payment.scheduler.PaymentReconciliationScheduler;
import com.ureca.snac.support.TossHttpIntegrationTestSupport;
import com.ureca.snac.support.FakeTossServer.Confirm;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;

import java.time.LocalDateTime;

import static com.ureca.snac.support.FakeTossServer.paymentKeyOf;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** 토스를 paymentKey로 조회해 대사와 승인 요청이 충전을 끝내는지 */
@DisplayName("토스 조회 방식 통합 테스트")
class PaymentReconciliationTossLookupIntegrationTest extends TossHttpIntegrationTestSupport {

    private static final long AMOUNT = 10_000L;

    @Autowired
    private MoneyService moneyService;

    @Autowired
    private PaymentReconciliationScheduler scheduler;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    private Member member;

    @BeforeEach
    void setUp() {
        TOSS.reset();
        member = createMemberWithWallet("lookup_");
    }

    @Test
    @DisplayName("충전 1 : 토스는 승인했는데 응답이 실패로 왔으면, 대사가 토스 상태를 알아내 환불한다")
    void approvedButFailedResponseIsRefunded() {
        // given
        String orderId = prepareOrder();
        TOSS.authenticated(orderId, Confirm.APPROVE_BUT_FAIL);
        assertThatThrownBy(() -> charge(orderId));
        age(orderId, 10);

        // when
        scheduler.reconcileStalePayments();

        // then
        assertThat(TOSS.executedCancels()).isEqualTo(1);
        assertThat(status(orderId)).isEqualTo(PaymentStatus.CANCELED);
        assertThat(balance()).isZero();
    }

    @Test
    @DisplayName("충전 2 : 승인되지 않은 결제는 주문서 생성 뒤 40분 전이면 건너뛴다")
    void notApprovedWithin40MinutesIsKept() {
        // given
        String orderId = prepareOrder();
        TOSS.authenticated(orderId, Confirm.FAIL);
        assertThatThrownBy(() -> charge(orderId));
        age(orderId, 39);

        // when
        scheduler.reconcileStalePayments();

        // then
        assertThat(status(orderId)).isEqualTo(PaymentStatus.PENDING);
        assertThat(TOSS.executedCancels()).isZero();
    }

    @Test
    @DisplayName("충전 3 : 승인되지 않은 결제는 주문서 생성 뒤 40분이 지나면 환불 없이 실패로 끝낸다")
    void notApprovedAfter40MinutesIsCanceled() {
        // given
        String orderId = prepareOrder();
        TOSS.authenticated(orderId, Confirm.FAIL);
        assertThatThrownBy(() -> charge(orderId));
        age(orderId, 41);

        // when
        scheduler.reconcileStalePayments();

        // then
        assertThat(status(orderId)).isEqualTo(PaymentStatus.CANCELED);
        assertThat(TOSS.executedCancels()).isZero();
    }

    @Test
    @DisplayName("충전 4 : 승인 요청이 오지 않은 주문서는 40분이 지나면 토스를 부르지 않고 실패로 끝낸다")
    void abandonedOrderAfter40MinutesIsCanceledWithoutToss() {
        // given
        String orderId = prepareOrder();
        age(orderId, 41);

        // when
        scheduler.reconcileStalePayments();

        // then
        assertThat(status(orderId)).isEqualTo(PaymentStatus.CANCELED);
        assertThat(TOSS.requests()).isZero();
    }

    @Test
    @DisplayName("충전 6 : 남의 결제 paymentKey가 남은 결제는 그 결제가 승인돼 있어도 대사가 환불하지 않는다")
    void otherPaymentKeyIsNotRefunded() {
        // given
        String other = approvedOtherPayment();
        String orderId = prepareOrder();
        TOSS.authenticated(orderId, Confirm.FAIL);
        assertThatThrownBy(() -> charge(paymentKeyOf(other), orderId));
        age(orderId, 10);

        // when
        scheduler.reconcileStalePayments();

        // then
        assertThat(TOSS.executedCancels()).isZero();
        assertThat(TOSS.status(other)).isEqualTo("DONE");
        assertThat(status(orderId)).isEqualTo(PaymentStatus.PENDING);
    }

    @Test
    @DisplayName("승인 : 토스가 이미 처리된 결제라고 답하면 토스 상태를 알아내 충전을 끝낸다")
    void alreadyProcessedConfirmIsCharged() {
        // given
        String orderId = prepareOrder();
        TOSS.authenticated(orderId, Confirm.ALREADY_PROCESSED);

        // when
        charge(orderId);

        // then
        assertThat(status(orderId)).isEqualTo(PaymentStatus.SUCCESS);
        assertThat(balance()).isEqualTo(AMOUNT);
    }

    private String prepareOrder() {
        return moneyService.prepareRecharge(new MoneyRechargeRequest(AMOUNT), member.getEmail()).orderId();
    }

    private void charge(String orderId) {
        charge(paymentKeyOf(orderId), orderId);
    }

    private void charge(String paymentKey, String orderId) {
        moneyService.processRechargeSuccess(paymentKey, orderId, AMOUNT, member.getEmail());
    }

    // 우리 DB에는 없고 토스에서만 승인된 다른 결제
    private String approvedOtherPayment() {
        String other = "other_order_" + System.nanoTime();
        TOSS.approved(other);
        return other;
    }

    // 주문서를 minutes분 전에 만들고 그 뒤 아무도 다루지 않은 것으로
    private void age(String orderId, int minutes) {
        LocalDateTime past = LocalDateTime.now().minusMinutes(minutes);
        jdbcTemplate.update("UPDATE payment SET created_at = ?, updated_at = ? WHERE order_id = ?", past, past, orderId);
    }

    private PaymentStatus status(String orderId) {
        return paymentRepository.findByOrderId(orderId).orElseThrow().getStatus();
    }

    private long balance() {
        return walletRepository.findByMemberId(member.getId()).orElseThrow().getMoneyBalance();
    }
}
