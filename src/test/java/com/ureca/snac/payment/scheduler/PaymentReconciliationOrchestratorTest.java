package com.ureca.snac.payment.scheduler;

import com.ureca.snac.common.exception.ExternalApiException;
import com.ureca.snac.common.notification.SlackNotifier;
import com.ureca.snac.common.notification.dto.SlackField;
import com.ureca.snac.common.notification.dto.SlackMessage;
import com.ureca.snac.member.entity.Member;
import com.ureca.snac.payment.entity.Payment;
import com.ureca.snac.payment.entity.PaymentStatus;
import com.ureca.snac.payment.exception.AlreadyCanceledPaymentException;
import com.ureca.snac.payment.port.out.PaymentGatewayPort;
import com.ureca.snac.payment.port.out.dto.GatewayPaymentStatus;
import com.ureca.snac.payment.port.out.dto.PaymentInquiryResult;
import com.ureca.snac.payment.port.out.exception.GatewayNotCancelableException;
import com.ureca.snac.payment.port.out.exception.GatewayTransientException;
import com.ureca.snac.payment.service.PaymentAlertNotifier;
import com.ureca.snac.payment.service.PaymentInternalService;
import com.ureca.snac.support.fixture.MemberFixture;

import java.time.Clock;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import com.ureca.snac.support.fixture.PaymentFixture;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import static com.ureca.snac.common.BaseCode.PAYMENT_GATEWAY_API_ERROR;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
@DisplayName("PaymentReconciliationOrchestrator 단위 테스트")
class PaymentReconciliationOrchestratorTest {

    private PaymentReconciliationOrchestrator orchestrator;

    @Mock
    private PaymentGatewayPort paymentGatewayPort;

    @Mock
    private PaymentInternalService paymentInternalService;

    @Mock
    private PaymentAlertNotifier paymentAlertNotifier;

    private final Member member = MemberFixture.createMember(1L);

    private final Clock clock = Clock.system(ZoneId.of("Asia/Seoul"));

    @BeforeEach
    void setUp() {
        orchestrator = new PaymentReconciliationOrchestrator(
                paymentGatewayPort,
                paymentInternalService,
                paymentAlertNotifier,
                clock
        );
    }

    @Nested
    @DisplayName("PENDING 대사 처리")
    class ReconcilePendingTest {

        @Test
        @DisplayName("토스 DONE -> 토스 취소 + 로컬 취소 + 알림")
        void shouldCancelDonePaymentOnToss() {
            Payment payment = createPending(1L, "order_1");
            given(paymentGatewayPort.inquirePayment("pk_1"))
                    .willReturn(tossResponse("pk_1", "order_1", "DONE"));
            given(paymentInternalService.claimForReconciliation(1L)).willReturn(true);
            given(paymentInternalService.cancelPendingPayment(eq(1L), anyString())).willReturn(true);

            orchestrator.reconcile(payment);

            verify(paymentGatewayPort).cancelPaymentAttempt(eq("pk_1"), anyString(), anyString());
            verify(paymentInternalService).cancelPendingPayment(eq(1L), anyString());
            verify(paymentAlertNotifier).alertReconciliationAutoCanceled(1L, "order_1", payment.getAmount(), "pk_1");
        }

        @Test
        @DisplayName("토스 DONE -> 로컬 취소 실패 -> critical 알림")
        void shouldAlertCriticalWhenLocalCancelFails() {
            Payment payment = createPending(2L, "order_2");
            given(paymentGatewayPort.inquirePayment("pk_2"))
                    .willReturn(tossResponse("pk_2", "order_2", "DONE"));
            given(paymentInternalService.claimForReconciliation(2L)).willReturn(true);
            given(paymentInternalService.cancelPendingPayment(eq(2L), anyString()))
                    .willThrow(new RuntimeException("DB connection lost"));

            orchestrator.reconcile(payment);

            verify(paymentAlertNotifier).alertReconciliationCancelFailed(
                    eq(2L), eq("order_2"), eq(payment.getAmount()), eq("pk_2"), eq("DB connection lost"));
        }

