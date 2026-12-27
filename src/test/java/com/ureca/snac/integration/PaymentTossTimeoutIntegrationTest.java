package com.ureca.snac.integration;

import com.ureca.snac.member.entity.Member;
import com.ureca.snac.money.dto.MoneyRechargeRequest;
import com.ureca.snac.money.service.MoneyService;
import com.ureca.snac.payment.entity.Payment;
import com.ureca.snac.payment.entity.PaymentMethod;
import com.ureca.snac.payment.entity.PaymentStatus;
import com.ureca.snac.payment.service.PaymentService;
import com.ureca.snac.support.TossHttpIntegrationTestSupport;
import com.ureca.snac.support.fixture.PaymentFixture;
import com.ureca.snac.wallet.entity.Wallet;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataAccessResourceFailureException;

import java.time.OffsetDateTime;

import static com.ureca.snac.support.FakeTossServer.paymentKeyOf;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.doThrow;

/** 토스가 처리했는데 응답이 끊긴 승인·취소를 그 호출 안에서 끝내는지 */
@DisplayName("토스 응답 끊김 통합 테스트")
class PaymentTossTimeoutIntegrationTest extends TossHttpIntegrationTestSupport {

    private static final long AMOUNT = 10_000L;

    @Autowired
    private MoneyService moneyService;

    @Autowired
    private PaymentService paymentService;

    private Member member;

    @BeforeEach
    void setUp() {
        TOSS.reset();
        member = createMemberWithWallet("timeout_");
    }

    @Test
    @DisplayName("승인 : 토스는 승인했는데 응답이 끊기면, 같은 요청을 다시 보내 충전을 끝낸다")
    void confirmResponseLostIsCharged() {
        // given
        String orderId = prepareOrder();
        TOSS.approved(orderId);
        TOSS.dropFirstResponse("confirm");

        // when
        charge(orderId);

        // then
        assertThat(status(orderId)).isEqualTo(PaymentStatus.SUCCESS);
        assertThat(balance()).isEqualTo(AMOUNT);
    }

    @Test
    @DisplayName("사용자 취소 : 토스는 취소했는데 응답이 끊기면, 같은 요청을 다시 보내 취소를 끝낸다")
    void cancelResponseLostIsCompleted() {
        // given
        Payment payment = chargedPayment();
        TOSS.dropFirstResponse("cancel");

        // when
        boolean processing = paymentService.cancelPayment(payment.getPaymentKey(), "고객 요청", member.getEmail()).processing();

        // then
        assertThat(processing).isFalse();
        assertThat(status(payment.getOrderId())).isEqualTo(PaymentStatus.CANCELED);
        assertThat(TOSS.executedCancels()).isEqualTo(1);
        assertThat(frozen()).isZero();
    }

    // 포기하면 토스는 취소했는데 머니가 동결된 채 남음
    @Test
    @DisplayName("사용자 취소 : 응답이 끊겨 다시 물었을 때 토스가 처리 중이면, 한 번 더 물어 취소를 끝낸다")
    void cancelStillProcessingIsAskedAgain() {
        // given
        Payment payment = chargedPayment();
        TOSS.dropFirstResponse("cancel");
        TOSS.answerProcessingOnResend();

        // when
        boolean processing = paymentService.cancelPayment(payment.getPaymentKey(), "고객 요청", member.getEmail()).processing();

        // then
        assertThat(processing).isFalse();
        assertThat(status(payment.getOrderId())).isEqualTo(PaymentStatus.CANCELED);
        assertThat(TOSS.executedCancels()).isEqualTo(1);
        assertThat(frozen()).isZero();
    }

    @Test
    @DisplayName("자동 환불 : 토스는 환불했는데 응답이 끊기면, 같은 요청을 다시 보내 환불을 끝낸다")
    void refundResponseLostIsCompleted() {
        // given
        doThrow(new DataAccessResourceFailureException("입금 DB 실패"))
                .when(walletService).depositMoney(anyLong(), anyLong());
        String orderId = prepareOrder();
        TOSS.dropFirstResponse("cancel");

        // when
        assertThatThrownBy(() -> charge(orderId));

        // then
        assertThat(status(orderId)).isEqualTo(PaymentStatus.CANCELED);
        assertThat(TOSS.executedCancels()).isEqualTo(1);
        assertThat(balance()).isZero();
    }

    private String prepareOrder() {
        return moneyService.prepareRecharge(new MoneyRechargeRequest(AMOUNT), member.getEmail()).orderId();
    }

    private void charge(String orderId) {
        moneyService.processRechargeSuccess(paymentKeyOf(orderId), orderId, AMOUNT, member.getEmail());
    }

    private Payment chargedPayment() {
        String orderId = "snac_order_" + System.nanoTime();
        Payment payment = paymentRepository.save(PaymentFixture.builder()
                .member(member).orderId(orderId).amount(AMOUNT)
                .status(PaymentStatus.SUCCESS).method(PaymentMethod.CARD)
                .paymentKey(paymentKeyOf(orderId)).paidAt(OffsetDateTime.now())
                .build());
        TOSS.approved(orderId);
        Wallet wallet = walletRepository.findByMemberId(member.getId()).orElseThrow();
        wallet.depositMoney(AMOUNT);
        walletRepository.save(wallet);
        return payment;
    }

    private PaymentStatus status(String orderId) {
        return paymentRepository.findByOrderId(orderId).orElseThrow().getStatus();
    }

    private long balance() {
        return walletRepository.findByMemberId(member.getId()).orElseThrow().getMoneyBalance();
    }

    private long frozen() {
        Wallet wallet = walletRepository.findByMemberId(member.getId()).orElseThrow();
        return wallet.getMoneyOwned() - wallet.getMoneyBalance();
    }
}
