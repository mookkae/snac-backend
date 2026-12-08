package com.ureca.snac.money.service;

import com.ureca.snac.common.exception.InternalServerException;
import com.ureca.snac.member.entity.Member;
import com.ureca.snac.member.exception.MemberNotFoundException;
import com.ureca.snac.member.repository.MemberRepository;
import com.ureca.snac.money.dto.MoneyRechargePreparedResponse;
import com.ureca.snac.money.dto.MoneyRechargeRequest;
import com.ureca.snac.money.dto.MoneyRechargeSuccessResponse;
import com.ureca.snac.payment.entity.Payment;
import com.ureca.snac.payment.entity.PaymentStatus;
import com.ureca.snac.payment.event.alert.AutoCancelFailureEvent;
import com.ureca.snac.payment.exception.AlreadyCanceledPaymentException;
import com.ureca.snac.payment.exception.PaymentAlreadySuccessException;
import com.ureca.snac.payment.port.out.PaymentGatewayPort;
import com.ureca.snac.payment.port.out.dto.PaymentConfirmResult;
import com.ureca.snac.payment.port.out.dto.PaymentInquiryResult;
import com.ureca.snac.payment.service.PaymentInternalService;
import com.ureca.snac.payment.service.PaymentService;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.CannotCreateTransactionException;

import static com.ureca.snac.common.BaseCode.PAYMENT_INTERNAL_ERROR;
import static com.ureca.snac.common.BaseCode.PAYMENT_NOT_PROCEEDED;
import static com.ureca.snac.common.BaseCode.PAYMENT_REFUNDED_AFTER_FAILURE;