        @Test
        @DisplayName("토스 CANCELED -> 로컬만 취소")
        void shouldCancelLocallyForCanceledTossPayment() {
            Payment payment = createPending(3L, "order_3");
            given(paymentGatewayPort.inquirePayment("pk_3"))
                    .willReturn(tossResponseNoKey("order_3", "CANCELED"));

            orchestrator.reconcile(payment);

            verify(paymentInternalService).cancelPendingPayment(eq(3L), contains("CANCELED"));
            verify(paymentGatewayPort, never()).cancelPaymentAttempt(anyString(), anyString(), anyString());
        }

        @Test
        @DisplayName("토스 조회 GatewayTransientException -> 스킵")
        void shouldSkipOnRetryableException() {
            Payment payment = createPending(4L, "order_4");
            given(paymentGatewayPort.inquirePayment("pk_4"))
                    .willThrow(new GatewayTransientException(new RuntimeException("timeout")));

            orchestrator.reconcile(payment);

            verify(paymentInternalService, never()).cancelPendingPayment(anyLong(), anyString());
            verifyNoInteractions(paymentAlertNotifier);
        }

        @Test
        @DisplayName("토스 DONE -> Toss 취소 AlreadyCanceledException -> 로컬 취소 진행")
        void shouldCancelLocallyWhenTossAlreadyCanceled() {
            Payment payment = createPending(6L, "order_6");
            given(paymentGatewayPort.inquirePayment("pk_6"))
                    .willReturn(tossResponse("pk_6", "order_6", "DONE"));
            given(paymentInternalService.claimForReconciliation(6L)).willReturn(true);
            doThrow(new AlreadyCanceledPaymentException())
                    .when(paymentGatewayPort).cancelPaymentAttempt(eq("pk_6"), anyString(), anyString());
            given(paymentInternalService.cancelPendingPayment(eq(6L), anyString())).willReturn(true);

            orchestrator.reconcile(payment);

            verify(paymentInternalService).cancelPendingPayment(eq(6L), anyString());
            verify(paymentAlertNotifier).alertReconciliationAutoCanceled(6L, "order_6", payment.getAmount(), "pk_6");
        }

        @Test
        @DisplayName("토스 DONE -> Toss 취소 GatewayTransientException -> 스킵")
        void shouldSkipWhenTossCancelRetryable() {
            Payment payment = createPending(7L, "order_7");
            given(paymentGatewayPort.inquirePayment("pk_7"))
                    .willReturn(tossResponse("pk_7", "order_7", "DONE"));
            given(paymentInternalService.claimForReconciliation(7L)).willReturn(true);
            doThrow(new GatewayTransientException(new RuntimeException("timeout")))
                    .when(paymentGatewayPort).cancelPaymentAttempt(eq("pk_7"), anyString(), anyString());

            orchestrator.reconcile(payment);

            verify(paymentInternalService, never()).cancelPendingPayment(anyLong(), anyString());
            verifyNoInteractions(paymentAlertNotifier);
        }

