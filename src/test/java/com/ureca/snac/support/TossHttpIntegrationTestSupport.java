package com.ureca.snac.support;

import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.beans.factory.annotation.Autowired;
import com.ureca.snac.payment.service.PaymentAlertNotifier;
import com.ureca.snac.wallet.service.WalletService;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;

/** 실제 어댑터로 가짜 토스 HTTP 서버와 통신하는 통합 테스트. 하위 클래스가 컨텍스트 하나를 함께 쓴다 */
@TestPropertySource(properties = {
        "reconciliation.scheduler.cron=-",
        "reconciliation.scheduler.stale-threshold-minutes=0",
        "retry.toss.delay=10"
})
public abstract class TossHttpIntegrationTestSupport extends IntegrationTestSupport {

    protected static final FakeTossServer TOSS = new FakeTossServer();

    @DynamicPropertySource
    static void tossUrl(DynamicPropertyRegistry registry) {
        registry.add("payments.toss.url", TOSS::url);
    }

    @MockitoSpyBean
    protected WalletService walletService;

    @MockitoSpyBean
    protected PaymentAlertNotifier paymentAlertNotifier;

    @Autowired
    protected CircuitBreaker tossConfirmCircuitBreaker;

    // 차단기는 컨텍스트에 하나라 앞 테스트의 실패가 쌓여 열린 채 넘어오지 않게
    @BeforeEach
    void resetTossConfirmCircuitBreaker() {
        tossConfirmCircuitBreaker.reset();
    }
}
