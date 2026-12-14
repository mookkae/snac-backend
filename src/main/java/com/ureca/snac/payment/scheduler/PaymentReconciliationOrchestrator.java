package com.ureca.snac.payment.scheduler;

import com.ureca.snac.common.exception.ExternalApiException;
import com.ureca.snac.payment.entity.Payment;
import com.ureca.snac.payment.entity.PaymentStatus;
import com.ureca.snac.payment.exception.AlreadyCanceledPaymentException;
import com.ureca.snac.payment.exception.PaymentNotFoundException;
import com.ureca.snac.payment.port.out.PaymentGatewayPort;
import com.ureca.snac.payment.port.out.dto.PaymentInquiryResult;
import com.ureca.snac.payment.port.out.exception.GatewayNotCancelableException;
import com.ureca.snac.payment.port.out.exception.GatewayTransientException;
import com.ureca.snac.payment.service.PaymentAlertNotifier;
import com.ureca.snac.payment.service.PaymentInternalService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.LocalDateTime;
import java.util.UUID;

/** 결제 한 건을 토스 상태에 맞춰 마무리 */
@Slf4j
@Component
@RequiredArgsConstructor
public class PaymentReconciliationOrchestrator {

    // 결제창 인증 30분 + 인증 뒤 승인 10분이 지나면 토스는 승인하지 않음
    public static final long APPROVAL_DEADLINE_MINUTES = 40;

    private final PaymentGatewayPort paymentGatewayPort;
    private final PaymentInternalService paymentInternalService;
    private final PaymentAlertNotifier paymentAlertNotifier;
    private final Clock clock;

    public void reconcile(Payment payment) {
        if (payment.getStatus() == PaymentStatus.CANCEL_REQUESTED
                || payment.getStatus() == PaymentStatus.CANCEL_RECONCILING) {
            reconcileCancelRequested(payment);
            return;
        }
        if (payment.getStatus() == PaymentStatus.RECONCILING) {
            reconcileReconciling(payment);
            return;
        }
        reconcilePending(payment);
    }

    private void reconcilePending(Payment payment) {
        String orderId = payment.getOrderId();
        // 승인 요청이 오지 않은 주문서는 토스에 물을 키가 없음
        if (payment.getPaymentKey() == null) {
            expireAfterApprovalDeadline(payment, "승인 요청 없음");
            return;
        }

        PaymentInquiryResult inquiryResult;
        try {
            inquiryResult = paymentGatewayPort.inquirePayment(payment.getPaymentKey());
        } catch (GatewayTransientException e) {
            log.warn("[대사] PENDING 토스 조회 일시적 오류, 다음 주기에 재시도. orderId: {}", orderId);
            defer(payment);
            return;
        } catch (PaymentNotFoundException e) {
            expireAfterApprovalDeadline(payment, "토스 결제 기록 없음");
            return;
        } catch (ExternalApiException e) {
            log.warn("[대사] 토스 조회 분류 불가 오류, 다음 주기 재시도. orderId: {}, error: {}",
                    orderId, e.getMessage());
            defer(payment);
            return;
        }

        if (!inquiryResult.isFor(orderId)) {
            logOtherOrder(orderId, inquiryResult);
            expireAfterApprovalDeadline(payment, "토스 결제 주문번호 불일치");
            return;
        }

        if (inquiryResult.isDone()) {
            handleTossDonePayment(payment, inquiryResult);
        } else if (inquiryResult.isCanceledOrFailed()) {
            log.info("[대사] 토스에서 이미 취소/만료 상태. 로컬 취소 진행. orderId: {}", orderId);
            paymentInternalService.cancelPendingPayment(payment.getId(),
                    "대사: 토스 상태 " + inquiryResult.status() + " (orderId: " + orderId + ")");
        } else {
            // 승인 마감 뒤에도 IN_PROGRESS로 남을 수 있어 시간으로 끊음
            expireAfterApprovalDeadline(payment, "토스 상태 " + inquiryResult.status());
        }
    }

    /** 승인 마감이 지났으면 로컬 취소, 아니면 다음 주기로 */
    private void expireAfterApprovalDeadline(Payment payment, String reason) {
        String orderId = payment.getOrderId();
        LocalDateTime deadline = payment.getCreatedAt().plusMinutes(APPROVAL_DEADLINE_MINUTES);
        if (LocalDateTime.now(clock).isBefore(deadline)) {
            log.info("[대사] {}. 승인 마감 전이라 스킵. orderId: {}", reason, orderId);
            defer(payment);
            return;
        }
        log.info("[대사] {}. 승인 마감이 지나 로컬 취소 진행. orderId: {}", reason, orderId);
        // 읽어 둔 뒤 승인이 시작됐으면 그 승인이 끝낸다
        paymentInternalService.expirePendingPayment(payment.getId(), payment.getUpdatedAt(),
                "대사: " + reason + ", 승인 마감 지남 (orderId: " + orderId + ")");
    }

