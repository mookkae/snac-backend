package com.ureca.snac.payment.scheduler;

import com.ureca.snac.payment.entity.PaymentStatus;
import com.ureca.snac.payment.repository.PaymentRepository;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.support.CronExpression;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/**
 * 스케줄 스레드가 대사에 묶여도 돌게 전용 스레드로 갱신하고, 나이는 수집할 때 계산해 갱신이 멈춰도 늘어난다
 */
@Slf4j
@Component
public class PaymentUnresolvedAgeRefresher {

    public static final String AGE_METRIC = "payment_oldest_unresolved_age_seconds";
    public static final String EXPECTED_MAX_METRIC = "payment_unresolved_expected_max_seconds";
    public static final String CANCEL_AGE_METRIC = "payment_oldest_cancel_pending_age_seconds";
    public static final String CANCEL_EXPECTED_MAX_METRIC = "payment_cancel_pending_expected_max_seconds";

    private static final List<PaymentStatus> UNRESOLVED = List.of(PaymentStatus.PENDING, PaymentStatus.RECONCILING);
    private static final List<PaymentStatus> CANCEL_PENDING =
            List.of(PaymentStatus.CANCEL_REQUESTED, PaymentStatus.CANCEL_RECONCILING);

    private final PaymentRepository paymentRepository;
    private final Clock clock;
    private final long refreshMs;
    private final double expectedMaxSeconds;
    private final double cancelExpectedMaxSeconds;
    private final AtomicReference<LocalDateTime> oldestCreatedAt = new AtomicReference<>();
    private final AtomicReference<LocalDateTime> oldestCancelRequestedAt = new AtomicReference<>();
    private ScheduledExecutorService executor;

    public PaymentUnresolvedAgeRefresher(
            PaymentRepository paymentRepository,
            MeterRegistry meterRegistry,
            Clock clock,
            @Value("${reconciliation.scheduler.stale-threshold-minutes}") long staleThresholdMinutes,
            @Value("${reconciliation.scheduler.cron}") String cron,
            @Value("${reconciliation.unresolved-age.refresh-ms}") long refreshMs
    ) {
        this.paymentRepository = paymentRepository;
        this.clock = clock;
        this.refreshMs = refreshMs;
        Duration firstPick = Duration.ofMinutes(staleThresholdMinutes).plus(cycleOf(cron));
        // 30분 직전에 건너뛴 결제도 기준 시간 + 주기 안에 다시 본다
        this.expectedMaxSeconds = Duration.ofMinutes(PaymentReconciliationOrchestrator.TOSS_PAYMENT_VALID_MINUTES)
                .plus(firstPick)
                .toSeconds();
        // 취소는 처음 고를 때 끝남
        this.cancelExpectedMaxSeconds = firstPick.toSeconds();

        Gauge.builder(AGE_METRIC, this, PaymentUnresolvedAgeRefresher::ageSeconds)
                .description("가장 오래된 미확정 결제(PENDING, RECONCILING)의 나이(초)")
                .register(meterRegistry);
        Gauge.builder(EXPECTED_MAX_METRIC, this, refresher -> refresher.expectedMaxSeconds)
                .description("정상 결제가 미확정으로 머물 수 있는 가장 긴 나이(초): 토스 유효 30분 + 대사 기준 시간 + 대사 주기")
                .register(meterRegistry);
        Gauge.builder(CANCEL_AGE_METRIC, this, PaymentUnresolvedAgeRefresher::cancelAgeSeconds)
                .description("가장 오래된 취소 대기 결제(CANCEL_REQUESTED, CANCEL_RECONCILING)의 취소 요청 뒤 나이(초)")
                .register(meterRegistry);
        Gauge.builder(CANCEL_EXPECTED_MAX_METRIC, this, refresher -> refresher.cancelExpectedMaxSeconds)
                .description("정상 취소가 대기로 머물 수 있는 가장 긴 나이(초): 대사 기준 시간 + 대사 주기")
                .register(meterRegistry);
    }

    @PostConstruct
    void start() {
        executor = Executors.newSingleThreadScheduledExecutor(task -> {
            Thread thread = new Thread(task, "payment-unresolved-age");
            thread.setDaemon(true);
            return thread;
        });
        executor.scheduleWithFixedDelay(this::refresh, 0, refreshMs, TimeUnit.MILLISECONDS);
    }

    @PreDestroy
    void stop() {
        executor.shutdownNow();
    }

    void refresh() {
        try {
            oldestCreatedAt.set(paymentRepository.findOldestCreatedAt(UNRESOLVED));
            oldestCancelRequestedAt.set(paymentRepository.findOldestCancelRequestedAt(CANCEL_PENDING));
        } catch (Exception e) {
            // 예외가 밖으로 나가면 그 뒤 갱신이 영원히 멈춘다
            log.warn("[미확정 결제 나이] 갱신 실패. 마지막 값 유지. error: {}", e.getMessage());
        }
    }

    double ageSeconds() {
        return ageOf(oldestCreatedAt.get());
    }

    double cancelAgeSeconds() {
        return ageOf(oldestCancelRequestedAt.get());
    }

    private double ageOf(LocalDateTime oldest) {
        if (oldest == null) {
            return 0;
        }
        return Math.max(0, Duration.between(oldest, LocalDateTime.now(clock)).toMillis() / 1000.0);
    }

    private static Duration cycleOf(String cron) {
        if ("-".equals(cron)) {
            return Duration.ZERO;
        }
        CronExpression expression = CronExpression.parse(cron);
        LocalDateTime first = expression.next(LocalDateTime.of(2026, 1, 1, 0, 0));
        return Duration.between(first, expression.next(first));
    }
}
