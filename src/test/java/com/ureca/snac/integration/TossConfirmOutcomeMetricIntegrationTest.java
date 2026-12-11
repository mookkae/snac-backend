package com.ureca.snac.integration;

import com.ureca.snac.member.entity.Member;
import com.ureca.snac.money.dto.MoneyRechargeRequest;
import com.ureca.snac.money.service.MoneyService;
import com.ureca.snac.support.FakeTossServer.Confirm;
import com.ureca.snac.support.TossHttpIntegrationTestSupport;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import static com.ureca.snac.support.FakeTossServer.paymentKeyOf;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 충전 승인 결과 세기: 결제사 쪽 오류 알림이 보는 카운터
 * 1. 5xx로 끝난 주문은 시도가 여럿이어도 한 번 센다 (손님 수로 세야 알림이 손님 실패를 말한다)
 * 2. 끊겼다가 재시도로 승인되면 오류로 세지 않는다 (손님은 성공)
 * 3. 카드사 오류 400은 결제사 쪽 오류로 센다 (상태로 가르면 놓침)
 * 4. 은행 시간 밖 403은 손님 쪽 거절로 센다 (알림이 울리면 안 됨)
 */
@DisplayName("충전 승인 결과 세기 통합 테스트")
class TossConfirmOutcomeMetricIntegrationTest extends TossHttpIntegrationTestSupport {

    private static final long AMOUNT = 10_000L;

    @Autowired
    private MoneyService moneyService;

    @Autowired
    private MeterRegistry meterRegistry;

    private Member member;

    @BeforeEach
    void setUp() {
        TOSS.reset();
        member = createMemberWithWallet("outcome_");
    }

    @Test
    @DisplayName("시나리오 1 : 5xx로 끝난 주문 하나는 시도 3번이어도 provider_error 1이다")
    void scenario1_failedOrderCountedOnce() {
        // given
        double before = count("provider_error", "FAILED_INTERNAL_SYSTEM_PROCESSING");
        String orderId = prepareOrder();
        TOSS.authenticated(orderId, Confirm.FAIL);

        // when
        assertThatThrownBy(() -> charge(orderId));

        // then
        assertThat(count("provider_error", "FAILED_INTERNAL_SYSTEM_PROCESSING") - before).isEqualTo(1.0);
    }

    @Test
    @DisplayName("시나리오 2 : 응답 없이 끊겼다가 재시도로 승인되면 approved 1이고 provider_error는 0이다")
    void scenario2_droppedThenApprovedIsNotAnError() {
        // given
        double approvedBefore = count("approved", "NONE");
        double errorBefore = count("provider_error", "NO_RESPONSE");
        String orderId = prepareOrder();
        TOSS.authenticated(orderId, Confirm.APPROVE);
        TOSS.dropFirstResponse("confirm");

        // when
        charge(orderId);

        // then
        assertThat(count("approved", "NONE") - approvedBefore).isEqualTo(1.0);
        assertThat(count("provider_error", "NO_RESPONSE") - errorBefore).isZero();
    }

    @Test
    @DisplayName("시나리오 3 : 카드사 오류 400으로 끝난 주문은 provider_error 1이다")
    void scenario3_cardCompanyErrorIsProviderError() {
        // given
        double before = count("provider_error", "CARD_PROCESSING_ERROR");
        String orderId = prepareOrder();
        TOSS.authenticated(orderId, Confirm.CARD_PROCESSING_ERROR);

        // when
        assertThatThrownBy(() -> charge(orderId));

        // then
        assertThat(count("provider_error", "CARD_PROCESSING_ERROR") - before).isEqualTo(1.0);
    }

    @Test
    @DisplayName("시나리오 4 : 은행 시간 밖 403으로 끝난 주문은 declined 1이고 provider_error는 늘지 않는다")
    void scenario4_bankClosedIsDeclined() {
        // given
        double declinedBefore = count("declined", "NOT_AVAILABLE_BANK");
        double errorBefore = count("provider_error", "NOT_AVAILABLE_BANK");
        String orderId = prepareOrder();
        TOSS.authenticated(orderId, Confirm.BANK_CLOSED);

        // when
        assertThatThrownBy(() -> charge(orderId));

        // then
        assertThat(count("declined", "NOT_AVAILABLE_BANK") - declinedBefore).isEqualTo(1.0);
        assertThat(count("provider_error", "NOT_AVAILABLE_BANK") - errorBefore).isZero();
    }

    private double count(String outcome, String code) {
        Counter counter = meterRegistry.find("toss_confirm_outcome_total")
                .tags("outcome", outcome, "code", code).counter();
        return counter == null ? 0 : counter.count();
    }

    private String prepareOrder() {
        return moneyService.prepareRecharge(new MoneyRechargeRequest(AMOUNT), member.getEmail()).orderId();
    }

    private void charge(String orderId) {
        moneyService.processRechargeSuccess(paymentKeyOf(orderId), orderId, AMOUNT, member.getEmail());
    }
}