    // 결과를 쓰지 않고 남겨 미확정·취소 대기 알림이 사람에게 넘김
    private void logOtherOrder(String orderId, PaymentInquiryResult inquiryResult) {
        log.error("[대사] 조회한 결제의 주문번호가 다름. 토스 결과를 쓰지 않음. orderId: {}, 조회 orderId: {}",
                orderId, inquiryResult.orderId());
    }

    private void defer(Payment payment) {
        defer(payment, payment.getStatus());
    }

    private void defer(Payment payment, PaymentStatus status) {
        paymentInternalService.deferReconciliation(payment.getId(), status);
    }

    private void reconcileCancelRequested(Payment payment) {
        String paymentKey = payment.getPaymentKey();
        String orderId = payment.getOrderId();
        String cancelReason = "대사: CANCEL_REQUESTED 미완료 취소 복구 (orderId: " + orderId + ")";

        PaymentInquiryResult inquiryResult;
        try {
            inquiryResult = paymentGatewayPort.inquirePayment(payment.getPaymentKey());
        } catch (GatewayTransientException e) {
            log.warn("[대사] CANCEL_REQUESTED 토스 조회 일시적 오류, 다음 주기에 재시도. orderId: {}", orderId);
            defer(payment);
            return;
        } catch (ExternalApiException e) {
            log.error("[대사] 토스 조회 분류 불가 오류. CANCEL_REQUESTED frozen 유지. orderId: {}, error: {}",
                    orderId, e.getMessage());
            paymentAlertNotifier.alertReconciliationCancelFailed(
                    payment.getId(), payment.getOrderId(), payment.getAmount(), paymentKey, e.getMessage());
            defer(payment);
            return;
        }

        if (!inquiryResult.isFor(orderId)) {
            logOtherOrder(orderId, inquiryResult);
            defer(payment);
            return;
        }

        if (inquiryResult.isDone()) {
            // 토스 취소 전 차지, 요청이 먼저 끝냈으면 물러남
            if (payment.getStatus() == PaymentStatus.CANCEL_REQUESTED
                    && !paymentInternalService.claimCancelForReconciliation(payment.getId())) {
                log.info("[대사] 요청이 먼저 끝낸 취소. 토스 취소 안 하고 물러남. paymentId: {}", payment.getId());
                return;
            }
            try {
                paymentGatewayPort.cancelPaymentAttempt(paymentKey, cancelReason, UUID.randomUUID().toString());
            } catch (GatewayTransientException e) {
                log.warn("[대사] CANCEL_REQUESTED 토스 취소 일시적 오류, 다음 주기에 재시도. paymentKey: {}", paymentKey);
                defer(payment, PaymentStatus.CANCEL_RECONCILING);
                return;
            } catch (AlreadyCanceledPaymentException e) {
                // 아래 로컬 완결로 진행
                log.info("[대사] 토스에서 이미 취소된 결제. 로컬 취소 완료 처리. paymentKey: {}", paymentKey);
            } catch (GatewayNotCancelableException e) {
                log.warn("[대사] Toss 취소 거절 확정. frozen 해제 + SUCCESS 복구. paymentId: {}", payment.getId());
                paymentInternalService.handleCancellationRejectedByReconciliation(payment.getId());
                paymentAlertNotifier.alertCancellationRejectedByGateway(
                        payment.getId(), payment.getOrderId(), payment.getAmount(), paymentKey, "스케줄러");
                return;
            } catch (ExternalApiException e) {
                log.error("[대사] 토스 취소 API 분류 불가 오류. frozen 유지. paymentKey: {}, error: {}",
                        paymentKey, e.getMessage());
                paymentAlertNotifier.alertReconciliationCancelFailed(
                        payment.getId(), payment.getOrderId(), payment.getAmount(), paymentKey, e.getMessage());
                defer(payment, PaymentStatus.CANCEL_RECONCILING);
                return;
            }
        } else if (inquiryResult.isCanceledOrFailed()) {
            // 아래 로컬 완결로 진행
            log.info("[대사] 토스에서 이미 취소/실패 상태. 로컬 취소 완료 처리. orderId: {}", orderId);
        } else {
            log.warn("[대사] CANCEL_REQUESTED Toss 비종료 상태({}). 스킵. paymentId: {}",
                    inquiryResult.status(), payment.getId());
            defer(payment);
            return;
        }

        // 토스에서 취소됨: 로컬 완결
        try {
            paymentInternalService.completeCancellationForReconciliation(payment.getId(), cancelReason);
            paymentAlertNotifier.alertReconciliationAutoCanceled(
                    payment.getId(), payment.getOrderId(), payment.getAmount(), paymentKey);
        } catch (Exception e) {
            log.error("[대사] CANCEL_REQUESTED 취소 완료 실패! paymentId: {}, error: {}",
                    payment.getId(), e.getMessage(), e);
            paymentAlertNotifier.alertReconciliationCancelFailed(
                    payment.getId(), payment.getOrderId(), payment.getAmount(), paymentKey, e.getMessage());
        }
    }

