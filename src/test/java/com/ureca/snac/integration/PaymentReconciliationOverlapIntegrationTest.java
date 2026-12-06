package com.ureca.snac.integration;

import com.ureca.snac.infra.fixture.TossResponseFixture;
import com.ureca.snac.member.entity.Member;
import com.ureca.snac.money.dto.MoneyRechargeRequest;
import com.ureca.snac.money.service.MoneyService;
import com.ureca.snac.payment.entity.Payment;
import com.ureca.snac.payment.entity.PaymentStatus;
import com.ureca.snac.payment.port.out.PaymentGatewayPort;
import com.ureca.snac.payment.port.out.dto.PaymentCancelResult;
import com.ureca.snac.payment.port.out.exception.GatewayTransientException;
import com.ureca.snac.common.BaseCode;
import com.ureca.snac.common.exception.ExternalApiException;
import com.ureca.snac.payment.scheduler.PaymentReconciliationScheduler;
import com.ureca.snac.support.IntegrationTestSupport;
import com.ureca.snac.wallet.service.WalletService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;

import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

/**
 * 대사와 승인 요청이 같은 결제를 동시에 다룰 때 (기준 0분: 승인 중인 결제도 대사 대상)
 * <p>
 * 1. 입금 중에 대사가 돌면 환불하지 않는다 — 환불 뒤 입금이 끝나면 환불과 머니가 함께 남는다
 * 2. 대사가 먼저 차지하면 결제는 취소되고 머니는 남지 않는다
 * 3. 대사의 환불이 실패해도 다음 대사가 마무리한다
 */
@DisplayName("대사와 승인 요청 겹침 통합 테스트")
@TestPropertySource(properties = {
        "reconciliation.scheduler.cron=-",
        "reconciliation.scheduler.stale-threshold-minutes=0"
})
class PaymentReconciliationOverlapIntegrationTest extends IntegrationTestSupport {

    private static final Long AMOUNT = 10_000L;

    @Autowired
    private MoneyService moneyService;

    @Autowired
    private PaymentReconciliationScheduler scheduler;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @MockitoBean
    private PaymentGatewayPort paymentGatewayPort;

    @MockitoSpyBean
    private WalletService walletService;

    private Member member;

    @BeforeEach
    void setUp() {
        member = createMemberWithWallet("overlap_");
    }

    @Test
    @DisplayName("시나리오 1 : 승인 요청이 입금하는 중에 대사가 돌면 토스 환불을 부르지 않고, 충전은 그대로 성공한다")
    void scenario1_reconcileDuringDepositDoesNotRefund() throws Exception {
        // given : 토스는 승인했고, 조회하면 DONE이다
        String orderId = prepareAgedOrder();
        String paymentKey = "pk_" + orderId;
        givenTossApproves(paymentKey, orderId, 0);
        // given : 입금 트랜잭션이 결제 행을 잠근 채 2초 걸린다(겹치는 틈)
        doAnswer(inv -> {
            Thread.sleep(2_000);
            return inv.callRealMethod();
        }).when(walletService).depositMoney(anyLong(), anyLong());

        // when
        CompletableFuture<Void> charge = CompletableFuture.runAsync(() ->
                moneyService.processRechargeSuccess(paymentKey, orderId, AMOUNT, member.getEmail()));
        Thread.sleep(700);
        scheduler.reconcileStalePayments();
        charge.get(30, TimeUnit.SECONDS);

        // then : 토스 환불은 나가지 않았고, 충전이 반영됐다
        verify(paymentGatewayPort, never()).cancelPaymentAttempt(anyString(), anyString(), anyString());
        verify(paymentGatewayPort, never()).cancelPayment(anyString(), anyString());
        Payment result = paymentRepository.findByOrderId(orderId).orElseThrow();
        assertThat(result.getStatus()).isEqualTo(PaymentStatus.SUCCESS);
        assertThat(balance()).isEqualTo(AMOUNT);
    }

