package com.ureca.snac.money.service;

import com.ureca.snac.common.exception.BaseCustomException;
import com.ureca.snac.member.entity.Member;
import com.ureca.snac.member.repository.MemberRepository;
import com.ureca.snac.payment.port.out.PaymentGatewayPort;
import com.ureca.snac.payment.service.PaymentInternalService;
import com.ureca.snac.payment.service.PaymentService;
import com.ureca.snac.support.fixture.MemberFixture;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.transaction.CannotCreateTransactionException;

import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

/**
 * 충전 검증 단계에서 DB 커넥션을 못 빌리면, 토스를 부르지 않고 결제가 진행되지 않았다고 답하는지
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("충전 검증 DB 실패 단위 테스트")
class MoneyServiceDbUnavailableTest {

    private static final String ORDER_ID = "snac_order_test_123";
    private static final String PAYMENT_KEY = "test_payment_key";
    private static final Long AMOUNT = 10000L;

    @Mock
    private PaymentService paymentService;

    @Mock
    private PaymentInternalService paymentInternalService;

    @Mock
    private PaymentGatewayPort paymentGatewayPort;

    @Mock
    private MoneyDepositorRetryFacade moneyDepositorRetryFacade;

    @Mock
    private ApplicationEventPublisher eventPublisher;

    @Mock
    private MemberRepository memberRepository;

    private MoneyServiceImpl moneyService;
    private Member member;

    @BeforeEach
    void setUp() {
        moneyService = new MoneyServiceImpl(paymentService, paymentInternalService, paymentGatewayPort,
                moneyDepositorRetryFacade, eventPublisher, new SimpleMeterRegistry(), memberRepository);
        member = MemberFixture.createMember(1L);
        given(memberRepository.findByEmail(member.getEmail())).willReturn(Optional.of(member));
    }

    // 검증 트랜잭션이 커넥션을 못 빌림: 토스 승인 전이라 돈이 빠지지 않았다
    @Test
    @DisplayName("검증 단계에서 DB 커넥션을 못 빌리면 토스를 부르지 않고 결제가 진행되지 않았다고 답한다")
    void validationDbFailureIsNotProceeded() {
        // given
        given(paymentService.findAndValidateForConfirmation(ORDER_ID, PAYMENT_KEY, AMOUNT, member.getId()))
                .willThrow(new CannotCreateTransactionException("Could not open JPA EntityManager for transaction"));

        // when & then
        assertThatThrownBy(() -> moneyService.processRechargeSuccess(PAYMENT_KEY, ORDER_ID, AMOUNT, member.getEmail()))
                .satisfies(e -> {
                    assertThat(e).isInstanceOf(BaseCustomException.class);
                    assertThat(((BaseCustomException) e).getBaseCode().getCode()).isEqualTo("PAYMENT_NOT_PROCEEDED_503");
                });
        verify(paymentGatewayPort, never()).confirmPayment(anyString(), anyString(), anyLong());
    }

    // 충전은 회원 조회부터 DB를 써서, 검증보다 먼저 커넥션을 못 빌릴 수 있다
    @Test
    @DisplayName("회원 조회 단계에서 DB 커넥션을 못 빌려도 토스를 부르지 않고 결제가 진행되지 않았다고 답한다")
    void memberLookupDbFailureIsNotProceeded() {
        // given
        given(memberRepository.findByEmail(member.getEmail()))
                .willThrow(new DataAccessResourceFailureException("Unable to acquire JDBC Connection"));

        // when & then
        assertThatThrownBy(() -> moneyService.processRechargeSuccess(PAYMENT_KEY, ORDER_ID, AMOUNT, member.getEmail()))
                .satisfies(e -> {
                    assertThat(e).isInstanceOf(BaseCustomException.class);
                    assertThat(((BaseCustomException) e).getBaseCode().getCode()).isEqualTo("PAYMENT_NOT_PROCEEDED_503");
                });
        verify(paymentGatewayPort, never()).confirmPayment(anyString(), anyString(), anyLong());
    }
}
