package com.ureca.snac.integration;

import com.ureca.snac.asset.service.AssetRecorder;
import com.ureca.snac.common.BaseCode;
import com.ureca.snac.common.exception.BaseCustomException;
import com.ureca.snac.common.exception.ExternalApiException;
import com.ureca.snac.infra.fixture.TossResponseFixture;
import com.ureca.snac.member.entity.Member;
import com.ureca.snac.money.dto.MoneyRechargeRequest;
import com.ureca.snac.money.service.MoneyService;
import com.ureca.snac.payment.entity.PaymentStatus;
import com.ureca.snac.payment.port.out.PaymentGatewayPort;
import com.ureca.snac.payment.port.out.dto.PaymentCancelResult;
import com.ureca.snac.payment.service.PaymentInternalService;
import com.ureca.snac.payment.service.PaymentService;
import com.ureca.snac.support.IntegrationTestSupport;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DelegatingDataSource;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;

import javax.sql.DataSource;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.OffsetDateTime;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

/**
 * 토스 승인 뒤 입금이 실패할 때 환불 여부 (대사 끔)
 * <p>
 * 1. 커밋은 반영됐는데 응답 전에 끊기면 환불하지 않고 충전 성공으로 응답한다
 * 2. 커밋이 반영되기 전에 끊기면 환불하고 결제를 취소한다
 * 3. 결제를 환불 대상으로 잡지 못하면(DB 접근 실패) 환불하지 않고 대사에 맡긴다
 * 4. 승인하는 사이 결제가 이미 취소됐으면 토스 승인분을 환불한다
 * 5. 토스 환불이 실패하면 환불하지 못한 채 내부 오류로 응답한다
 * 6. 토스 환불 뒤 취소 표시만 실패해도 사용자 돈은 돌아갔으니 결제를 취소했다고 응답한다
 * 환불을 마쳤으면 사용자에게 결제를 취소했다고 응답한다(2, 4, 6)
 */
@DisplayName("토스 승인 뒤 입금 실패 환불 통합 테스트")
@Import(RechargeCommitFailureIntegrationTest.FailingCommitConfig.class)
@TestPropertySource(properties = "reconciliation.scheduler.cron=-")
class RechargeCommitFailureIntegrationTest extends IntegrationTestSupport {

    private static final Long AMOUNT = 10_000L;

    enum Drop { NONE, BEFORE_COMMIT, AFTER_COMMIT }

    // 입금의 마지막 단계가 끝난 스레드의 다음 커밋 한 번에만 끊김을 넣는다
    static final ThreadLocal<Drop> NEXT_COMMIT = ThreadLocal.withInitial(() -> Drop.NONE);

    @TestConfiguration
    static class FailingCommitConfig {
        @Bean
        static BeanPostProcessor failingCommitDataSource() {
            return new BeanPostProcessor() {
                @Override
                public Object postProcessAfterInitialization(Object bean, String name) {
                    if (!"dataSource".equals(name) || !(bean instanceof DataSource ds)) {
                        return bean;
                    }
                    return new DelegatingDataSource(ds) {
                        @Override
                        public Connection getConnection() throws SQLException {
                            return dropOnCommit(super.getConnection());
                        }
                    };
                }
            };
        }

        static Connection dropOnCommit(Connection real) {
            return (Connection) Proxy.newProxyInstance(Connection.class.getClassLoader(), new Class[]{Connection.class},
                    (proxy, method, args) -> {
                        Drop drop = NEXT_COMMIT.get();
                        if (method.getName().equals("commit") && drop != Drop.NONE) {
                            NEXT_COMMIT.set(Drop.NONE);
                            if (drop == Drop.AFTER_COMMIT) {
                                real.commit();
                            } else {
                                real.rollback();
                            }
                            throw new SQLException("Communications link failure", "08S01");
                        }
                        try {
                            return method.invoke(real, args);
                        } catch (InvocationTargetException e) {
                            throw e.getCause();
                        }
                    });
        }
    }

    @Autowired
    private MoneyService moneyService;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @MockitoBean
    private PaymentGatewayPort paymentGatewayPort;

    @MockitoSpyBean
    private AssetRecorder assetRecorder;

    @MockitoSpyBean
    private PaymentInternalService paymentInternalService;

    @MockitoSpyBean
    private PaymentService paymentService;

    private Member member;
    private String orderId;
    private String paymentKey;

    @BeforeEach
    void setUp() {
        member = createMemberWithWallet("commit_");
        orderId = moneyService.prepareRecharge(new MoneyRechargeRequest(AMOUNT), member.getEmail()).orderId();
        paymentKey = "pk_" + orderId;
        given(paymentGatewayPort.confirmPayment(anyString(), anyString(), anyLong()))
                .willReturn(TossResponseFixture.createConfirmResult(paymentKey));
        given(paymentGatewayPort.cancelPayment(anyString(), anyString()))
                .willReturn(new PaymentCancelResult(paymentKey, AMOUNT, OffsetDateTime.now(), "auto"));
    }

    @AfterEach
    void clearDrop() {
        NEXT_COMMIT.remove();
    }

    @Test
    @DisplayName("시나리오 1 : 커밋은 반영됐는데 응답 전에 끊기면 환불하지 않고 충전 성공으로 응답한다")
    void scenario1_committedButDroppedIsSuccess() {
        // given
        dropNextCommitAfterDeposit(Drop.AFTER_COMMIT);

        // when
        moneyService.processRechargeSuccess(paymentKey, orderId, AMOUNT, member.getEmail());

        // then
        verify(paymentGatewayPort, never()).cancelPayment(anyString(), anyString());
        assertThat(status()).isEqualTo(PaymentStatus.SUCCESS);
        assertThat(balance()).isEqualTo(AMOUNT);
    }