        @Test
        @DisplayName("대사 환불이 거절되면 운영자는 돈이 묶여 있다는 CRITICAL 알림을 받는다")
        void alertsUnrefundedRechargeWhenTossRejectsRefund() {
            // given
            SlackNotifier slackNotifier = mock(SlackNotifier.class);
            orchestrator = new PaymentReconciliationOrchestrator(
                    paymentGatewayPort, paymentInternalService, new PaymentAlertNotifier(slackNotifier), clock);
            Payment payment = createPending(8L, "order_8");
            given(paymentGatewayPort.inquirePayment("pk_8"))
                    .willReturn(tossResponse("pk_8", "order_8", "DONE"));
            given(paymentInternalService.claimForReconciliation(8L)).willReturn(true);
            doThrow(new GatewayNotCancelableException())
                    .when(paymentGatewayPort).cancelPaymentAttempt(eq("pk_8"), anyString(), anyString());

            // when
            orchestrator.reconcile(payment);

            // then
            verify(paymentInternalService, never()).cancelPendingPayment(anyLong(), anyString());
            ArgumentCaptor<SlackMessage> message = ArgumentCaptor.forClass(SlackMessage.class);
            verify(slackNotifier).sendAsync(message.capture());
            assertThat(message.getValue().text()).startsWith("CRITICAL");
            assertThat(message.getValue().attachments().get(0).fields())
                    .extracting(SlackField::value)
                    .contains("8", "pk_8", "order_8")
                    .noneMatch(value -> value.contains("복구 완료"))
                    .anyMatch(value -> value.contains("RECONCILING"))
                    .anyMatch(value -> value.contains("먼저 Payment를 CANCELED로"));
        }

        @Test
        @DisplayName("토스 DONE -> Toss 취소 ExternalApiException -> Fail-Safe 알림")
        void shouldAlertAndRetryNextCycleWhenTossCancelUnclassifiable() {
            Payment payment = createPending(9L, "order_9");
            given(paymentGatewayPort.inquirePayment("pk_9"))
                    .willReturn(tossResponse("pk_9", "order_9", "DONE"));
            given(paymentInternalService.claimForReconciliation(9L)).willReturn(true);
            doThrow(new ExternalApiException(PAYMENT_GATEWAY_API_ERROR, "UNKNOWN_ERROR"))
                    .when(paymentGatewayPort).cancelPaymentAttempt(eq("pk_9"), anyString(), anyString());

            orchestrator.reconcile(payment);

            verify(paymentAlertNotifier).alertReconciliationCancelFailed(
                    eq(9L), eq("order_9"), eq(payment.getAmount()), eq("pk_9"), anyString());
            verify(paymentInternalService, never()).cancelPendingPayment(anyLong(), anyString());
        }

        @Test
        @DisplayName("토스 DONE -> 차지 실패(승인 요청이 먼저 확정) -> 토스 취소 없이 물러남")
        void shouldRetreatWithoutRefundWhenClaimFails() {
            Payment payment = createPending(19L, "order_19");
            given(paymentGatewayPort.inquirePayment("pk_19"))
                    .willReturn(tossResponse("pk_19", "order_19", "DONE"));
            given(paymentInternalService.claimForReconciliation(19L)).willReturn(false);

            orchestrator.reconcile(payment);

            verify(paymentGatewayPort, never()).cancelPaymentAttempt(anyString(), anyString(), anyString());
            verify(paymentInternalService, never()).cancelPendingPayment(anyLong(), anyString());
            verifyNoInteractions(paymentAlertNotifier);
        }

        @Test
        @DisplayName("토스 진행 중 상태(WAITING_FOR_DEPOSIT) -> 스킵")
        void shouldSkipInProgressTossPayment() {
            Payment payment = createPending(10L, "order_10");
            given(paymentGatewayPort.inquirePayment("pk_10"))
                    .willReturn(tossResponseNoKey("order_10", "WAITING_FOR_DEPOSIT"));

            orchestrator.reconcile(payment);

            verify(paymentInternalService, never()).cancelPendingPayment(anyLong(), anyString());
            verifyNoInteractions(paymentAlertNotifier);
        }
    }

    @Nested
    @DisplayName("CANCEL_REQUESTED 대사 처리")
    class ReconcileCancelRequestedTest {

