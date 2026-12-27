package com.ureca.snac.payment.scheduler;

import com.ureca.snac.payment.entity.Payment;
import com.ureca.snac.payment.entity.PaymentStatus;
import com.ureca.snac.payment.repository.PaymentRepository;
import com.ureca.snac.payment.service.PaymentInternalService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.domain.PageRequest;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.LocalDateTime;
import java.util.List;

/** 오래 멈춘 결제를 토스 상태와 맞추는 대사 */
@Slf4j
@Component
public class PaymentReconciliationScheduler {

    // 고르는 상태와 줄 뒤로 보내는 상태가 다르면 못 끝낸 결제가 줄 앞에 남음
    private static final List<PaymentStatus> RECONCILE_TARGETS = List.of(
            PaymentStatus.PENDING, PaymentStatus.RECONCILING,
            PaymentStatus.CANCEL_REQUESTED, PaymentStatus.CANCEL_RECONCILING);

    private final PaymentRepository paymentRepository;
    private final PaymentReconciliationOrchestrator orchestrator;
    private final PaymentInternalService paymentInternalService;
    private final int staleThresholdMinutes;
    private final int batchSize;
    private final Clock clock;

    public PaymentReconciliationScheduler(
            PaymentRepository paymentRepository,
            PaymentReconciliationOrchestrator orchestrator,
            PaymentInternalService paymentInternalService,
            @Value("${reconciliation.scheduler.stale-threshold-minutes}") int staleThresholdMinutes,
            @Value("${reconciliation.scheduler.batch-size}") int batchSize,
            Clock clock
    ) {
        this.paymentRepository = paymentRepository;
        this.orchestrator = orchestrator;
        this.paymentInternalService = paymentInternalService;
        this.staleThresholdMinutes = staleThresholdMinutes;
        this.batchSize = batchSize;
        this.clock = clock;
    }

    @Scheduled(cron = "${reconciliation.scheduler.cron}")
    public void reconcileStalePayments() {
        LocalDateTime threshold = LocalDateTime.now(clock).minusMinutes(staleThresholdMinutes);

        List<Payment> stalePayments = paymentRepository.findStalePayments(
                RECONCILE_TARGETS, threshold, PageRequest.of(0, batchSize));

        if (stalePayments.isEmpty()) {
            log.debug("[대사] 문제된 결제 없음");
            return;
        }

        log.info("[대사] 문제된 결제 {} 건 발견. 대사 시작", stalePayments.size());

        for (Payment payment : stalePayments) {
            try {
                orchestrator.reconcile(payment);
            } catch (Exception e) {
                log.error("[대사] 결제 대사 처리 중 예외. paymentId: {}, error: {}",
                        payment.getId(), e.getMessage(), e);
            } finally {
                deferIfUnfinished(payment);
            }
        }
    }

    /** 못 끝낸 결제가 다음 배치를 막지 않게 줄 맨 뒤로 */
    private void deferIfUnfinished(Payment payment) {
        try {
            paymentInternalService.deferReconciliation(payment.getId(), RECONCILE_TARGETS);
        } catch (Exception e) {
            // 던지면 배치의 나머지 결제를 다루지 못함
            log.error("[대사] 줄 뒤로 보내기 실패. paymentId: {}, error: {}", payment.getId(), e.getMessage(), e);
        }
    }
}
