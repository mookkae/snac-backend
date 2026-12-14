package com.ureca.snac.payment.service;

import com.ureca.snac.asset.service.AssetRecorder;
import com.ureca.snac.member.entity.Member;
import com.ureca.snac.payment.dto.PaymentCancelResponse;
import com.ureca.snac.payment.entity.Payment;
import com.ureca.snac.payment.entity.PaymentStatus;
import com.ureca.snac.payment.event.PaymentCancelCompensationEvent;
import com.ureca.snac.payment.event.alert.CompensationFailureEvent;
import com.ureca.snac.payment.exception.PaymentNotFoundException;
import com.ureca.snac.payment.repository.PaymentRepository;
import com.ureca.snac.wallet.service.WalletService;
import com.ureca.snac.common.metric.TransactionAwareMetricRecorder;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.LocalDateTime;

/** 결제 취소·대사·보상의 DB 상태 변경과 트랜잭션 경계 */
@Slf4j
@Service
@RequiredArgsConstructor
public class PaymentInternalService {

    private final PaymentRepository paymentRepository;
    private final WalletService walletService;
    private final AssetRecorder assetRecorder;
    private final ApplicationEventPublisher eventPublisher;
    private final TransactionAwareMetricRecorder metricRecorder;
    private final Clock clock;

    /** 취소 요청 기록과 머니 동결을 한 트랜잭션으로 */
    @Transactional
    public void prepareForCancellation(Long paymentId) {
        Payment payment = paymentRepository.findByIdForUpdate(paymentId)
                .orElseThrow(PaymentNotFoundException::new);

        payment.validateCancellationPeriodNotExpired(clock);
        payment.requestCancellation(clock);

        walletService.freezeMoney(payment.getMember().getId(), payment.getAmount());

        log.info("[취소 준비] CANCEL_REQUESTED + 머니 동결 완료. paymentId: {}", paymentId);
    }

    /** 토스 취소 성공 뒤 취소 완결 */
    @Transactional
    public void processCancellationInDB(Long paymentId, PaymentCancelResponse cancelResponse) {
        log.info("[내부 처리] 결제 취소 DB 상태 변경 시작. paymentId: {}", paymentId);
        finalizeCancellation(paymentId, cancelResponse.reason());
    }

    /** CANCELED + 동결 소각 + 자산 기록. 이미 CANCELED면 건너뜀 */
    private void finalizeCancellation(Long paymentId, String reason) {
        Payment payment = paymentRepository.findByIdForUpdate(paymentId)
                .orElseThrow(PaymentNotFoundException::new);

        if (payment.getStatus() == PaymentStatus.CANCELED) {
            log.warn("[취소 완결] 이미 취소된 결제. 중복 처리 방지. paymentId: {}", paymentId);
            return;
        }

        payment.cancel(reason);
        log.info("[취소 완결] Payment CANCELED. paymentId: {}", paymentId);

        Member member = payment.getMember();
        Long balanceAfter = walletService.deductFrozenMoney(member.getId(), payment.getAmount());
        log.info("[취소 완결] 동결 머니 소각 완료. memberId: {}, balanceAfter: {}", member.getId(), balanceAfter);

        assetRecorder.recordMoneyRechargeCancel(member.getId(), paymentId, payment.getAmount(), balanceAfter);
        log.info("[취소 완결] 자산 변동 기록 완료. paymentId: {}", paymentId);
    }

    /** 대사의 취소 완결 */
    @Transactional
    public void completeCancellationForReconciliation(Long paymentId, String cancelReason) {
        finalizeCancellation(paymentId, cancelReason);
    }

    /** 대사 취소 차지, false면 요청이 먼저 처리 */
    @Transactional
    public boolean claimCancelForReconciliation(Long paymentId) {
        return paymentRepository.claimCancelForReconciliation(paymentId, LocalDateTime.now(clock)) == 1;
    }

    /** 대사 환불 차지, false면 승인 요청이 먼저 처리 */
    @Transactional
    public boolean claimForReconciliation(Long paymentId) {
        return paymentRepository.claimForReconciliation(paymentId, LocalDateTime.now(clock)) == 1;
    }

    @Transactional(readOnly = true)
    public PaymentStatus findStatus(Long paymentId) {
        return paymentRepository.findById(paymentId).orElseThrow(PaymentNotFoundException::new).getStatus();
    }

    /** 건너뛴 결제를 대사 줄 맨 뒤로 */
    @Transactional
    public void deferReconciliation(Long paymentId, PaymentStatus status) {
        paymentRepository.touchUpdatedAtIfStatus(paymentId, status, LocalDateTime.now(clock));
    }

