package com.ureca.snac.payment.service;

import com.ureca.snac.payment.port.out.PaymentGatewayPort;
import com.ureca.snac.member.entity.Member;
import com.ureca.snac.member.exception.MemberNotFoundException;
import com.ureca.snac.member.repository.MemberRepository;
import com.ureca.snac.payment.dto.PaymentCancelResponse;
import com.ureca.snac.payment.port.out.dto.PaymentCancelResult;
import com.ureca.snac.payment.entity.Payment;
import com.ureca.snac.payment.entity.PaymentStatus;
import com.ureca.snac.payment.exception.AlreadyUsedRechargeCannotCancelException;
import com.ureca.snac.payment.port.out.exception.GatewayTransientException;
import com.ureca.snac.payment.port.out.exception.GatewayNotCancelableException;
import com.ureca.snac.payment.exception.PaymentNotFoundException;
import com.ureca.snac.common.exception.ExternalApiException;
import com.ureca.snac.payment.repository.PaymentRepository;
import com.ureca.snac.wallet.exception.InsufficientBalanceException;
import io.micrometer.core.instrument.MeterRegistry;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.LocalDateTime;

import static com.ureca.snac.common.BaseCode.PAYMENT_CANCEL_GATEWAY_UNAVAILABLE;
import static com.ureca.snac.common.BaseCode.PAYMENT_GATEWAY_UNAVAILABLE;

@Slf4j
@Service
@RequiredArgsConstructor
public class PaymentServiceImpl implements PaymentService {

    private final PaymentRepository paymentRepository;
    private final PaymentGatewayPort paymentGatewayPort;
    private final PaymentInternalService paymentInternalService;
    private final PaymentAlertNotifier paymentAlertNotifier;
    private final MeterRegistry meterRegistry;
    private final Clock clock;
    private final MemberRepository memberRepository;

    @Override
    @Transactional
    public Payment preparePayment(Member member, Long amount) {
        Payment payment = Payment.prepare(member, amount);
        return paymentRepository.save(payment);
    }