        @Test
        @DisplayName("Toss DONE -> Toss 취소 + completeCancellationForReconciliation + 알림")
        void shouldCompleteCancellationWithTossDone() {
            Payment payment = createCancelRequested(11L, "order_11", "pk_11");
            given(paymentGatewayPort.inquirePayment("pk_11"))
                    .willReturn(tossResponse("pk_11", "order_11", "DONE"));
            given(paymentInternalService.claimCancelForReconciliation(11L)).willReturn(true);

            orchestrator.reconcile(payment);

            verify(paymentGatewayPort).cancelPaymentAttempt(eq("pk_11"), anyString(), anyString());
            verify(paymentInternalService).completeCancellationForReconciliation(eq(11L), anyString());
            verify(paymentAlertNotifier).alertReconciliationAutoCanceled(11L, "order_11", payment.getAmount(), "pk_11");
            verify(paymentInternalService, never()).cancelPendingPayment(anyLong(), anyString());
        }

        @Test
        @DisplayName("조회한 결제의 주문번호가 다르면 토스 취소도 로컬 완결도 하지 않는다")
        void shouldNotCancelOtherOrdersPayment() {
            Payment payment = createCancelRequested(21L, "order_21", "pk_21");
            given(paymentGatewayPort.inquirePayment("pk_21"))
                    .willReturn(tossResponse("pk_21", "order_other", "DONE"));
            // 대조가 빠지면 토스 취소까지 가게
            lenient().when(paymentInternalService.claimCancelForReconciliation(21L)).thenReturn(true);

            orchestrator.reconcile(payment);

            verify(paymentGatewayPort, never()).cancelPaymentAttempt(anyString(), anyString(), anyString());
            verify(paymentInternalService, never()).completeCancellationForReconciliation(anyLong(), anyString());
        }

        @Test
        @DisplayName("Toss CANCELED -> Toss 취소 스킵 + completeCancellationForReconciliation + 알림")
        void shouldCompleteCancellationWithTossCanceled() {
            Payment payment = createCancelRequested(12L, "order_12", "pk_12");
            given(paymentGatewayPort.inquirePayment("pk_12"))
                    .willReturn(tossResponseNoKey("order_12", "CANCELED"));

            orchestrator.reconcile(payment);

            verify(paymentGatewayPort, never()).cancelPaymentAttempt(anyString(), anyString(), anyString());
            verify(paymentInternalService).completeCancellationForReconciliation(eq(12L), anyString());
            verify(paymentAlertNotifier).alertReconciliationAutoCanceled(12L, "order_12", payment.getAmount(), "pk_12");
        }

        @Test
        @DisplayName("Toss 조회 GatewayTransientException -> 스킵")
        void shouldSkipOnRetryableInquiry() {
            Payment payment = createCancelRequested(13L, "order_13", "pk_13");
            given(paymentGatewayPort.inquirePayment("pk_13"))
                    .willThrow(new GatewayTransientException(new RuntimeException("timeout")));

            orchestrator.reconcile(payment);

            verify(paymentInternalService, never()).completeCancellationForReconciliation(anyLong(), anyString());
            verifyNoInteractions(paymentAlertNotifier);
        }

        @Test
        @DisplayName("Toss 조회 ExternalApiException -> Fail-Safe: frozen 유지 + 알림")
        void shouldKeepFrozenAndAlertWhenTossInquiryFails() {
            Payment payment = createCancelRequested(14L, "order_14", "pk_14");
            given(paymentGatewayPort.inquirePayment("pk_14"))
                    .willThrow(new ExternalApiException(PAYMENT_GATEWAY_API_ERROR, "NOT_FOUND_PAYMENT"));

            orchestrator.reconcile(payment);

            verify(paymentInternalService, never()).completeCancellationForReconciliation(anyLong(), anyString());
            verify(paymentGatewayPort, never()).cancelPaymentAttempt(anyString(), anyString(), anyString());
            verify(paymentAlertNotifier).alertReconciliationCancelFailed(
                    eq(14L), anyString(), anyLong(), eq("pk_14"), anyString());
        }

