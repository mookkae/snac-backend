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
import com.ureca.snac.payment.scheduler.PaymentReconciliationOrchestrator;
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
 * 1. 입금 중에 대사가 돌면 환불하지 않는다 — 환불 뒤 입금이 끝나면 환불과 머니가 함께 남는다
 * 2. 대사가 먼저 차지하면 결제는 취소되고 머니는 남지 않는다
 * 3. 대사의 환불이 실패해도 다음 대사가 마무리한다
 * 4. 대사가 읽어 둔 뒤 승인이 시작된 결제는 승인 마감으로 끝내지 않는다 — 끝내면 토스는 승인했는데 충전은 실패로 남는다
 * 5. 같은 결제를 다시 승인해도 같다 — 승인 검증의 시각 갱신이 빠지면 깨진다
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
    private PaymentReconciliationOrchestrator orchestrator;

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

    @Test
    @DisplayName("시나리오 4 : 대사가 승인 요청 전에 읽어 둔 결제는, 승인이 진행되는 사이 승인 마감이 지났어도 대사가 끝내지 않고 충전이 성공한다")
    void scenario4_reconcilerSkipsExpiryWhenConfirmStartedAfterRead() {
        // given : 주문서는 41분 전(승인 마감 지남), 대사가 승인 요청 전 모습(paymentKey 없음)을 읽어 둔다
        String orderId = prepareExpiredOrder();
        String paymentKey = "pk_" + orderId;
        Payment readByReconciler = paymentRepository.findByOrderId(orderId).orElseThrow();
        // given : 토스가 승인을 처리하는 사이에 대사가 읽어 둔 결제로 대사를 돈다
        given(paymentGatewayPort.confirmPayment(anyString(), anyString(), anyLong()))
                .willAnswer(inv -> {
                    orchestrator.reconcile(readByReconciler);
                    return TossResponseFixture.createConfirmResult(paymentKey);
                });

        // when
        moneyService.processRechargeSuccess(paymentKey, orderId, AMOUNT, member.getEmail());

        // then : 결제는 성공했고 토스 환불은 나가지 않았다
        Payment result = paymentRepository.findByOrderId(orderId).orElseThrow();
        assertThat(result.getStatus()).isEqualTo(PaymentStatus.SUCCESS);
        assertThat(balance()).isEqualTo(AMOUNT);
        verify(paymentGatewayPort, never()).cancelPayment(anyString(), anyString());
    }

    @Test
    @DisplayName("시나리오 5 : 앞선 승인 시도로 paymentKey가 남은 결제에 승인이 다시 오면, 대사가 토스에서 진행 중 답을 받아도 끝내지 않고 충전이 성공한다")
    void scenario5_reconcilerSkipsExpiryWhenConfirmRetriedAfterRead() {
        // given : 앞선 승인 시도로 paymentKey가 남았고, 대사가 그 모습을 읽어 둔다
        String orderId = prepareExpiredOrder();
        String paymentKey = "pk_" + orderId;
        jdbcTemplate.update("UPDATE payment SET payment_key = ? WHERE order_id = ?", paymentKey, orderId);
        Payment readByReconciler = paymentRepository.findByOrderId(orderId).orElseThrow();
        // given : 승인 전이라 토스는 진행 중이라고 답한다
        given(paymentGatewayPort.inquirePayment(paymentKey))
                .willReturn(TossResponseFixture.createInquiryResult(paymentKey, orderId, "IN_PROGRESS"));
        given(paymentGatewayPort.confirmPayment(anyString(), anyString(), anyLong()))
                .willAnswer(inv -> {
                    orchestrator.reconcile(readByReconciler);
                    return TossResponseFixture.createConfirmResult(paymentKey);
                });

        // when
        moneyService.processRechargeSuccess(paymentKey, orderId, AMOUNT, member.getEmail());

        // then : 결제는 성공했고 토스 환불은 나가지 않았다
        Payment result = paymentRepository.findByOrderId(orderId).orElseThrow();
        assertThat(result.getStatus()).isEqualTo(PaymentStatus.SUCCESS);
        assertThat(balance()).isEqualTo(AMOUNT);
        verify(paymentGatewayPort, never()).cancelPayment(anyString(), anyString());
    }

    // 결제창에 오래 머문 사용자의 주문서: 30분 전에 만들어진 것으로 둔다
    private String prepareAgedOrder() {
        String orderId = moneyService.prepareRecharge(new MoneyRechargeRequest(AMOUNT), member.getEmail()).orderId();
        LocalDateTime past = LocalDateTime.now().minusMinutes(30);
        jdbcTemplate.update("UPDATE payment SET created_at = ?, updated_at = ? WHERE order_id = ?", past, past, orderId);
        return orderId;
    }

    // 결제창에 오래 머문 사용자의 주문서: 41분 전에 만들어졌고(승인 마감 지남), 6분 전에 마지막으로 다뤄졌다
    private String prepareExpiredOrder() {
        String orderId = moneyService.prepareRecharge(new MoneyRechargeRequest(AMOUNT), member.getEmail()).orderId();
        jdbcTemplate.update("UPDATE payment SET created_at = ?, updated_at = ? WHERE order_id = ?",
                LocalDateTime.now().minusMinutes(41), LocalDateTime.now().minusMinutes(6), orderId);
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