    @Test
    @DisplayName("시나리오 2 : 토스 승인 응답이 오기 전에 대사가 먼저 차지하면, 결제는 취소되고 머니는 남지 않는다")
    void scenario2_reconcileClaimsBeforeDepositLeavesNoMoney() throws Exception {
        // given : 토스는 바로 승인했지만 응답은 3초 뒤에 온다
        String orderId = prepareAgedOrder();
        String paymentKey = "pk_" + orderId;
        givenTossApproves(paymentKey, orderId, 3_000);

        // when
        CompletableFuture<Void> charge = CompletableFuture.runAsync(() -> {
            try {
                moneyService.processRechargeSuccess(paymentKey, orderId, AMOUNT, member.getEmail());
            } catch (Exception ignored) {
                // 대사가 먼저 차지했으므로 충전 요청은 실패로 끝난다
            }
        });
        Thread.sleep(700);
        scheduler.reconcileStalePayments();
        charge.get(30, TimeUnit.SECONDS);

        // then : 환불됐고, 머니는 들어오지 않았다
        verify(paymentGatewayPort, atLeastOnce()).cancelPaymentAttempt(anyString(), anyString(), anyString());
        Payment result = paymentRepository.findByOrderId(orderId).orElseThrow();
        assertThat(result.getStatus()).isEqualTo(PaymentStatus.CANCELED);
        assertThat(balance()).isZero();
    }

    @Test
    @DisplayName("시나리오 3 : 대사의 토스 환불이 실패해도 다음 대사가 다시 주워 취소를 마무리한다")
    void scenario3_failedReconcileRefundIsRetriedNextRun() {
        // given : 승인 응답을 못 받은 채 남은 결제, 토스상으로는 승인됨
        String orderId = prepareAgedOrder();
        String paymentKey = "pk_" + orderId;
        given(paymentGatewayPort.confirmPayment(anyString(), anyString(), anyLong()))
                .willThrow(new GatewayTransientException(new RuntimeException("timeout")));
        assertThatThrownBy(() -> moneyService.processRechargeSuccess(paymentKey, orderId, AMOUNT, member.getEmail()));
        jdbcTemplate.update("UPDATE payment SET updated_at = ? WHERE order_id = ?", LocalDateTime.now().minusMinutes(1), orderId);
        given(paymentGatewayPort.inquirePayment(paymentKey))
                .willReturn(TossResponseFixture.createInquiryResult(paymentKey, orderId, "DONE"));
        // given : 첫 환불은 토스 오류, 다음 환불은 성공
        given(paymentGatewayPort.cancelPaymentAttempt(anyString(), anyString(), anyString()))
                .willThrow(new ExternalApiException(BaseCode.PAYMENT_GATEWAY_API_ERROR, "토스 오류"))
                .willReturn(new PaymentCancelResult(paymentKey, AMOUNT, OffsetDateTime.now(), "대사"));

        // when
        scheduler.reconcileStalePayments();
        scheduler.reconcileStalePayments();

        // then
        Payment result = paymentRepository.findByOrderId(orderId).orElseThrow();
        assertThat(result.getStatus()).isEqualTo(PaymentStatus.CANCELED);
        assertThat(balance()).isZero();
    }

    // 결제창에 오래 머문 사용자의 주문서: 30분 전에 만들어진 것으로 둔다
    private String prepareAgedOrder() {
        String orderId = moneyService.prepareRecharge(new MoneyRechargeRequest(AMOUNT), member.getEmail()).orderId();
        LocalDateTime past = LocalDateTime.now().minusMinutes(30);
        jdbcTemplate.update("UPDATE payment SET created_at = ?, updated_at = ? WHERE order_id = ?", past, past, orderId);
        return orderId;
    }

    private void givenTossApproves(String paymentKey, String orderId, long confirmResponseDelayMs) {
        given(paymentGatewayPort.confirmPayment(anyString(), anyString(), anyLong()))
                .willAnswer(inv -> {
                    Thread.sleep(confirmResponseDelayMs);
                    return TossResponseFixture.createConfirmResult(paymentKey);
                });
        given(paymentGatewayPort.inquirePayment(paymentKey))
                .willReturn(TossResponseFixture.createInquiryResult(paymentKey, orderId, "DONE"));
        given(paymentGatewayPort.cancelPayment(anyString(), anyString()))
                .willReturn(new PaymentCancelResult(paymentKey, AMOUNT, OffsetDateTime.now(), "대사"));
        given(paymentGatewayPort.cancelPaymentAttempt(anyString(), anyString(), anyString()))
                .willReturn(new PaymentCancelResult(paymentKey, AMOUNT, OffsetDateTime.now(), "대사"));
    }

    private long balance() {
        return walletRepository.findByMemberId(member.getId()).orElseThrow().getMoneyBalance();
    }
}