        @Test
        @DisplayName("Toss DONE + 대사 취소 GatewayTransientException -> 스킵")
        void shouldSkipWhenTossCancelRetryable() {
            Payment payment = createCancelRequested(15L, "order_15", "pk_15");
            given(paymentGatewayPort.inquirePayment("pk_15"))
                    .willReturn(tossResponse("pk_15", "order_15", "DONE"));
            given(paymentInternalService.claimCancelForReconciliation(15L)).willReturn(true);
            doThrow(new GatewayTransientException(new RuntimeException("timeout")))
                    .when(paymentGatewayPort).cancelPaymentAttempt(eq("pk_15"), anyString(), anyString());

            orchestrator.reconcile(payment);

            verify(paymentInternalService, never()).completeCancellationForReconciliation(anyLong(), anyString());
            verifyNoInteractions(paymentAlertNotifier);
        }

        @Test
        @DisplayName("Toss DONE + 대사 취소 AlreadyCanceledException -> 로컬 취소 완료 처리")
        void shouldCompleteCancellationWhenTossAlreadyCanceled() {
            Payment payment = createCancelRequested(16L, "order_16", "pk_16");
            given(paymentGatewayPort.inquirePayment("pk_16"))
                    .willReturn(tossResponse("pk_16", "order_16", "DONE"));
            given(paymentInternalService.claimCancelForReconciliation(16L)).willReturn(true);
            doThrow(new AlreadyCanceledPaymentException())
                    .when(paymentGatewayPort).cancelPaymentAttempt(eq("pk_16"), anyString(), anyString());

            orchestrator.reconcile(payment);

            verify(paymentInternalService).completeCancellationForReconciliation(eq(16L), anyString());
            verify(paymentAlertNotifier).alertReconciliationAutoCanceled(16L, "order_16", payment.getAmount(), "pk_16");
        }

        @Test
        @DisplayName("Toss DONE + 대사 취소 GatewayNotCancelableException -> frozen 해제 + SUCCESS 복구 + 알림")
        void shouldRevertCancellationWhenTossNotCancelable() {
            Payment payment = createCancelRequested(17L, "order_17", "pk_17");
            given(paymentGatewayPort.inquirePayment("pk_17"))
                    .willReturn(tossResponse("pk_17", "order_17", "DONE"));
            given(paymentInternalService.claimCancelForReconciliation(17L)).willReturn(true);
            doThrow(new GatewayNotCancelableException())
                    .when(paymentGatewayPort).cancelPaymentAttempt(eq("pk_17"), anyString(), anyString());

            orchestrator.reconcile(payment);

            verify(paymentInternalService).handleCancellationRejectedByReconciliation(eq(17L));
            verify(paymentAlertNotifier).alertCancellationRejectedByGateway(
                    eq(17L), eq("order_17"), eq(payment.getAmount()), eq("pk_17"), eq("스케줄러"));
            verify(paymentInternalService, never()).completeCancellationForReconciliation(anyLong(), anyString());
        }

        @Test
        @DisplayName("Toss DONE + 대사 취소 ExternalApiException -> Fail-Safe: frozen 유지 + 알림")
        void shouldKeepFrozenAndAlertWhenTossCancelUnclassifiable() {
            Payment payment = createCancelRequested(18L, "order_18", "pk_18");
            given(paymentGatewayPort.inquirePayment("pk_18"))
                    .willReturn(tossResponse("pk_18", "order_18", "DONE"));
            given(paymentInternalService.claimCancelForReconciliation(18L)).willReturn(true);
            doThrow(new ExternalApiException(PAYMENT_GATEWAY_API_ERROR, "UNKNOWN_ERROR"))
                    .when(paymentGatewayPort).cancelPaymentAttempt(eq("pk_18"), anyString(), anyString());

            orchestrator.reconcile(payment);

            verify(paymentInternalService, never()).completeCancellationForReconciliation(anyLong(), anyString());
            verify(paymentInternalService, never()).handleCancellationRejectedByReconciliation(anyLong());
            verify(paymentAlertNotifier).alertReconciliationCancelFailed(
                    eq(18L), eq("order_18"), eq(payment.getAmount()), eq("pk_18"), anyString());
        }

