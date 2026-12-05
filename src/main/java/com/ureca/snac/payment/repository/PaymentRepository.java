package com.ureca.snac.payment.repository;

import com.ureca.snac.payment.entity.Payment;
import com.ureca.snac.payment.entity.PaymentStatus;
import jakarta.persistence.LockModeType;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;


public interface PaymentRepository extends JpaRepository<Payment, Long> {
    /** 주문번호로 조회 */
    @Query("select p from Payment p join fetch p.member where p.orderId = :orderId")
    Optional<Payment> findByOrderId(@Param("orderId") String orderId);

    /** 결제 키로 조회 */
    @Query("select p from Payment p JOIN fetch p.member where p.paymentKey = :paymentKey")
    Optional<Payment> findByPaymentKeyWithMember(@Param("paymentKey") String paymentKey);

    /** 주문번호로 잠가 조회 */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select p from Payment p join fetch p.member where p.orderId = :orderId")
    Optional<Payment> findByOrderIdWithMemberForUpdate(@Param("orderId") String orderId);

    /** ID로 잠가 조회 */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select p from Payment p join fetch p.member where p.id = :id")
    Optional<Payment> findByIdForUpdate(@Param("id") Long id);

    /** 대사 대상: 마지막으로 다룬 지 오래된 순 */
    @Query("select p from Payment p where p.status in :statuses and p.updatedAt < :threshold "
            + "order by p.updatedAt")
    List<Payment> findStalePayments(@Param("statuses") List<PaymentStatus> statuses,
                                    @Param("threshold") LocalDateTime threshold,
                                    Pageable pageable);

    /** 가장 이른 주문서 생성 시각, 없으면 null */
    @Query("select min(p.createdAt) from Payment p where p.status in :statuses")
    LocalDateTime findOldestCreatedAt(@Param("statuses") List<PaymentStatus> statuses);

    /** 가장 이른 취소 요청 시각, 없으면 null */
    @Query("select min(p.cancelRequestedAt) from Payment p where p.status in :statuses")
    LocalDateTime findOldestCancelRequestedAt(@Param("statuses") List<PaymentStatus> statuses);

    /** PENDING -> RECONCILING, 0이면 다른 쪽이 먼저 처리 */
    @Modifying
    @Query("update Payment p set p.status = com.ureca.snac.payment.entity.PaymentStatus.RECONCILING, p.updatedAt = :now "
            + "where p.id = :id and p.status = com.ureca.snac.payment.entity.PaymentStatus.PENDING")
    int claimForReconciliation(@Param("id") Long id, @Param("now") LocalDateTime now);

    /** CANCEL_REQUESTED -> CANCEL_RECONCILING, 0이면 요청이 먼저 처리 */
    @Modifying
    @Query("update Payment p set p.status = com.ureca.snac.payment.entity.PaymentStatus.CANCEL_RECONCILING, p.updatedAt = :now "
            + "where p.id = :id and p.status = com.ureca.snac.payment.entity.PaymentStatus.CANCEL_REQUESTED")
    int claimCancelForReconciliation(@Param("id") Long id, @Param("now") LocalDateTime now);

    /** 처리 중인 결제를 대사가 고르지 않게 */
    @Modifying
    @Query("update Payment p set p.updatedAt = :now where p.id = :id")
    int touchUpdatedAt(@Param("id") Long id, @Param("now") LocalDateTime now);

    /** 건너뛴 결제를 대사 줄 맨 뒤로, 상태가 바뀌었으면 그대로 */
    @Modifying
    @Query("update Payment p set p.updatedAt = :now where p.id = :id and p.status = :status")
    int touchUpdatedAtIfStatus(@Param("id") Long id, @Param("status") PaymentStatus status,
                               @Param("now") LocalDateTime now);
}
