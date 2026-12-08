package com.ureca.snac.integration;

import com.ureca.snac.common.exception.BaseCustomException;
import com.ureca.snac.member.entity.Member;
import com.ureca.snac.money.dto.MoneyRechargeRequest;
import com.ureca.snac.money.service.MoneyService;
import com.ureca.snac.support.FakeTossServer.Confirm;
import com.ureca.snac.support.TossHttpIntegrationTestSupport;
import io.github.resilience4j.bulkhead.Bulkhead;
import io.github.resilience4j.bulkhead.BulkheadConfig;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import java.time.Duration;
import java.util.concurrent.CompletableFuture;

import static com.ureca.snac.support.FakeTossServer.paymentKeyOf;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;

/**
 * 토스 승인 동시 상한: 넘친 충전은 토스를 부르지 않고 바로 답해 요청 스레드를 남김
 */
@DisplayName("토스 승인 동시 상한 통합 테스트")
class TossConfirmBulkheadIntegrationTest extends TossHttpIntegrationTestSupport {

    private static final long AMOUNT = 10_000L;

    @Autowired
    private MoneyService moneyService;

    @Autowired
    private Bulkhead tossConfirmBulkhead;

    private BulkheadConfig original;
    private Member member;

    // 설정의 상한을 채우려면 그만큼 승인이 동시에 매달려야 해서, 이 테스트에서만 상한을 1로 줄임
    @BeforeEach
    void setUp() {
        TOSS.reset();
        original = tossConfirmBulkhead.getBulkheadConfig();
        tossConfirmBulkhead.changeConfig(BulkheadConfig.from(original).maxConcurrentCalls(1).build());
        member = createMemberWithWallet("bh_");
    }

    @AfterEach
    void restore() {
        tossConfirmBulkhead.changeConfig(original);
    }

    @Test
    @DisplayName("시나리오 1 : 동시에 토스를 기다리는 승인이 상한에 닿으면, 넘친 충전은 토스를 부르지 않고 결제 시스템 장애로 답한다")
    void scenario1_overflowRejectedBeforeCallingToss() {
        // given : 첫 충전이 토스 답을 2초 기다리는 중
        TOSS.hangConfirms(Duration.ofSeconds(2));
        String first = prepareOrder();
        TOSS.authenticated(first, Confirm.APPROVE);
        CompletableFuture<Void> waiting = CompletableFuture.runAsync(() -> charge(first));
        await().atMost(Duration.ofSeconds(2)).until(() -> TOSS.requests() == 1);
        String second = prepareOrder();

        // when & then
        assertThatThrownBy(() -> charge(second))
                .satisfies(e -> assertCode(e, "PAYMENT_GATEWAY_UNAVAILABLE_503"));
        assertThat(TOSS.requests()).isEqualTo(1);
        waiting.join();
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