        @Test
        @DisplayName("Toss 비종료 상태(READY) -> 스킵")
        void shouldSkipWhenTossInProgress() {
            Payment payment = createCancelRequested(19L, "order_19", "pk_19");
            given(paymentGatewayPort.inquirePayment("pk_19"))
                    .willReturn(tossResponseNoKey("order_19", "READY"));

            orchestrator.reconcile(payment);

            verify(paymentInternalService, never()).completeCancellationForReconciliation(anyLong(), anyString());
            verifyNoInteractions(paymentAlertNotifier);
        }

        @Test
        @DisplayName("completeCancellation 실패 -> alertReconciliationCancelFailed")
        void shouldAlertCancelFailedWhenCompleteCancellationThrows() {
            Payment payment = createCancelRequested(20L, "order_20", "pk_20");
            given(paymentGatewayPort.inquirePayment("pk_20"))
                    .willReturn(tossResponseNoKey("order_20", "CANCELED"));
            doThrow(new RuntimeException("DB error"))
                    .when(paymentInternalService).completeCancellationForReconciliation(eq(20L), anyString());

            orchestrator.reconcile(payment);

            verify(paymentAlertNotifier).alertReconciliationCancelFailed(
                    eq(20L), eq("order_20"), eq(payment.getAmount()), eq("pk_20"), eq("DB error"));
        }
    }

    @Nested
    @DisplayName("RECONCILING 대사 처리")
    class ReconcileReconcilingTest {

        @Test
        @DisplayName("조회한 결제의 주문번호가 다르면 환불하지 않는다")
        void shouldNotRefundOtherOrdersPayment() {
            Payment payment = PaymentFixture.builder()
                    .id(22L).member(member).orderId("order_22").paymentKey("pk_22")
                    .status(PaymentStatus.RECONCILING).build();
            given(paymentGatewayPort.inquirePayment("pk_22"))
                    .willReturn(tossResponse("pk_22", "order_other", "DONE"));

            orchestrator.reconcile(payment);

            verify(paymentGatewayPort, never()).cancelPaymentAttempt(anyString(), anyString(), anyString());
            verify(paymentInternalService, never()).cancelPendingPayment(anyLong(), anyString());
        }
    }

    // 승인 요청이 시작돼 paymentKey가 남은 결제
    private Payment createPending(Long id, String orderId) {
        return PaymentFixture.builder()
                .id(id).member(member).orderId(orderId).status(PaymentStatus.PENDING)
                .paymentKey(orderId.replace("order_", "pk_"))
                .createdAt(LocalDateTime.now(clock)).build();
    }

    private Payment createCancelRequested(Long id, String orderId, String paymentKey) {
        return PaymentFixture.builder()
                .id(id).member(member).orderId(orderId).paymentKey(paymentKey)
                .status(PaymentStatus.CANCEL_REQUESTED).build();
    }

    private PaymentInquiryResult tossResponse(String paymentKey, String orderId, String status) {
        return new PaymentInquiryResult(toGatewayStatus(status), paymentKey, orderId, 10000L, "카드", OffsetDateTime.now());
    }

    private PaymentInquiryResult tossResponseNoKey(String orderId, String status) {
        return new PaymentInquiryResult(toGatewayStatus(status), null, orderId, 10000L, "카드", null);
    }

    private GatewayPaymentStatus toGatewayStatus(String tossStatus) {
        return switch (tossStatus) {
            case "DONE" -> GatewayPaymentStatus.DONE;
            case "CANCELED", "ABORTED", "EXPIRED" -> GatewayPaymentStatus.CANCELED;
            case "READY" -> GatewayPaymentStatus.READY;
            case "IN_PROGRESS", "WAITING_FOR_DEPOSIT" -> GatewayPaymentStatus.IN_PROGRESS;
            default -> GatewayPaymentStatus.UNKNOWN;
        };
    }
}
