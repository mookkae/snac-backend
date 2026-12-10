package com.ureca.snac.integration;

import com.ureca.snac.common.exception.BaseCustomException;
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
import io.github.resilience4j.bulkhead.Bulkhead;
import io.github.resilience4j.bulkhead.BulkheadConfig;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;

import static com.ureca.snac.support.FakeTossServer.paymentKeyOf;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;

/**
 * 사용자 취소의 토스 상한·차단기 공유
 * 1. 사용자 취소가 연달아 실패하면 차단기가 열려 충전도 멈춘다: 취소와 승인이 토스 장애를 하나로 본다
 * 2. 차단기가 열려 있으면 사용자 취소는 토스를 부르지 않고 장애로 답하며 머니를 묶지 않는다: 오래 기다리게 하지 않고 사실대로
 * 3. 승인이 상한을 채우면 사용자 취소도 토스를 부르지 않는다: 토스를 기다리는 자리를 한 몫으로 세어 다른 기능 몫을 남김
 * 4. 앞 시도가 토스에 닿은 뒤 막힌 사용자 취소는 처리 중으로 남는다: 토스가 취소했을 수 있어 머니를 풀지 않음
 * 5. 사용자 취소가 목록에 없는 4xx로 거절돼도 차단기는 열리지 않는다: 거절은 토스 장애가 아님
 * 6. 목록에 없는 4xx로 거절된 사용자 취소는 토스에 다시 보내지 않는다: 같은 키로 다시 보내도 같은 거절이 옴
 */
@DisplayName("사용자 취소 토스 상한·차단기 공유 통합 테스트")
class TossCancelSharedLimitIntegrationTest extends TossHttpIntegrationTestSupport {

    private static final long AMOUNT = 10_000L;
    private static final AtomicInteger SEQ = new AtomicInteger();

    @Autowired
    private PaymentService paymentService;

    @Autowired
    private MoneyService moneyService;

    @Autowired
    private Bulkhead tossBulkhead;

    @Autowired
    private CircuitBreaker tossCircuitBreaker;

    private Member charger;

    @BeforeEach
    void setUp() {
        TOSS.reset();
        tossCircuitBreaker.reset();
        charger = createMemberWithWallet("share_c" + SEQ.incrementAndGet() + "_");
    }

    @Test
    @DisplayName("시나리오 1 : 사용자 취소가 토스에서 연달아 실패하면 차단기가 열려, 그다음 충전도 토스를 부르지 않는다")
    void scenario1_cancelFailuresOpenSharedBreaker() {
        // given : 취소 넷이 각각 재시도 포함 3번씩 5xx. 실패 12번이 설정의 최소 호출 수를 넘김
        TOSS.failFirstCancels(12);
        for (int i = 0; i < 4; i++) {
            cancel(chargedPayment(newMember()));
        }
        String orderId = prepareOrder();
        int requestsBefore = TOSS.requests();

        // when & then
        assertThatThrownBy(() -> charge(orderId))
                .satisfies(e -> assertCode(e, "PAYMENT_GATEWAY_UNAVAILABLE_503"));
        assertThat(TOSS.requests()).isEqualTo(requestsBefore);
    }

    @Test
    @DisplayName("시나리오 2 : 차단기가 열려 있으면 사용자 취소는 토스를 부르지 않고 결제 시스템 장애로 답하며, 머니를 묶지 않는다")
    void scenario2_openBreakerRejectsCancelAndReleasesMoney() {
        // given
        Member member = newMember();
        Payment payment = chargedPayment(member);
        tossCircuitBreaker.transitionToOpenState();
        int requestsBefore = TOSS.requests();

        // when & then
        assertThatThrownBy(() -> cancel(payment))
                .satisfies(e -> assertCode(e, "PAYMENT_CANCEL_GATEWAY_UNAVAILABLE_503"));
        assertThat(TOSS.requests()).isEqualTo(requestsBefore);
        assertThat(status(payment)).isEqualTo(PaymentStatus.SUCCESS);
        assertThat(balance(member)).isEqualTo(AMOUNT);
        assertThat(frozen(member)).isZero();
    }

    @Test
    @DisplayName("시나리오 3 : 토스를 기다리는 승인이 상한을 채우면, 사용자 취소도 토스를 부르지 않고 결제 시스템 장애로 답한다")
    void scenario3_fullSharedLimitRejectsCancel() {
        // given : 설정의 상한을 채우려면 그만큼 매달려야 해서 이 테스트에서만 상한을 1로 줄임
        BulkheadConfig original = tossBulkhead.getBulkheadConfig();
        tossBulkhead.changeConfig(BulkheadConfig.from(original).maxConcurrentCalls(1).build());
        try {
            Member member = newMember();
            Payment payment = chargedPayment(member);
            TOSS.hangConfirms(Duration.ofSeconds(2));
            String first = prepareOrder();
            int requestsBefore = TOSS.requests();
            CompletableFuture<Void> waiting = CompletableFuture.runAsync(() -> charge(first));
            await().atMost(Duration.ofSeconds(2)).until(() -> TOSS.requests() == requestsBefore + 1);

            // when & then
            assertThatThrownBy(() -> cancel(payment))
                    .satisfies(e -> assertCode(e, "PAYMENT_CANCEL_GATEWAY_UNAVAILABLE_503"));
            assertThat(TOSS.executedCancels()).isZero();
            assertThat(frozen(member)).isZero();
            waiting.join();
        } finally {
            tossBulkhead.changeConfig(original);
        }
    }

