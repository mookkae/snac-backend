package com.ureca.snac.payment.entity;

import com.ureca.snac.common.BaseTimeEntity;
import com.ureca.snac.common.exception.BusinessException;
import com.ureca.snac.common.exception.InternalServerException;
import com.ureca.snac.member.entity.Member;
import com.ureca.snac.payment.exception.*;
import jakarta.persistence.*;
import lombok.*;

import java.time.Clock;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.Objects;
import java.util.UUID;

import static com.ureca.snac.common.BaseCode.INVALID_INPUT;
import static com.ureca.snac.common.BaseCode.PAYMENT_INTERNAL_ERROR;

@Entity
@Table(name = "payment",
        indexes = {
                // 대사 대상 조회
                @Index(name = "idx_payment_status_updated", columnList = "status, updated_at")
        })
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
@AllArgsConstructor(access = AccessLevel.PRIVATE)
@Builder(access = AccessLevel.PRIVATE)
public class Payment extends BaseTimeEntity {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    @Column(name = "payment_id")
    private Long id;

    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "member_id", nullable = false)
    private Member member;

    @Column(name = "order_id", nullable = false, unique = true)
    private String orderId;

    @Column(name = "payment_key", unique = true)
    private String paymentKey;

    @Enumerated(EnumType.STRING)
    private PaymentMethod method;

    @Column(nullable = false)
    private Long amount;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false)
    private PaymentStatus status;

    private OffsetDateTime paidAt;

    private String cancelReason;

    // 취소 대기 나이 기준
    private LocalDateTime cancelRequestedAt;

    public static Payment prepare(Member member, Long amount) {
        if (amount == null || amount <= 0) {
            throw new BusinessException(INVALID_INPUT);
        }
        return Payment.builder()
                .member(member)
                .orderId("snac_order_" + UUID.randomUUID())
                .amount(amount)
                .status(PaymentStatus.PENDING)
                .build();
    }

    // 승인 결과를 모를 때도 토스에 상태를 물을 수 있게 승인 요청 전에 남김
    public void recordPaymentKey(String paymentKey) {
        validateNotTerminated();
        this.paymentKey = Objects.requireNonNull(paymentKey);
    }

    public void complete(String paymentKey, PaymentMethod method, OffsetDateTime paidAt) {
        validateNotTerminated();
        this.paymentKey = paymentKey;
        this.method = method;
        this.paidAt = paidAt;
        this.status = PaymentStatus.SUCCESS;
    }

    public void requestCancellation(Clock clock) {
        if (!this.status.canTransitionTo(PaymentStatus.CANCEL_REQUESTED)) {
            throw new PaymentNotCancellableException();
        }
        this.status = PaymentStatus.CANCEL_REQUESTED;
        this.cancelRequestedAt = LocalDateTime.now(clock);
    }

    // 토스 취소 거절 시 SUCCESS로 복구
    public void revertCancellation() {
        if (this.status != PaymentStatus.CANCEL_REQUESTED && this.status != PaymentStatus.CANCEL_RECONCILING) {
            // 거절 응답 처리 전용, 다른 상태면 코드 버그
            throw new InternalServerException(PAYMENT_INTERNAL_ERROR,
                    "revertCancellation 잘못된 상태 진입: " + this.status);
        }
        this.status = PaymentStatus.SUCCESS;
    }

    public void cancel(String reason) {
        if (!this.status.canTransitionTo(PaymentStatus.CANCELED)) {
            throw new PaymentNotCancellableException();
        }
        this.cancelReason = reason;
        this.status = PaymentStatus.CANCELED;
    }

    public boolean isChangedSince(LocalDateTime readUpdatedAt) {
        return !Objects.equals(getUpdatedAt(), readUpdatedAt);
    }

    public void validateForConfirmation(Long memberId, Long amount) {
        validateNotTerminated();
        if (!isOwner(memberId)) {
            throw new PaymentOwnershipMismatchException();
        }
        if (!this.amount.equals(amount)) {
            throw new PaymentAmountMismatchException();
        }
    }

    public void validateForCancellation(Long memberId, Clock clock) {
        switch (this.status) {
            case CANCEL_REQUESTED, RECONCILING, CANCEL_RECONCILING -> throw new PaymentCancellationInProgressException();
            case CANCELED         -> throw new AlreadyCanceledPaymentException();
            case PENDING          -> throw new PaymentNotCancellableException();
            case SUCCESS          -> { }
        }
        if (!isOwner(memberId)) {
            throw new PaymentOwnershipMismatchException();
        }
        if (!isMethodCancelable()) {
            throw new PaymentMethodNotCancelableException();
        }
        if (isCancellationPeriodExpired(clock)) {
            throw new PaymentPeriodExpiredException();
        }
    }

    public void validateCancellationPeriodNotExpired(Clock clock) {
        if (isCancellationPeriodExpired(clock)) {
            throw new PaymentPeriodExpiredException();
        }
    }

    private boolean isMethodCancelable() {
        return this.method != null
                && this.method != PaymentMethod.VIRTUAL_ACCOUNT
                && this.method != PaymentMethod.UNKNOWN;
    }

    private static final ZoneId KST = ZoneId.of("Asia/Seoul");

    private boolean isCancellationPeriodExpired(Clock clock) {
        // 승인 정보가 없으면 취소 불가
        if (this.method == null || this.paidAt == null) {
            return true;
        }
        // 월 경계는 KST 기준
        ZonedDateTime paidAtKst = this.paidAt.atZoneSameInstant(KST);
        ZonedDateTime nowKst = ZonedDateTime.now(clock.withZone(KST));
        return this.method.isCancellationExpired(paidAtKst, nowKst);
    }

    // 끝났거나 다른 쪽이 처리 중이면 확정 불가
    private void validateNotTerminated() {
        switch (this.status) {
            case SUCCESS          -> throw new PaymentAlreadySuccessException();
            case CANCEL_REQUESTED, RECONCILING, CANCEL_RECONCILING -> throw new PaymentCancellationInProgressException();
            case CANCELED         -> throw new AlreadyCanceledPaymentException();
            case PENDING          -> { }
        }
    }

    private boolean isOwner(Long memberId) {
        if (this.member == null || memberId == null) {
            return false;
        }
        return Objects.equals(this.member.getId(), memberId);
    }
}
