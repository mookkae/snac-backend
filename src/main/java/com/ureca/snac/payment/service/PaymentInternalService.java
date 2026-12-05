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

    /**
     * 취소 준비: Payment 상태 변경 + Wallet 동결을 단일 트랜잭션으로 처리
     * 동결된 금액은 Toss 결과 확정 전까지 소비 불가 -> 이중지불 취약 창 제거
     */
    @Transactional
    public void prepareForCancellation(Long paymentId) {
        Payment payment = paymentRepository.findByIdForUpdate(paymentId)
                .orElseThrow(PaymentNotFoundException::new);

        payment.validateCancellationPeriodNotExpired(clock);
        payment.requestCancellation(clock);

        walletService.freezeMoney(payment.getMember().getId(), payment.getAmount());

        log.info("[취소 준비] CANCEL_REQUESTED + 머니 동결 완료. paymentId: {}", paymentId);
    }

    /**
     * 토스페이먼츠 결제 취소 성공 후 내부 DB 상태 반영
     * finalizeCancellation에 위임하여 취소 완결 로직을 단일 지점으로 유지
     */
    @Transactional
    public void processCancellationInDB(Long paymentId, PaymentCancelResponse cancelResponse) {
        log.info("[내부 처리] 결제 취소 DB 상태 변경 시작. paymentId: {}", paymentId);
        finalizeCancellation(paymentId, cancelResponse.reason());
    }

    /**
     * 결제 취소 완결 — canonical 구현
     * Payment CANCELED + 동결 머니 소각 + 자산 변동 기록을 원자적으로 처리
     * 대사 스케줄러(completeCancellationForReconciliation)와
     * 보상 리스너(processCompensation) 두 경로에서 공유
     *
     * <p>멱등성: Payment가 이미 CANCELED면 조기 반환 (대사/보상 중복 실행 안전)
     */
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

    /**
     * CANCEL_REQUESTED 결제 취소 완결 — 대사 스케줄러 전용
     * frozen 머니 소각 + 자산 기록까지 원자적으로 처리
     */
    @Transactional
    public void completeCancellationForReconciliation(Long paymentId, String cancelReason) {
        finalizeCancellation(paymentId, cancelReason);
    }

    /** 대사 취소 차지, false면 요청이 먼저 처리 */
    @Transactional
    public boolean claimCancelForReconciliation(Long paymentId) {
        return paymentRepository.claimCancelForReconciliation(paymentId, LocalDateTime.now(clock)) == 1;
    }

    /** 대사 차지 (PENDING -> RECONCILING). false면 승인 요청이 먼저 확정함 */
    @Transactional
    public boolean claimForReconciliation(Long paymentId) {
        return paymentRepository.claimForReconciliation(paymentId, LocalDateTime.now(clock)) == 1;
    }

    @Transactional(readOnly = true)
    public PaymentStatus findStatus(Long paymentId) {
        return paymentRepository.findById(paymentId).orElseThrow(PaymentNotFoundException::new).getStatus();
    }

    /** 대사가 건너뛴 결제를 다음 대사의 줄 맨 뒤로 */
    @Transactional
    public void deferReconciliation(Long paymentId, PaymentStatus status) {
        paymentRepository.touchUpdatedAtIfStatus(paymentId, status, LocalDateTime.now(clock));
    }

    /** 대사 전용 로컬 취소 (PENDING·RECONCILING). false면 이미 처리된 건 */
    @Transactional
    public boolean cancelPendingPayment(Long paymentId, String cancelReason) {
        Payment payment = paymentRepository.findByIdForUpdate(paymentId)
                .orElseThrow(PaymentNotFoundException::new);

        if (payment.getStatus() != PaymentStatus.PENDING && payment.getStatus() != PaymentStatus.RECONCILING) {
            log.info("[대사] 이미 처리된 결제 건 스킵. paymentId: {}, status: {}", paymentId, payment.getStatus());
            return false;
        }

        payment.cancel(cancelReason);
        metricRecorder.increment("payment_reconciliation_resolved_total");
        log.info("[대사] PENDING 결제 로컬 취소 완료. paymentId: {}, reason: {}", paymentId, cancelReason);
        return true;
    }

    /**
     * 요청이 Toss NOT_CANCELABLE_PAYMENT를 받았을 때 취소 거절 처리
     * frozen 해동 + Payment CANCEL_REQUESTED -> SUCCESS 복구
     *
     * @return false면 대사가 이미 토스 취소를 보내려고 차지한 결제라 되돌리지 않음
     */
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

    /**
     * 취소 DB 처리 실패 시 보상 이벤트 발행
     * REQUIRES_NEW: 바깥 롤백과 독립
     * CANCEL_REQUESTED로 남아 이벤트가 실패해도 대사가 복구
     */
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
            // Outbox 저장마저 실패 -> Payment CANCEL_REQUESTED 유지 -> 대사 스케줄러가 복구
            log.error("[결제 취소 보상 실패] 이벤트 발행 실패. " +
                            "paymentId: {}, memberId: {}, amount: {}, " +
                            "원본 오류: {}, 보상 오류: {}",
                    payment.getId(),
                    memberId,
                    payment.getAmount(),
                    originalError.getMessage(),
                    compensationError.getMessage(),
                    compensationError);

            // @EventListener는 트랜잭션 바인딩 없이 즉시 동기 실행 -> 롤백 상태에서도 신뢰성 확보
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

    /**
     * 결제 취소 보상 이벤트 처리
     * Listener에서 호출하여 self-invocation 문제 해결
     */
    @Transactional
    public void processCompensation(PaymentCancelCompensationEvent event) {
        finalizeCancellation(event.paymentId(), event.reason());
        log.info("[결제 취소 보상] 보상 처리 완료. paymentId: {}", event.paymentId());
    }
}