    @Test
    @DisplayName("시나리오 2 : 커밋이 반영되기 전에 끊기면 환불하고 결제를 취소한다")
    void scenario2_droppedBeforeCommitRefunds() {
        // given
        dropNextCommitAfterDeposit(Drop.BEFORE_COMMIT);

        // when & then
        assertThatThrownBy(() -> moneyService.processRechargeSuccess(paymentKey, orderId, AMOUNT, member.getEmail()))
                .satisfies(RechargeCommitFailureIntegrationTest::assertRefunded);
        verify(paymentGatewayPort).cancelPayment(anyString(), anyString());
        assertThat(status()).isEqualTo(PaymentStatus.CANCELED);
        assertThat(balance()).isZero();
    }

    @Test
    @DisplayName("시나리오 3 : 결제를 환불 대상으로 잡지 못하면 환불하지 않고 대사에 맡긴다")
    void scenario3_claimFailureLeavesToReconciliation() {
        // given : 입금은 반영되지 않았고, 환불 전에 결제를 잡으려는 순간 DB에 닿지 않는다
        dropNextCommitAfterDeposit(Drop.BEFORE_COMMIT);
        doThrow(new DataAccessResourceFailureException("DB down"))
                .when(paymentInternalService).claimForReconciliation(anyLong());

        // when & then
        assertThatThrownBy(() -> moneyService.processRechargeSuccess(paymentKey, orderId, AMOUNT, member.getEmail()))
                .satisfies(e -> assertCode(e, BaseCode.PAYMENT_INTERNAL_ERROR.getCode()));
        verify(paymentGatewayPort, never()).cancelPayment(anyString(), anyString());
        assertThat(status()).isEqualTo(PaymentStatus.PENDING);
        assertThat(balance()).isZero();
    }

    @Test
    @DisplayName("시나리오 4 : 승인하는 사이 결제가 이미 취소됐으면 토스 승인분을 환불한다")
    void scenario4_canceledDuringConfirmRefunds() {
        // given : 토스가 승인하는 사이 대사가 결제를 취소로 정리했다
        given(paymentGatewayPort.confirmPayment(anyString(), anyString(), anyLong())).willAnswer(inv -> {
            jdbcTemplate.update("UPDATE payment SET status = 'CANCELED' WHERE order_id = ?", orderId);
            return TossResponseFixture.createConfirmResult(paymentKey);
        });

        // when & then
        assertThatThrownBy(() -> moneyService.processRechargeSuccess(paymentKey, orderId, AMOUNT, member.getEmail()))
                .satisfies(RechargeCommitFailureIntegrationTest::assertRefunded);
        verify(paymentGatewayPort).cancelPayment(anyString(), anyString());
        assertThat(status()).isEqualTo(PaymentStatus.CANCELED);
        assertThat(balance()).isZero();
    }

    @Test
    @DisplayName("시나리오 5 : 토스 환불이 실패하면 환불하지 못한 채 내부 오류로 응답한다")
    void scenario5_refundFailureIsInternalError() {
        // given
        dropNextCommitAfterDeposit(Drop.BEFORE_COMMIT);
        given(paymentGatewayPort.cancelPayment(anyString(), anyString()))
                .willThrow(new ExternalApiException(BaseCode.PAYMENT_GATEWAY_API_ERROR));

        // when & then
        assertThatThrownBy(() -> moneyService.processRechargeSuccess(paymentKey, orderId, AMOUNT, member.getEmail()))
                .satisfies(e -> assertCode(e, BaseCode.PAYMENT_INTERNAL_ERROR.getCode()));
        assertThat(status()).isEqualTo(PaymentStatus.RECONCILING);
        assertThat(balance()).isZero();
    }

    @Test
    @DisplayName("시나리오 6 : 토스 환불 뒤 취소 표시만 실패해도 결제를 취소했다고 응답한다")
    void scenario6_refundedButMarkFailureIsRefunded() {
        // given
        dropNextCommitAfterDeposit(Drop.BEFORE_COMMIT);
        doThrow(new DataAccessResourceFailureException("DB down"))
                .when(paymentService).markAsCanceled(anyLong(), anyString());

        // when & then
        assertThatThrownBy(() -> moneyService.processRechargeSuccess(paymentKey, orderId, AMOUNT, member.getEmail()))
                .satisfies(RechargeCommitFailureIntegrationTest::assertRefunded);
        verify(paymentGatewayPort).cancelPayment(anyString(), anyString());
        assertThat(status()).isEqualTo(PaymentStatus.RECONCILING);
        assertThat(balance()).isZero();
    }

    private static void assertRefunded(Throwable e) {
        assertCode(e, "PAYMENT_REFUNDED_AFTER_FAILURE_500");
        assertThat(e).hasMessage("충전에 실패해 결제를 취소했습니다");
    }

    private static void assertCode(Throwable e, String code) {
        assertThat(e).isInstanceOf(BaseCustomException.class);
        assertThat(((BaseCustomException) e).getBaseCode().getCode()).isEqualTo(code);
    }

    private void dropNextCommitAfterDeposit(Drop drop) {
        doAnswer(inv -> {
            Object result = inv.callRealMethod();
            NEXT_COMMIT.set(drop);
            return result;
        }).when(assetRecorder).recordMoneyRecharge(anyLong(), anyLong(), anyLong(), anyLong());
    }

    private PaymentStatus status() {
        return paymentRepository.findByOrderId(orderId).orElseThrow().getStatus();
    }

    private long balance() {
        return walletRepository.findByMemberId(member.getId()).orElseThrow().getMoneyBalance();
    }
}