    @Override
    public PaymentCancelResponse cancelPayment(String paymentKey, String reason, String memberEmail) {
        String status = "fail";

        try {
            log.info("[결제 취소] 시작. 결제 ID : {}", paymentKey);

            Long memberId = memberRepository.findByEmail(memberEmail)
                    .orElseThrow(() -> {
                        log.error("[결제 취소] 회원 조회 실패. email: {}", memberEmail);
                        return new MemberNotFoundException();
                    })
                    .getId();

            Payment payment = paymentRepository.findByPaymentKeyWithMember(paymentKey)
                    .orElseThrow(PaymentNotFoundException::new);

            // 기간은 잠근 뒤 다시 확인
            payment.validateForCancellation(memberId, clock);
            log.info("[결제 취소] 검증 통과");

            // 취소 중 소비 차단
            try {
                paymentInternalService.prepareForCancellation(payment.getId());
            } catch (InsufficientBalanceException e) {
                throw new AlreadyUsedRechargeCannotCancelException();
            }
            log.info("[결제 취소] 취소 준비 완료 (CANCEL_REQUESTED + 머니 동결)");

            // 트랜잭션 밖에서 호출
            log.info("[결제 취소] 외부 TOSS API 호출 시작. paymentKey : {}", paymentKey);
            PaymentCancelResult cancelResult;
            try {
                cancelResult = paymentGatewayPort.cancelPaymentByUser(paymentKey, reason);
            } catch (GatewayTransientException e) {
                // 결과 모름: 동결 유지, 대사가 마무리
                log.warn("[결제 취소] Toss Unknown 응답 (3회 재시도 소진). " +
                        "frozen + CANCEL_REQUESTED 유지. paymentId: {}", payment.getId());
                status = "processing";
                return PaymentCancelResponse.ofProcessing(paymentKey);
            } catch (GatewayNotCancelableException e) {
                log.warn("[결제 취소] Toss 취소 거절 확정. frozen 해제 + SUCCESS 복구. paymentId: {}", payment.getId());

                if (paymentInternalService.handleCancellationRejected(payment.getId())) {
                    paymentAlertNotifier.alertCancellationRejectedByGateway(
                            payment.getId(), payment.getOrderId(), payment.getAmount(), paymentKey, "직접 취소");
                }
                throw e;
            } catch (ExternalApiException e) {
                // 상한·차단기에 막혀 토스에 안 감: 취소가 일어나지 않아 동결을 풀고 장애로 답함
                if (e.getBaseCode() == PAYMENT_GATEWAY_UNAVAILABLE) {
                    log.warn("[결제 취소] 토스 장애로 보내지 않음. frozen 해제 + SUCCESS 복구. paymentId: {}", payment.getId());
                    paymentInternalService.handleCancellationRejected(payment.getId());
                    status = "rejected";
                    throw new ExternalApiException(PAYMENT_CANCEL_GATEWAY_UNAVAILABLE, e.getMessage(), e);
                }
                // 분류 안 된 오류도 결과 모름으로 취급
                log.error("[결제 취소] 분류되지 않은 외부 API 예외. Fail-Safe: frozen + CANCEL_REQUESTED 유지. paymentId: {}", payment.getId(), e);
                status = "processing";
                return PaymentCancelResponse.ofProcessing(paymentKey);
            }
            log.info("[결제 취소] 외부 TOSS API 호출 성공");

            try {
                PaymentCancelResponse cancelResponse = PaymentCancelResponse.builder()
                        .paymentKey(cancelResult.paymentKey())
                        .canceledAmount(cancelResult.canceledAmount())
                        .canceledAt(cancelResult.canceledAt())
                        .reason(cancelResult.reason())
                        .processing(false)
                        .build();

                paymentInternalService.processCancellationInDB(payment.getId(), cancelResponse);
                log.info("[결제 취소] 내부 상태 변경 완료");
                status = "success";
            } catch (Exception e) {
                status = "compensation_triggered";
                log.error("[결제 취소 보상 필요] 토스 취소 성공 but DB 실패. " +
                                "수동 복구 필요! paymentKey: {}, memberId: {}, amount: {}, " +
                                "canceledAt: {}, reason: {}",
                        paymentKey,
                        memberId,
                        payment.getAmount(),
                        cancelResult.canceledAt(),
                        reason,
                        e);

                PaymentCancelResponse failedResponse = PaymentCancelResponse.builder()
                        .paymentKey(cancelResult.paymentKey())
                        .canceledAmount(cancelResult.canceledAmount())
                        .canceledAt(cancelResult.canceledAt())
                        .reason(cancelResult.reason())
                        .processing(false)
                        .build();
                paymentInternalService.compensateCancellationFailure(payment, memberId, failedResponse, e);

                throw e;
            }

            return PaymentCancelResponse.builder()
                    .paymentKey(cancelResult.paymentKey())
                    .canceledAmount(cancelResult.canceledAmount())
                    .canceledAt(cancelResult.canceledAt())
                    .reason(cancelResult.reason())
                    .processing(false)
                    .build();
        } finally {
            meterRegistry.counter("payment_cancel_total", "status", status).increment();
        }
    }

    @Override
    @Transactional
    public void markAsCanceled(Long paymentId, String reason) {
        Payment payment = paymentRepository.findByIdForUpdate(paymentId)
                .orElseThrow(PaymentNotFoundException::new);
        if (payment.getStatus() == PaymentStatus.CANCELED) {
            log.info("[markAsCanceled] 이미 취소된 결제. 멱등성 보장. paymentId: {}", paymentId);
            return;
        }
        payment.cancel(reason);
    }

    @Override
    @Transactional
    public Payment findAndValidateForConfirmation(String orderId, String paymentKey, Long amount, Long memberId) {
        log.info("[데이터 정합성 확인] 시작. 주문번호 : {}", orderId);

        Payment payment = paymentRepository.findByOrderIdWithMemberForUpdate(orderId)
                .orElseThrow(PaymentNotFoundException::new);

        payment.validateForConfirmation(memberId, amount);
        payment.recordPaymentKey(paymentKey);
        // 대사가 처리 중인 결제를 고르지 않게
        paymentRepository.touchUpdatedAt(payment.getId(), LocalDateTime.now(clock));

        log.info("[데이터 정합성 확인] 모든 검증 통과. 주문번호 : {}", orderId);
        return payment;
    }
}