    @Test
    @DisplayName("시나리오 4 : 앞 시도가 토스에 닿은 뒤 막힌 사용자 취소는 처리 중으로 남고 머니는 동결된 채다")
    void scenario4_blockedRetryStaysProcessing() {
        // given : 앞 취소 셋이 3번씩 5xx(실패 9번). 다음 취소의 첫 시도 5xx가 설정의 최소 호출 수에 닿아 차단기가 열리고, 재전송은 막힘
        TOSS.failFirstCancels(10);
        for (int i = 0; i < 3; i++) {
            cancel(chargedPayment(newMember()));
        }
        Member member = newMember();
        Payment payment = chargedPayment(member);

        // when
        boolean processing = cancel(payment);

        // then : 첫 시도가 토스에 닿아 결과를 모르니 풀지 않음
        assertThat(processing).isTrue();
        assertThat(status(payment)).isEqualTo(PaymentStatus.CANCEL_REQUESTED);
        assertThat(frozen(member)).isEqualTo(AMOUNT);
    }

    @Test
    @DisplayName("시나리오 5 : 사용자 취소가 목록에 없는 4xx로 연달아 거절돼도 차단기가 열리지 않아, 그다음 충전과 다른 취소는 토스에 닿는다")
    void scenario5_unlistedRejectsDoNotOpenBreaker() {
        // given : 장애로 3번씩 셌다면 실패 12번으로 설정의 최소 호출 수를 넘었을 수
        TOSS.rejectCancels("NOT_AVAILABLE_BANK");
        for (int i = 0; i < 4; i++) {
            cancel(chargedPayment(newMember()));
        }
        TOSS.rejectCancels(null);
        String orderId = prepareOrder();
        Payment other = chargedPayment(newMember());

        // when
        charge(orderId);
        boolean processing = cancel(other);

        // then
        assertThat(processing).isFalse();
        assertThat(TOSS.status(orderId)).isEqualTo("DONE");
        assertThat(TOSS.executedCancels()).isEqualTo(1);
    }

    @Test
    @DisplayName("시나리오 6 : 목록에 없는 4xx로 거절된 사용자 취소는 토스에 다시 보내지 않는다")
    void scenario6_unlistedRejectIsNotRetried() {
        // given
        TOSS.rejectCancels("NOT_AVAILABLE_BANK");
        Payment payment = chargedPayment(newMember());
        int requestsBefore = TOSS.requests();

        // when
        cancel(payment);

        // then
        assertThat(TOSS.requests()).isEqualTo(requestsBefore + 1);
    }

    private Member newMember() {
        return createMemberWithWallet("share_m" + SEQ.incrementAndGet() + "_");
    }

    // 1만 원이 충전된 SUCCESS 결제. 가짜 토스에도 승인된 결제로 둠
    private Payment chargedPayment(Member member) {
        String orderId = "snac_order_" + SEQ.incrementAndGet() + "_" + System.nanoTime();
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

    private boolean cancel(Payment payment) {
        return paymentService.cancelPayment(payment.getPaymentKey(), "고객 요청", payment.getMember().getEmail()).processing();
    }

    private String prepareOrder() {
        return moneyService.prepareRecharge(new MoneyRechargeRequest(AMOUNT), charger.getEmail()).orderId();
    }

    private void charge(String orderId) {
        moneyService.processRechargeSuccess(paymentKeyOf(orderId), orderId, AMOUNT, charger.getEmail());
    }

    private PaymentStatus status(Payment payment) {
        return paymentRepository.findById(payment.getId()).orElseThrow().getStatus();
    }

    private long balance(Member member) {
        return walletRepository.findByMemberId(member.getId()).orElseThrow().getMoneyBalance();
    }

    private long frozen(Member member) {
        Wallet wallet = walletRepository.findByMemberId(member.getId()).orElseThrow();
        return wallet.getMoneyOwned() - wallet.getMoneyBalance();
    }

    private static void assertCode(Throwable e, String code) {
        assertThat(e).isInstanceOf(BaseCustomException.class);
        assertThat(((BaseCustomException) e).getBaseCode().getCode()).isEqualTo(code);
    }
}