    private void handleTossDonePayment(Payment payment, PaymentInquiryResult inquiryResult) {
        // 환불 전 차지, 승인 요청이 먼저 확정했으면 물러남
        if (!paymentInternalService.claimForReconciliation(payment.getId())) {
            log.info("[대사] 승인 요청이 먼저 처리한 결제. 환불하지 않고 물러남. paymentId: {}", payment.getId());
            return;
        }
        refundAndCancelLocally(payment, inquiryResult.paymentKey());
    }

    /** 차지한 뒤 못 끝낸 충전을 토스 상태대로 마무리 */
    private void reconcileReconciling(Payment payment) {
        String orderId = payment.getOrderId();

        PaymentInquiryResult inquiryResult;
        try {
            inquiryResult = paymentGatewayPort.inquirePayment(payment.getPaymentKey());
        } catch (GatewayTransientException e) {
            log.warn("[대사] RECONCILING 토스 조회 일시적 오류, 다음 주기에 재시도. orderId: {}", orderId);
            defer(payment);
            return;
        } catch (PaymentNotFoundException | ExternalApiException e) {
            log.warn("[대사] RECONCILING 토스 조회 오류, 다음 주기 재시도. orderId: {}, error: {}",
                    orderId, e.getMessage());
            defer(payment);
            return;
        }

        if (!inquiryResult.isFor(orderId)) {
            logOtherOrder(orderId, inquiryResult);
            defer(payment);
            return;
        }

        if (inquiryResult.isDone()) {
            refundAndCancelLocally(payment, inquiryResult.paymentKey());
        } else if (inquiryResult.isCanceledOrFailed()) {
            log.info("[대사] RECONCILING 결제가 토스에서 이미 취소됨. 로컬 취소 진행. orderId: {}", orderId);
            paymentInternalService.cancelPendingPayment(payment.getId(),
                    "대사: 토스 상태 " + inquiryResult.status() + " (orderId: " + orderId + ")");
        } else {
            log.warn("[대사] RECONCILING 결제 토스 비종료 상태({}). 스킵. orderId: {}", inquiryResult.status(), orderId);
            defer(payment);
        }
    }

    private void refundAndCancelLocally(Payment payment, String paymentKey) {
        String cancelReason = "대사: 토스 승인됐으나 머니 미반영, 자동 환불 (orderId: " + payment.getOrderId() + ")";

        try {
            paymentGatewayPort.cancelPaymentAttempt(paymentKey, cancelReason, UUID.randomUUID().toString());
        } catch (GatewayTransientException e) {
            log.warn("[대사] RECONCILING 토스 취소 일시적 오류, 다음 주기에 재시도. paymentKey: {}", paymentKey);
            return;
        } catch (AlreadyCanceledPaymentException e) {
            // 아래 로컬 취소로 진행
            log.info("[대사] 토스에서 이미 취소된 결제. 로컬 취소 진행. paymentKey: {}", paymentKey);
        } catch (GatewayNotCancelableException e) {
            // 충전은 동결이 없어 지갑은 그대로, 사람이 처리
            log.error("[대사] PENDING 결제 Toss 취소 거절. 수동 복구 필요. paymentId: {}", payment.getId());
            paymentAlertNotifier.alertCancellationRejectedByGateway(
                    payment.getId(), payment.getOrderId(), payment.getAmount(), paymentKey, "대사-PENDING");
            return;
        } catch (ExternalApiException e) {
            log.error("[대사] 토스 취소 API 분류 불가 오류. paymentKey: {}, error: {}",
                    paymentKey, e.getMessage());
            paymentAlertNotifier.alertReconciliationCancelFailed(
                    payment.getId(), payment.getOrderId(), payment.getAmount(), paymentKey, e.getMessage());
            return;
        }

        try {
            paymentInternalService.cancelPendingPayment(payment.getId(), cancelReason);
            paymentAlertNotifier.alertReconciliationAutoCanceled(
                    payment.getId(), payment.getOrderId(), payment.getAmount(), paymentKey);
        } catch (Exception e) {
            log.error("[대사] 로컬 취소 실패! paymentId: {}, error: {}",
                    payment.getId(), e.getMessage(), e);
            paymentAlertNotifier.alertReconciliationCancelFailed(
                    payment.getId(), payment.getOrderId(), payment.getAmount(), paymentKey, e.getMessage());
        }
    }
}
