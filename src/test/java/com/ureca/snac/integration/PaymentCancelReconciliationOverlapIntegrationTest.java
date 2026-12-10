package com.ureca.snac.integration;

import com.ureca.snac.infra.fixture.TossResponseFixture;
import com.ureca.snac.member.entity.Member;
import com.ureca.snac.payment.entity.Payment;
import com.ureca.snac.payment.entity.PaymentMethod;
import com.ureca.snac.payment.entity.PaymentStatus;
import com.ureca.snac.payment.port.out.PaymentGatewayPort;
import com.ureca.snac.payment.port.out.dto.PaymentCancelResult;
import com.ureca.snac.payment.port.out.exception.GatewayNotCancelableException;
import com.ureca.snac.payment.scheduler.PaymentReconciliationScheduler;
import com.ureca.snac.payment.service.PaymentService;
import com.ureca.snac.support.IntegrationTestSupport;
import com.ureca.snac.support.fixture.PaymentFixture;
import com.ureca.snac.wallet.entity.Wallet;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import java.time.OffsetDateTime;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

/** 취소 요청과 대사 겹침 (기준 0분) */
@DisplayName("취소 요청과 대사 겹침 통합 테스트")
@TestPropertySource(properties = {
        "reconciliation.scheduler.cron=-",
        "reconciliation.scheduler.stale-threshold-minutes=0"
})
class PaymentCancelReconciliationOverlapIntegrationTest extends IntegrationTestSupport {

    private static final Long AMOUNT = 10_000L;
    // 신호가 안 와도 멈추지 않고 단언에서 실패하게
    private static final long WAIT_SECONDS = 10;

    @Autowired
    private PaymentService paymentService;

    @Autowired
    private PaymentReconciliationScheduler scheduler;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @MockitoBean
    private PaymentGatewayPort paymentGatewayPort;

    private Member member;
    private Payment payment;

    @BeforeEach
    void setUp() {
        member = createMemberWithWallet("cancel_overlap_");
        payment = saveChargedPayment();
    }

    @Test
    @DisplayName("시나리오 1 : 대사가 조회하는 사이 요청이 토스 거절로 되돌리면, 대사는 토스 취소를 보내지 않는다")
    void scenario1_reconcileBacksOffWhenRequestRevertedFirst() throws Exception {
        // given
        CountDownLatch requestCancelArrived = new CountDownLatch(1);
        CountDownLatch reconcileInquiryArrived = new CountDownLatch(1);
        AtomicReference<CompletableFuture<Void>> request = new AtomicReference<>();

        // given : 요청의 취소는 대사 조회 뒤 거절, 대사의 취소는 성공
        given(paymentGatewayPort.cancelPaymentByUser(eq(payment.getPaymentKey()), anyString())).willAnswer(inv -> {
            requestCancelArrived.countDown();
            reconcileInquiryArrived.await(WAIT_SECONDS, TimeUnit.SECONDS);
            throw new GatewayNotCancelableException();
        });
        given(paymentGatewayPort.cancelPaymentAttempt(eq(payment.getPaymentKey()), anyString(), anyString()))
                .willReturn(canceled());
        // given : 대사 조회 답은 요청이 끝난 뒤
        given(paymentGatewayPort.inquirePayment(payment.getPaymentKey())).willAnswer(inv -> {
            reconcileInquiryArrived.countDown();
            waitQuietly(request.get());
            return TossResponseFixture.createInquiryResult(payment.getPaymentKey(), payment.getOrderId(), "DONE");
        });

        // when
        request.set(cancelAsync());
        requestCancelArrived.await(WAIT_SECONDS, TimeUnit.SECONDS);
        scheduler.reconcileStalePayments();
        waitQuietly(request.get());

        // then : 토스 취소는 요청 것 한 번
        verify(paymentGatewayPort, times(1)).cancelPaymentByUser(anyString(), anyString());
        verify(paymentGatewayPort, never()).cancelPaymentAttempt(anyString(), anyString(), anyString());
        assertThat(status()).isEqualTo(PaymentStatus.SUCCESS);
        assertThat(balance()).isEqualTo(AMOUNT);
        assertThat(frozen()).isZero();
    }

