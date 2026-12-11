package com.ureca.snac.integration;

import com.ureca.snac.common.exception.ExternalApiException;
import com.ureca.snac.member.entity.Member;
import com.ureca.snac.money.dto.MoneyRechargeRequest;
import com.ureca.snac.money.service.MoneyService;
import com.ureca.snac.payment.port.out.exception.GatewayDeclinedException;
import com.ureca.snac.support.FakeTossServer.Confirm;
import com.ureca.snac.support.TossHttpIntegrationTestSupport;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import static com.ureca.snac.common.BaseCode.PAYMENT_GATEWAY_CONFIG_ERROR;
import static com.ureca.snac.support.FakeTossServer.paymentKeyOf;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 목록 밖 토스 거절·가맹점 설정 오류 처리
 * 1. 잔액 부족 손님은 한 번 묻고 결제 거절 안내를 받는다 (장애 안내·재시도 대기 없음)
 * 2. 잔액 부족 손님이 몰려도 다음 손님은 토스에 묻는다 (차단기가 거절을 장애로 세지 않음)
 * 3. 가맹점 설정 오류는 한 번 묻고 설정 오류로 끝나며 운영자 알림이 보는 카운터에 남는다
 * 4. 처리 중 409를 받은 승인은 다시 물어 승인으로 끝난다 (진짜 결과를 놓치지 않음)
 */
@DisplayName("목록 밖 토스 거절 통합 테스트")
class TossConfirmDeclineIntegrationTest extends TossHttpIntegrationTestSupport {

    private static final long AMOUNT = 10_000L;

    @Autowired
    private MoneyService moneyService;

    @Autowired
    private MeterRegistry meterRegistry;

    private Member member;

    @BeforeEach
    void setUp() {
        TOSS.reset();
        member = createMemberWithWallet("decline_");
    }

    @Test
    @DisplayName("시나리오 1 : 잔액 부족으로 끝난 주문은 토스를 한 번만 부르고 결제 거절로 끝난다")
    void scenario1_cardDeclinedAskedOnce() {
        // given
        String orderId = prepareOrder();
        TOSS.authenticated(orderId, Confirm.CARD_DECLINED);

        // when & then
        assertThatThrownBy(() -> charge(orderId)).isInstanceOf(GatewayDeclinedException.class);
        assertThat(TOSS.requests()).isEqualTo(1);
    }

    @Test
    @DisplayName("시나리오 2 : 잔액 부족 손님이 연달아 4명 와도 다음 손님은 토스에 묻는다")
    void scenario2_declinesDoNotOpenBreaker() {
        // given : 거절을 장애로 세고 다시 묻는다면 차단기가 열리는 수
        for (int i = 0; i < 4; i++) {
            String declined = prepareOrder();
            TOSS.authenticated(declined, Confirm.CARD_DECLINED);
            assertThatThrownBy(() -> charge(declined));
        }
        String next = prepareOrder();
        TOSS.authenticated(next, Confirm.REJECT_CARD);
        int before = TOSS.requests();

        // when
        assertThatThrownBy(() -> charge(next));

        // then
        assertThat(TOSS.requests() - before).isEqualTo(1);
    }

    @Test
    @DisplayName("시나리오 3 : 가맹점 설정 오류로 끝난 주문은 토스를 한 번 부르고 merchant_config 1이다")
    void scenario3_merchantConfigAskedOnceAndCounted() {
        // given
        double before = count("merchant_config", "NOT_REGISTERED_BUSINESS");
        String orderId = prepareOrder();
        TOSS.authenticated(orderId, Confirm.MERCHANT_CONFIG);

        // when & then
        assertThatThrownBy(() -> charge(orderId))
                .isInstanceOf(ExternalApiException.class)
                .hasFieldOrPropertyWithValue("baseCode", PAYMENT_GATEWAY_CONFIG_ERROR);
        assertThat(TOSS.requests()).isEqualTo(1);
        assertThat(count("merchant_config", "NOT_REGISTERED_BUSINESS") - before).isEqualTo(1.0);
    }

    @Test
    @DisplayName("시나리오 4 : 처리 중 409를 받은 승인은 다시 물어 승인으로 끝난다")
    void scenario4_processingAnswerIsRetried() {
        // given
        double before = count("approved", "NONE");
        String orderId = prepareOrder();
        TOSS.authenticated(orderId, Confirm.PROCESSING_THEN_APPROVE);

        // when
        charge(orderId);

        // then
        assertThat(TOSS.requests()).isEqualTo(2);
        assertThat(count("approved", "NONE") - before).isEqualTo(1.0);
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
