package com.ureca.snac.integration;

import com.ureca.snac.common.exception.BaseCustomException;
import com.ureca.snac.member.entity.Member;
import com.ureca.snac.money.dto.MoneyRechargeRequest;
import com.ureca.snac.money.service.MoneyService;
import com.ureca.snac.payment.entity.PaymentStatus;
import com.ureca.snac.support.FakeTossServer.Confirm;
import com.ureca.snac.support.TossHttpIntegrationTestSupport;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataAccessResourceFailureException;

import static com.ureca.snac.support.FakeTossServer.paymentKeyOf;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.verify;

/**
 * 토스 승인 차단기: 장애면 토스를 부르지 않고 사실대로 답하고, 카드 거절·자동 환불은 막지 않음
 */
@DisplayName("토스 승인 차단기 통합 테스트")
class TossConfirmCircuitBreakerIntegrationTest extends TossHttpIntegrationTestSupport {

    private static final long AMOUNT = 10_000L;

    @Autowired
    private MoneyService moneyService;

    private Member member;

    @BeforeEach
    void setUp() {
        TOSS.reset();
        member = createMemberWithWallet("cb_");
    }

    @Test
    @DisplayName("시나리오 1 : 토스 승인이 연달아 실패하면, 그다음 충전은 토스를 부르지 않고 결제 시스템 장애로 답한다")
    void scenario1_openedBreakerRejectsBeforeCallingToss() {
        // given : 실패하는 충전 넷(재시도 포함 5xx 12번)이 설정의 최소 호출 수를 넘겨 차단기가 열림
        failedCharges(4);
        String orderId = prepareOrder();
        int requestsBefore = TOSS.requests();

        // when & then
        assertThatThrownBy(() -> charge(orderId))
                .satisfies(e -> assertCode(e, "PAYMENT_GATEWAY_UNAVAILABLE_503"));
        assertThat(TOSS.requests()).isEqualTo(requestsBefore);
    }

    @Test
    @DisplayName("시나리오 2 : 앞 시도가 실패한 뒤 차단기에 막힌 재전송은 결제 시스템 장애가 아니라 일시 오류로 답한다")
    void scenario2_retryBlockedAfterFailureIsTransient() {
        // given : 실패 9번(충전 셋의 재시도 포함). 다음 시도의 실패가 설정의 최소 호출 수에 닿아 열림
        failedCharges(3);
        String orderId = prepareOrder();
        TOSS.authenticated(orderId, Confirm.FAIL);
        int requestsBefore = TOSS.requests();

        // when & then : 첫 시도는 토스에 닿고, 재전송은 막힘
        assertThatThrownBy(() -> charge(orderId))
                .satisfies(e -> assertCode(e, "PAYMENT_GATEWAY_TRANSIENT_ERROR_503"));
        assertThat(TOSS.requests()).isEqualTo(requestsBefore + 1);
    }

    @Test
    @DisplayName("시나리오 3 : 카드 거절은 아무리 쌓여도 차단기를 열지 않는다")
    void scenario3_cardRejectionsDoNotOpenBreaker() {
        // given : 카드 거절 12번(설정의 최소 호출 수를 넘김)
        for (int i = 0; i < 12; i++) {
            String rejected = prepareOrder();
            TOSS.authenticated(rejected, Confirm.REJECT_CARD);
            assertThatThrownBy(() -> charge(rejected));
        }
        String orderId = prepareOrder();
        TOSS.authenticated(orderId, Confirm.APPROVE);

        // when
        charge(orderId);

        // then
        assertThat(tossConfirmCircuitBreaker.getState()).isEqualTo(CircuitBreaker.State.CLOSED);
        assertThat(paymentRepository.findByOrderId(orderId).orElseThrow().getStatus()).isEqualTo(PaymentStatus.SUCCESS);
    }

    @Test
    @DisplayName("시나리오 4 : 차단기가 열려도 자동 환불은 토스로 가서 돈을 돌려준다")
    void scenario4_refundGoesThroughOpenBreaker() {
        // given : 승인 뒤 입금이 실패하는 순간 차단기가 열림
        String orderId = prepareOrder();
        TOSS.authenticated(orderId, Confirm.APPROVE);
        doAnswer(inv -> {
            tossConfirmCircuitBreaker.transitionToOpenState();
            throw new DataAccessResourceFailureException("입금 DB 실패");
        }).when(walletService).depositMoney(anyLong(), anyLong());

        // when & then
        assertThatThrownBy(() -> charge(orderId))
                .satisfies(e -> assertCode(e, "PAYMENT_REFUNDED_AFTER_FAILURE_500"));
        assertThat(TOSS.executedCancels()).isEqualTo(1);
    }

    @Test
    @DisplayName("시나리오 5 : 차단기가 열리면 운영자에게 알림을 보낸다")
    void scenario5_openingBreakerAlertsOperator() {
        // when
        failedCharges(4);

        // then
        verify(paymentAlertNotifier).alertTossConfirmCircuitOpened();
    }

    private void failedCharges(int count) {
        for (int i = 0; i < count; i++) {
            String orderId = prepareOrder();
            TOSS.authenticated(orderId, Confirm.FAIL);
            assertThatThrownBy(() -> charge(orderId));
        }
    }

    private String prepareOrder() {
        return moneyService.prepareRecharge(new MoneyRechargeRequest(AMOUNT), member.getEmail()).orderId();
    }

    private void charge(String orderId) {
        moneyService.processRechargeSuccess(paymentKeyOf(orderId), orderId, AMOUNT, member.getEmail());
    }

    private static void assertCode(Throwable e, String code) {
        assertThat(e).isInstanceOf(BaseCustomException.class);
        assertThat(((BaseCustomException) e).getBaseCode().getCode()).isEqualTo(code);
    }
}
