package com.ureca.snac.integration;

import com.ureca.snac.infra.fixture.TossResponseFixture;
import com.ureca.snac.member.entity.Member;
import com.ureca.snac.money.dto.MoneyRechargeRequest;
import com.ureca.snac.money.service.MoneyService;
import com.ureca.snac.payment.port.out.PaymentGatewayPort;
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
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

/**
 * 승인 요청이 시작되면 대사의 시계가 다시 도는지
 * <p>
 * 1. 결제창에 오래 머문 주문도 승인 처리 중에는 대사가 조회하지 않는다
 */
@DisplayName("승인 요청 시작 시각 통합 테스트")
@TestPropertySource(properties = {
        "reconciliation.scheduler.cron=-",
        "reconciliation.scheduler.stale-threshold-minutes=5"
})
class PaymentConfirmClockIntegrationTest extends IntegrationTestSupport {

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
        member = createMemberWithWallet("clock_");
    }

    @Test
    @DisplayName("시나리오 1 : 결제창에 오래 머문 주문이라도 승인 요청 처리 중에는 대사가 토스에 조회하지 않는다")
    void scenario1_confirmInProgressIsNotPickedByReconcile() throws Exception {
        // given : 30분 전에 만든 주문서(기준 5분을 이미 넘김)
        String orderId = moneyService.prepareRecharge(new MoneyRechargeRequest(AMOUNT), member.getEmail()).orderId();
        LocalDateTime past = LocalDateTime.now().minusMinutes(30);
        jdbcTemplate.update("UPDATE payment SET created_at = ?, updated_at = ? WHERE order_id = ?", past, past, orderId);
        String paymentKey = "pk_" + orderId;
        given(paymentGatewayPort.confirmPayment(anyString(), anyString(), anyLong()))
                .willReturn(TossResponseFixture.createConfirmResult(paymentKey));
        given(paymentGatewayPort.inquirePaymentByOrderId(orderId))
                .willReturn(TossResponseFixture.createInquiryResult(paymentKey, orderId, "DONE"));
        // given : 입금이 2초 걸린다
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

        // then : 승인 요청이 시작될 때 시계가 다시 돌아, 대사는 이 결제를 고르지 않았다
        verify(paymentGatewayPort, never()).inquirePaymentByOrderId(eq(orderId));
    }
}
