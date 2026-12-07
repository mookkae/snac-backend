package com.ureca.snac.integration;

import com.ureca.snac.member.entity.Member;
import com.ureca.snac.payment.entity.Payment;
import com.ureca.snac.payment.entity.PaymentMethod;
import com.ureca.snac.payment.entity.PaymentStatus;
import com.ureca.snac.payment.port.out.exception.GatewayNotCancelableException;
import com.ureca.snac.payment.service.PaymentService;
import com.ureca.snac.support.TossHttpIntegrationTestSupport;
import com.ureca.snac.support.fixture.PaymentFixture;
import com.ureca.snac.wallet.entity.Wallet;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;

import java.time.OffsetDateTime;

import static com.ureca.snac.support.FakeTossServer.paymentKeyOf;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

/** 토스가 이유를 밝혀 취소를 거절할 때 사용자 머니가 묶이지 않는지 */
@DisplayName("토스 취소 거절 통합 테스트")
class PaymentCancelRejectIntegrationTest extends TossHttpIntegrationTestSupport {

    private static final long AMOUNT = 10_000L;

    @Autowired
    private PaymentService paymentService;

    private Member member;

    @BeforeEach
    void setUp() {
        TOSS.reset();
        member = createMemberWithWallet("reject_");
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"EXCEED_MAX_REFUND_DUE", "NOT_CANCELABLE_AMOUNT", "EXCEED_CANCEL_LIMIT",
            "NOT_CANCELABLE_PAYMENT_FOR_DORMANT_USER", "REFUND_REJECTED", "FAILED_CLOSED_ACCOUNT_REFUND"})
    @DisplayName("다시 해도 안 되는 거절이면 사용자는 취소 불가를 바로 받고 머니가 풀리며 운영자에게 바로 알린다")
    void permanentRejectReleasesMoney(String code) {
        // given
        Payment payment = chargedPayment();
        TOSS.rejectCancels(code);

        // when
        assertThatThrownBy(() -> cancel(payment)).isInstanceOf(GatewayNotCancelableException.class);

        // then
        assertThat(status(payment)).isEqualTo(PaymentStatus.SUCCESS);
        assertThat(balance()).isEqualTo(AMOUNT);
        assertThat(frozen()).isZero();
        verify(paymentAlertNotifier).alertCancellationRejectedByGateway(
                payment.getId(), payment.getOrderId(), AMOUNT, payment.getPaymentKey(), "직접 취소");
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"NOT_AVAILABLE_BANK", "FORBIDDEN_BANK_REFUND_REQUEST"})
    @DisplayName("일시적일 수 있는 거절이면 처리 중으로 남아 대사가 다시 시도한다")
    void maybeTemporaryRejectStaysProcessing(String code) {
        // given
        Payment payment = chargedPayment();
        TOSS.rejectCancels(code);

        // when
        boolean processing = cancel(payment);

        // then
        assertThat(processing).isTrue();
        assertThat(status(payment)).isEqualTo(PaymentStatus.CANCEL_REQUESTED);
        verify(paymentAlertNotifier, never()).alertCancellationRejectedByGateway(
                anyLong(), anyString(), anyLong(), anyString(), anyString());
    }

    private boolean cancel(Payment payment) {
        return paymentService.cancelPayment(payment.getPaymentKey(), "고객 요청", member.getEmail()).processing();
    }

    // 1만 원이 충전된 결제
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

    private PaymentStatus status(Payment payment) {
        return paymentRepository.findById(payment.getId()).orElseThrow().getStatus();
    }

    private long balance() {
        return walletRepository.findByMemberId(member.getId()).orElseThrow().getMoneyBalance();
    }

    private long frozen() {
        Wallet wallet = walletRepository.findByMemberId(member.getId()).orElseThrow();
        return wallet.getMoneyOwned() - wallet.getMoneyBalance();
    }
}