/**
 * 머니 충전 서비스 Fail-Fast
 * Toss 승인 예외 -> 예외 전파 (승인 여부는 대사가 확인)
 * Toss 승인 성공 + DB 실패 -> 머니가 안 들어간 게 확인될 때만 Auto-Cancel
 * Auto-Cancel 마저 실패 -> Slack 알림 (수동 복구 필요)
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class MoneyServiceImpl implements MoneyService {

    private final PaymentService paymentService;
    private final PaymentInternalService paymentInternalService;
    private final PaymentGatewayPort paymentGatewayPort;
    private final MoneyDepositorRetryFacade moneyDepositorRetryFacade;
    private final ApplicationEventPublisher eventPublisher;
    private final MeterRegistry meterRegistry;
    private final MemberRepository memberRepository;

    @Override
    public MoneyRechargePreparedResponse prepareRecharge(MoneyRechargeRequest request, String memberEmail) {
        Member member = memberRepository.findByEmail(memberEmail)
                .orElseThrow(() -> {
                    log.error("[머니 충전 준비] 회원 조회 실패. email: {}", memberEmail);
                    return new MemberNotFoundException();
                });

        log.info("[머니 충전 준비] 시작. 회원 ID : {}, 요청 금액 : {}", member.getId(), request.amount());

        Payment payment = paymentService.preparePayment(member, request.amount());

        log.info("[머니 충전 준비] Payment 생성 완료 주문번호 : {}", payment.getOrderId());

        return MoneyRechargePreparedResponse.builder()
                .orderId(payment.getOrderId())
                .orderName("스낵 머니 " + request.amount() + "원 충전")
                .amount(request.amount())
                .customerName(member.getName())
                .customerEmail(member.getEmail())
                .build();
    }

    @Override
    public MoneyRechargeSuccessResponse processRechargeSuccess(
            String paymentKey, String orderId, Long amount, String memberEmail) {
        Long memberId = findMemberIdBeforeConfirm(memberEmail);

        Timer.Sample sample = Timer.start(meterRegistry);
        String status = "success";

        try {
            log.info("[머니 충전 처리] 시작. 주문 번호 : {}, 요청 금액 : {}", orderId, amount);

            Payment payment = validateBeforeConfirm(orderId, paymentKey, amount, memberId);

            // 트랜잭션 밖에서 승인: 토스를 기다리는 동안 DB 커넥션을 쥐지 않는다
            // 예외면 승인 여부를 모름. 대사가 paymentKey로 확인해 끝냄
            PaymentConfirmResult confirmResult;
            try {
                confirmResult = paymentGatewayPort.confirmPayment(paymentKey, orderId, amount);
            } catch (PaymentAlreadySuccessException e) {
                log.warn("[머니 충전 처리] 토스 기결제 건 확인. 조회 API로 데이터 복구. orderId: {}", orderId);
                PaymentInquiryResult inquiryResult = paymentGatewayPort.inquirePayment(paymentKey);

                if (!inquiryResult.isDone()) {
                    log.error("[머니 충전 처리] 토스 기결제 건 조회 실패 (상태 불일치). orderId: {}, status: {}", orderId, inquiryResult.status());
                    throw new InternalServerException(PAYMENT_INTERNAL_ERROR);
                }

                confirmResult = new PaymentConfirmResult(paymentKey, inquiryResult.method(), inquiryResult.approvedAt());
            }

            // 승인됨. 이후 실패는 머니가 안 들어간 게 확인될 때만 환불
            try {
                moneyDepositorRetryFacade.deposit(payment.getId(), memberId, confirmResult);
            } catch (PaymentAlreadySuccessException e) {
                // 이미 처리된 결제라 DB 장애가 아니다: 환불하지 않는다
                log.info("[머니 충전 처리] 이미 처리된 결제. 멱등성 보장 응답 반환. orderId: {}", orderId);
                return MoneyRechargeSuccessResponse.of(orderId, paymentKey, amount);
            } catch (Exception e) {
                log.error("[결제 누락 위험] Toss 승인 완료 but DB 실패. Auto-Cancel 시도. orderId: {}", orderId);

                boolean claimed = claimForRefund(payment.getId(), orderId);
                PaymentStatus paymentStatus = claimed ? PaymentStatus.RECONCILING : currentStatus(payment.getId());
                if (paymentStatus == PaymentStatus.SUCCESS) {
                    // 커밋은 반영됐는데 응답만 잃음
                    log.info("[머니 충전 처리] 입금 반영 확인. 환불하지 않고 성공 응답. orderId: {}", orderId);
                    return MoneyRechargeSuccessResponse.of(orderId, paymentKey, amount);
                }
                // 차지했거나 이미 취소돼 머니가 없을 때만 환불. 대사가 잡은 RECONCILING은 대사가 끝낸다
                if ((claimed || paymentStatus == PaymentStatus.CANCELED)
                        && autoCancelAfterConfirmSuccess(payment, confirmResult.paymentKey(), memberId, e)) {
                    throw new InternalServerException(PAYMENT_REFUNDED_AFTER_FAILURE);
                }
                throw new InternalServerException(PAYMENT_INTERNAL_ERROR);
            }
            log.info("[머니 충전 처리 완료] 모든 프로세스 종료");

            return MoneyRechargeSuccessResponse.of(orderId, paymentKey, amount);
        } catch (Exception e) {
            status = "fail";
            throw e;
        } finally {
            sample.stop(Timer.builder("payment_approval_duration").register(meterRegistry));
            Counter.builder("payment_approval_total")
                    .tag("status", status)
                    .register(meterRegistry)
                    .increment();
        }
    }

    // 토스 승인 전에 DB 커넥션을 못 얻으면 돈은 빠지지 않았다
    private Long findMemberIdBeforeConfirm(String memberEmail) {
        try {
            return memberRepository.findByEmail(memberEmail)
                    .orElseThrow(() -> {
                        log.error("[머니 충전 처리] 회원 조회 실패. email: {}", memberEmail);
                        return new MemberNotFoundException();
                    })
                    .getId();
        } catch (CannotCreateTransactionException | DataAccessResourceFailureException e) {
            throw new InternalServerException(PAYMENT_NOT_PROCEEDED);
        }
    }

    // 토스 승인 전에 DB 커넥션을 못 얻으면 돈은 빠지지 않았다
    private Payment validateBeforeConfirm(String orderId, String paymentKey, Long amount, Long memberId) {
        try {
            return paymentService.findAndValidateForConfirmation(orderId, paymentKey, amount, memberId);
        } catch (CannotCreateTransactionException | DataAccessResourceFailureException e) {
            throw new InternalServerException(PAYMENT_NOT_PROCEEDED);
        }
    }

    // DB 오류면 false: 환불하지 않는다
    private boolean claimForRefund(Long paymentId, String orderId) {
        try {
            return paymentInternalService.claimForReconciliation(paymentId);
        } catch (Exception e) {
            log.error("[머니 충전 처리] 환불 대상 차지 실패. 대사에 맡김. orderId: {}, error: {}", orderId, e.getMessage());
            return false;
        }
    }

    // 읽지 못하면 null: 환불하지 않는다
    private PaymentStatus currentStatus(Long paymentId) {
        try {
            return paymentInternalService.findStatus(paymentId);
        } catch (Exception e) {
            return null;
        }
    }

    // payment는 detached라 스칼라 필드만 읽음. 사용자 돈이 돌아갔으면 true
    private boolean autoCancelAfterConfirmSuccess(Payment payment, String paymentKey, Long memberId, Exception cause) {
        try {
            paymentGatewayPort.cancelPayment(paymentKey, "Auto-cancel : DB 처리 실패");
        } catch (AlreadyCanceledPaymentException e) {
            log.info("[Auto-Cancel] 대사 스케줄러에 의해 이미 환불됨. paymentKey: {}", paymentKey);
            return true;
        } catch (Exception cancelException) {
            publishAutoCancelFailure(payment, paymentKey, memberId, cause, cancelException);
            return false;
        }

        try {
            paymentService.markAsCanceled(payment.getId(), "internal error by Auto-cancel");
            log.info("[Auto-Cancel 성공] paymentKey: {}", paymentKey);
        } catch (AlreadyCanceledPaymentException e) {
            log.info("[Auto-Cancel] 대사 스케줄러에 의해 이미 취소 처리됨. paymentKey: {}", paymentKey);
        } catch (Exception markException) {
            // 토스는 환불했고 DB만 못 맞춤
            publishAutoCancelFailure(payment, paymentKey, memberId, cause, markException);
        }
        return true;
    }

    private void publishAutoCancelFailure(Payment payment, String paymentKey, Long memberId,
                                          Exception cause, Exception cancelException) {
        log.error("[Auto-Cancel 실패] 수동 복구 필요. paymentKey: {}, orderId: {}, amount: {}, 원인: {}, 취소실패원인: {}",
                paymentKey, payment.getOrderId(), payment.getAmount(), cause.getMessage(), cancelException.getMessage());

        eventPublisher.publishEvent(new AutoCancelFailureEvent(
                payment.getId(),
                memberId,
                payment.getAmount(),
                payment.getOrderId(),
                paymentKey,
                cause.getMessage(),
                cancelException.getMessage()
        ));
    }
}