    /** 대사의 충전 로컬 취소, false면 이미 처리됨 */
    @Transactional
    public boolean cancelPendingPayment(Long paymentId, String cancelReason) {
        Payment payment = paymentRepository.findByIdForUpdate(paymentId)
                .orElseThrow(PaymentNotFoundException::new);
        return cancelLocked(payment, cancelReason);
    }

    private boolean cancelLocked(Payment payment, String cancelReason) {
        Long paymentId = payment.getId();
        if (payment.getStatus() != PaymentStatus.PENDING && payment.getStatus() != PaymentStatus.RECONCILING) {
            log.info("[대사] 이미 처리된 결제 건 스킵. paymentId: {}, status: {}", paymentId, payment.getStatus());
            return false;
        }

        payment.cancel(cancelReason);
        metricRecorder.increment("payment_reconciliation_resolved_total");
        log.info("[대사] PENDING 결제 로컬 취소 완료. paymentId: {}, reason: {}", paymentId, cancelReason);
        return true;
    }

    /** 대사의 승인 마감 만료, 읽은 뒤 바뀌었으면 false */
    @Transactional
    public boolean expirePendingPayment(Long paymentId, LocalDateTime readUpdatedAt, String cancelReason) {
        Payment payment = paymentRepository.findByIdForUpdate(paymentId)
                .orElseThrow(PaymentNotFoundException::new);
        if (payment.isChangedSince(readUpdatedAt)) {
            log.info("[대사] 읽은 뒤 바뀐 결제. 승인 마감 만료 안 함. paymentId: {}", paymentId);
            return false;
        }
        return cancelLocked(payment, cancelReason);
    }

    /** 요청의 취소 거절 복구, false면 대사가 차지해 되돌리지 않음 */
    @Transactional
    public boolean handleCancellationRejected(Long paymentId) {
        Payment payment = paymentRepository.findByIdForUpdate(paymentId)
                .orElseThrow(PaymentNotFoundException::new);

        // 대사의 토스 취소가 성공할 수 있어 대사 결과에 맡김
        if (payment.getStatus() == PaymentStatus.CANCEL_RECONCILING) {
            log.warn("[취소 거절] 대사가 차지한 결제. 되돌리지 않음. paymentId: {}", paymentId);
            return false;
        }

        revert(payment);
        return true;
    }

    /** 대사의 취소 거절 복구 */
    @Transactional
    public void handleCancellationRejectedByReconciliation(Long paymentId) {
        Payment payment = paymentRepository.findByIdForUpdate(paymentId)
                .orElseThrow(PaymentNotFoundException::new);
        revert(payment);
    }

    private void revert(Payment payment) {
        payment.revertCancellation();
        walletService.unfreezeMoney(payment.getMember().getId(), payment.getAmount());

        log.info("[취소 거절 복구] Payment SUCCESS 복구 + frozen 해제 완료. paymentId: {}", payment.getId());
    }

    /** 토스 취소 뒤 DB 실패 시 보상 이벤트 발행, 바깥 롤백과 독립 */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void compensateCancellationFailure(Payment payment, Long memberId,
                                              PaymentCancelResponse cancelResponse, Exception originalError) {
        metricRecorder.increment("payment_compensation_triggered_total");

        try {
            log.warn("[결제 취소 보상] 보상 이벤트 발행 시도. paymentId: {}", payment.getId());

            eventPublisher.publishEvent(new PaymentCancelCompensationEvent(
                    payment.getId(),
                    memberId,
                    payment.getAmount(),
                    cancelResponse.reason(),
                    cancelResponse.canceledAt()
            ));

            log.info("[결제 취소 보상] 보상 이벤트 발행 완료. paymentId: {}, memberId: {}",
                    payment.getId(), memberId);

        } catch (Exception compensationError) {
            // 발행 실패해도 취소 대기로 남아 대사가 끝냄
            log.error("[결제 취소 보상 실패] 이벤트 발행 실패. " +
                            "paymentId: {}, memberId: {}, amount: {}, " +
                            "원본 오류: {}, 보상 오류: {}",
                    payment.getId(),
                    memberId,
                    payment.getAmount(),
                    originalError.getMessage(),
                    compensationError.getMessage(),
                    compensationError);

            // 롤백돼도 알림이 가게 동기 이벤트
            eventPublisher.publishEvent(new CompensationFailureEvent(
                    payment.getId(),
                    memberId,
                    payment.getAmount(),
                    payment.getOrderId(),
                    payment.getPaymentKey(),
                    cancelResponse.reason(),
                    cancelResponse.canceledAt(),
                    originalError.getMessage(),
                    compensationError.getMessage()
            ));
        }
    }

    /** 보상 리스너의 취소 완결 */
    @Transactional
    public void processCompensation(PaymentCancelCompensationEvent event) {
        finalizeCancellation(event.paymentId(), event.reason());
        log.info("[결제 취소 보상] 보상 처리 완료. paymentId: {}", event.paymentId());
    }
}