    @Test
    @DisplayName("시나리오 2 : 대사가 먼저 토스 취소를 보낸 뒤 요청이 거절을 받으면, 대사 결과대로 취소가 끝난다")
    void scenario2_requestDoesNotRevertAfterReconcileClaimed() throws Exception {
        // given
        CountDownLatch requestCancelArrived = new CountDownLatch(1);
        CountDownLatch reconcileCancelArrived = new CountDownLatch(1);
        AtomicReference<CompletableFuture<Void>> request = new AtomicReference<>();

        // given : 요청의 취소는 대사 취소 뒤 거절, 대사 취소는 요청이 끝난 뒤 성공
        given(paymentGatewayPort.cancelPaymentByUser(eq(payment.getPaymentKey()), anyString())).willAnswer(inv -> {
            requestCancelArrived.countDown();
            reconcileCancelArrived.await(WAIT_SECONDS, TimeUnit.SECONDS);
            throw new GatewayNotCancelableException();
        });
        given(paymentGatewayPort.cancelPaymentAttempt(eq(payment.getPaymentKey()), anyString(), anyString()))
                .willAnswer(inv -> {
                    reconcileCancelArrived.countDown();
                    waitQuietly(request.get());
                    return canceled();
                });
        given(paymentGatewayPort.inquirePayment(payment.getPaymentKey()))
                .willReturn(TossResponseFixture.createInquiryResult(payment.getPaymentKey(), payment.getOrderId(), "DONE"));

        // when
        request.set(cancelAsync());
        requestCancelArrived.await(WAIT_SECONDS, TimeUnit.SECONDS);
        scheduler.reconcileStalePayments();
        waitQuietly(request.get());

        // then : 대사 결과대로 취소
        verify(paymentGatewayPort, times(1)).cancelPaymentByUser(anyString(), anyString());
        verify(paymentGatewayPort, times(1)).cancelPaymentAttempt(anyString(), anyString(), anyString());
        assertThat(status()).isEqualTo(PaymentStatus.CANCELED);
        assertThat(balance()).isZero();
        assertThat(frozen()).isZero();
    }

    @Test
    @DisplayName("시나리오 3-1 : 대사가 차지한 뒤 멈춘 결제를 토스가 이미 취소했으면, 다음 대사가 토스 취소 없이 끝낸다")
    void scenario3_1_claimedCancelCompletedWhenTossCanceled() {
        // given
        leaveClaimedByReconcile();
        given(paymentGatewayPort.inquirePayment(payment.getPaymentKey()))
                .willReturn(TossResponseFixture.createInquiryResult(payment.getPaymentKey(), payment.getOrderId(), "CANCELED"));

        // when
        scheduler.reconcileStalePayments();

        // then
        verify(paymentGatewayPort, never()).cancelPaymentAttempt(anyString(), anyString(), anyString());
        assertThat(status()).isEqualTo(PaymentStatus.CANCELED);
        assertThat(balance()).isZero();
        assertThat(frozen()).isZero();
    }

    @Test
    @DisplayName("시나리오 3-2 : 대사가 차지한 뒤 멈춘 결제가 토스에서 아직 결제 상태면, 다음 대사가 취소해 끝낸다")
    void scenario3_2_claimedCancelRetriedWhenTossDone() {
        // given
        leaveClaimedByReconcile();
        given(paymentGatewayPort.inquirePayment(payment.getPaymentKey()))
                .willReturn(TossResponseFixture.createInquiryResult(payment.getPaymentKey(), payment.getOrderId(), "DONE"));
        given(paymentGatewayPort.cancelPaymentAttempt(eq(payment.getPaymentKey()), anyString(), anyString()))
                .willReturn(canceled());

        // when
        scheduler.reconcileStalePayments();

        // then
        verify(paymentGatewayPort, times(1)).cancelPaymentAttempt(anyString(), anyString(), anyString());
        assertThat(status()).isEqualTo(PaymentStatus.CANCELED);
        assertThat(balance()).isZero();
        assertThat(frozen()).isZero();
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

    // 대사가 차지한 뒤 멈춰 동결로 남은 결제
    private void leaveClaimedByReconcile() {
        Wallet wallet = walletRepository.findByMemberId(member.getId()).orElseThrow();
        wallet.freezeMoney(AMOUNT);
        walletRepository.save(wallet);
        jdbcTemplate.update("UPDATE payment SET status = 'CANCEL_RECONCILING' WHERE payment_id = ?", payment.getId());
    }

    private CompletableFuture<Void> cancelAsync() {
        return CompletableFuture.runAsync(() -> {
            try {
                paymentService.cancelPayment(payment.getPaymentKey(), "고객 요청", member.getEmail());
            } catch (Exception ignored) {
                // 거절이면 예외, 끝 상태는 then에서
            }
        });
    }

    private static void waitQuietly(CompletableFuture<Void> future) {
        try {
            future.get(WAIT_SECONDS, TimeUnit.SECONDS);
        } catch (Exception ignored) {
        }
    }

    private PaymentCancelResult canceled() {
        return new PaymentCancelResult(payment.getPaymentKey(), AMOUNT, OffsetDateTime.now(), "취소");
    }

    private PaymentStatus status() {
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
