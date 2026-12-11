package com.ureca.snac.infra;

import com.ureca.snac.common.exception.ExternalApiException;
import com.ureca.snac.infra.dto.response.TossCancelResponse;
import com.ureca.snac.infra.dto.response.TossConfirmResponse;
import com.ureca.snac.infra.dto.response.TossInquiryResponse;
import com.ureca.snac.infra.exception.*;
import com.ureca.snac.infra.mapper.PaymentCancelMapper;
import com.ureca.snac.infra.metric.TossConfirmOutcome;
import com.ureca.snac.infra.metric.TossConfirmOutcomeRecorder;
import com.ureca.snac.payment.exception.AlreadyCanceledPaymentException;
import com.ureca.snac.payment.exception.PaymentAlreadySuccessException;
import com.ureca.snac.payment.exception.PaymentNotFoundException;
import com.ureca.snac.payment.port.out.PaymentGatewayPort;
import com.ureca.snac.payment.port.out.dto.GatewayPaymentStatus;
import com.ureca.snac.payment.port.out.dto.PaymentCancelResult;
import com.ureca.snac.payment.port.out.dto.PaymentConfirmResult;
import com.ureca.snac.payment.port.out.dto.PaymentInquiryResult;
import com.ureca.snac.payment.port.out.exception.*;
import io.github.resilience4j.bulkhead.Bulkhead;
import io.github.resilience4j.bulkhead.BulkheadFullException;
import io.github.resilience4j.circuitbreaker.CallNotPermittedException;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.annotation.Primary;
import org.springframework.retry.RetryContext;
import org.springframework.retry.annotation.Backoff;
import org.springframework.retry.annotation.Retryable;
import org.springframework.retry.support.RetrySynchronizationManager;
import org.springframework.stereotype.Component;
import org.springframework.web.client.ResourceAccessException;

import static com.ureca.snac.common.BaseCode.*;

/**
 * 토스페이먼츠 어댑터. infra 예외는 이 경계에서 도메인 예외로 바꿈
 */
@Slf4j
@Primary
@Component
@RequiredArgsConstructor
public class TossPaymentsAdapter implements PaymentGatewayPort {

    private static final String CANCEL_KEY_PREFIX = "snac-cancel-";

    private final TossPaymentsClient tossPaymentsClient;
    private final PaymentCancelMapper paymentCancelMapper;
    private final MeterRegistry meterRegistry;
    private final CircuitBreaker tossCircuitBreaker;
    private final Bulkhead tossBulkhead;
    private final TossConfirmOutcomeRecorder outcomeRecorder;

    @Retryable(
            retryFor = {GatewayTransientException.class},
            maxAttemptsExpression = "${retry.toss.max-attempts}",
            backoff = @Backoff(delayExpression = "${retry.toss.delay}",
                    multiplierExpression = "${retry.toss.multiplier}")
    )
    @Override
    public PaymentConfirmResult confirmPayment(String paymentKey, String orderId, Long amount) {
        Timer.Sample sample = Timer.start(meterRegistry);
        String result = "success";
        TossConfirmOutcome outcome = TossConfirmOutcome.other();
        try {
            log.debug("[Toss API] confirmPayment 호출. paymentKey: {}, orderId: {}", paymentKey, orderId);
            TossConfirmResponse tossResponse = confirmThroughTossLimit(paymentKey, orderId, amount);
            outcome = TossConfirmOutcome.approved();
            return new PaymentConfirmResult(tossResponse.paymentKey(), tossResponse.method(), tossResponse.approvedAt());
        } catch (CallNotPermittedException | BulkheadFullException e) {
            result = "rejected";
            outcome = TossConfirmOutcome.rejected();
            throw rejection(e);
        } catch (TossRetryableException e) {
            result = "fail";
            outcome = TossConfirmOutcome.failed(e.getFailure());
            throw new GatewayTransientException(e);
        } catch (ResourceAccessException e) {
            // 응답 없이 끊겨도 같은 멱등키로 다시 보내면 첫 결과를 받음
            result = "fail";
            outcome = TossConfirmOutcome.failed(TossFailure.noResponse());
            throw new GatewayTransientException(e);
        } catch (TossAlreadyProcessedPaymentException e) {
            result = "fail";
            throw new PaymentAlreadySuccessException();
        } catch (TossInvalidCardInfoException e) {
            result = "fail";
            outcome = TossConfirmOutcome.declined();
            throw new InvalidPaymentCardException();
        } catch (TossNotEnoughBalanceException e) {
            result = "fail";
            outcome = TossConfirmOutcome.declined();
            throw new InsufficientCardBalanceException();
        } catch (TossDeclinedException e) {
            result = "fail";
            outcome = TossConfirmOutcome.declined(e.getFailure());
            throw new GatewayDeclinedException();
        } catch (TossMerchantConfigException e) {
            result = "fail";
            outcome = TossConfirmOutcome.merchantConfig(e.getFailure());
            throw new ExternalApiException(PAYMENT_GATEWAY_CONFIG_ERROR, e.getMessage(), e);
        } catch (Exception e) {
            result = "fail";
            throw new ExternalApiException(PAYMENT_GATEWAY_API_ERROR, e.getMessage(), e);
        } finally {
            sample.stop(Timer.builder("toss_api_duration").tag("method", "confirm").register(meterRegistry));
            Counter.builder("toss_api_call_total")
                    .tag("method", "confirm").tag("result", result)
                    .register(meterRegistry).increment();
            outcomeRecorder.record(outcome, currentAttempt());
        }
    }

    // 상한이 바깥이라 꽉 찬 거절은 차단기 실패율에 섞이지 않음
    private TossConfirmResponse confirmThroughTossLimit(String paymentKey, String orderId, Long amount) {
        return tossBulkhead.executeSupplier(() -> tossCircuitBreaker.executeSupplier(
                () -> confirmForCharge(paymentKey, orderId, amount)));
    }

    // 다시 물어도 같은 거절·설정 오류는 차단기가 세기 전에 재시도 예외에서 뺌
    private TossConfirmResponse confirmForCharge(String paymentKey, String orderId, Long amount) {
        try {
            return tossPaymentsClient.confirmPayment(paymentKey, orderId, amount);
        } catch (TossUnlistedClientErrorException e) {
            if (e.getFailure().customerDecline()) {
                throw new TossDeclinedException(e.getFailure());
            }
            if (e.getFailure().merchantConfig()) {
                throw new TossMerchantConfigException(e.getFailure());
            }
            throw e;
        }
    }

    // 앞 시도가 끊겨 토스가 처리했을 수 있으면 일시 오류. 같은 요청으로 다시 하면 같은 멱등키로 첫 결과를 받음
    private ExternalApiException rejection(Exception e) {
        boolean retried = currentAttempt() > 1;
        return new ExternalApiException(retried ? PAYMENT_GATEWAY_TRANSIENT_ERROR : PAYMENT_GATEWAY_UNAVAILABLE,
                e.getMessage(), e);
    }

    // 단위 시험처럼 재시도 AOP 밖이면 첫 시도
    private int currentAttempt() {
        RetryContext context = RetrySynchronizationManager.getContext();
        return context == null ? 1 : context.getRetryCount() + 1;
    }

    @Retryable(
            retryFor = {GatewayTransientException.class},
            maxAttemptsExpression = "${retry.toss.max-attempts}",
            backoff = @Backoff(delayExpression = "${retry.toss.delay}",
                    multiplierExpression = "${retry.toss.multiplier}")
    )
    @Override
    public PaymentCancelResult cancelPayment(String paymentKey, String reason) {
        return cancel(paymentKey, reason, CANCEL_KEY_PREFIX + paymentKey, false);
    }

    @Retryable(
            retryFor = {GatewayTransientException.class},
            maxAttemptsExpression = "${retry.toss.max-attempts}",
            backoff = @Backoff(delayExpression = "${retry.toss.delay}",
                    multiplierExpression = "${retry.toss.multiplier}")
    )
    @Override
    public PaymentCancelResult cancelPaymentByUser(String paymentKey, String reason) {
        return cancel(paymentKey, reason, CANCEL_KEY_PREFIX + paymentKey, true);
    }

    @Retryable(
            retryFor = {GatewayTransientException.class},
            maxAttemptsExpression = "${retry.toss.max-attempts}",
            backoff = @Backoff(delayExpression = "${retry.toss.delay}",
                    multiplierExpression = "${retry.toss.multiplier}")
    )
    @Override
    public PaymentCancelResult cancelPaymentAttempt(String paymentKey, String reason, String attemptId) {
        return cancel(paymentKey, reason, CANCEL_KEY_PREFIX + paymentKey + "-" + attemptId, false);
    }

    private PaymentCancelResult cancel(String paymentKey, String reason, String idempotencyKey, boolean guarded) {
        Timer.Sample sample = Timer.start(meterRegistry);
        String result = "success";
        try {
            log.debug("[Toss API] cancelPayment 호출. paymentKey: {}", paymentKey);
            TossCancelResponse tossResponse = guarded
                    ? cancelThroughTossLimit(paymentKey, reason, idempotencyKey)
                    : tossPaymentsClient.cancelPayment(paymentKey, reason, idempotencyKey);
            return paymentCancelMapper.toPaymentCancelResponse(tossResponse);
        } catch (CallNotPermittedException | BulkheadFullException e) {
            result = "rejected";
            throw rejection(e);
        } catch (TossRetryableException | ResourceAccessException e) {
            // 응답 없이 끊겨도 같은 멱등키로 다시 보내면 첫 결과를 받음
            result = "fail";
            throw new GatewayTransientException(e);
        } catch (TossAlreadyCanceledPaymentException e) {
            result = "fail";
            throw new AlreadyCanceledPaymentException();
        } catch (TossNotCancelablePaymentException e) {
            result = "fail";
            throw new GatewayNotCancelableException();
        } catch (TossMerchantConfigException e) {
            result = "fail";
            throw new ExternalApiException(PAYMENT_GATEWAY_CONFIG_ERROR, e.getMessage(), e);
        } catch (Exception e) {
            result = "fail";
            throw new ExternalApiException(PAYMENT_GATEWAY_API_ERROR, e.getMessage(), e);
        } finally {
            sample.stop(Timer.builder("toss_api_duration").tag("method", "cancel").register(meterRegistry));
            Counter.builder("toss_api_call_total")
                    .tag("method", "cancel").tag("result", result)
                    .register(meterRegistry).increment();
        }
    }

    private TossCancelResponse cancelThroughTossLimit(String paymentKey, String reason, String idempotencyKey) {
        return tossBulkhead.executeSupplier(() -> tossCircuitBreaker.executeSupplier(
                () -> cancelForUser(paymentKey, reason, idempotencyKey)));
    }

    // 목록에 없는 4xx도 거절이라 차단기가 장애로 세지 않게 바꿈. 같은 키로 다시 보내도 같은 거절이라 재시도도 안 함
    private TossCancelResponse cancelForUser(String paymentKey, String reason, String idempotencyKey) {
        try {
            return tossPaymentsClient.cancelPayment(paymentKey, reason, idempotencyKey);
        } catch (TossUnlistedClientErrorException e) {
            throw new ExternalApiException(PAYMENT_GATEWAY_API_ERROR, e.getMessage(), e);
        }
    }

    @Retryable(
            retryFor = {GatewayTransientException.class},
            maxAttemptsExpression = "${retry.toss.max-attempts}",
            backoff = @Backoff(delayExpression = "${retry.toss.delay}",
                    multiplierExpression = "${retry.toss.multiplier}")
    )
    @Override
    public PaymentInquiryResult inquirePayment(String paymentKey) {
        Timer.Sample sample = Timer.start(meterRegistry);
        String result = "success";
        try {
            log.debug("[Toss API] inquirePayment 호출. paymentKey: {}", paymentKey);
            TossInquiryResponse tossResponse = tossPaymentsClient.inquirePayment(paymentKey);
            return toInquiryResult(tossResponse);
        } catch (TossRetryableException | ResourceAccessException e) {
            // 조회는 다시 보내도 안전
            result = "fail";
            throw new GatewayTransientException(e);
        } catch (TossPaymentNotFoundException e) {
            result = "fail";
            throw new PaymentNotFoundException();
        } catch (TossMerchantConfigException e) {
            result = "fail";
            throw new ExternalApiException(PAYMENT_GATEWAY_CONFIG_ERROR, e.getMessage(), e);
        } catch (Exception e) {
            result = "fail";
            throw new ExternalApiException(PAYMENT_GATEWAY_API_ERROR, e.getMessage(), e);
        } finally {
            sample.stop(Timer.builder("toss_api_duration").tag("method", "inquire").register(meterRegistry));
            Counter.builder("toss_api_call_total")
                    .tag("method", "inquire").tag("result", result)
                    .register(meterRegistry).increment();
        }
    }

    private PaymentInquiryResult toInquiryResult(TossInquiryResponse tossResponse) {
        GatewayPaymentStatus status = switch (tossResponse.status()) {
            case "DONE" -> GatewayPaymentStatus.DONE;
            case "CANCELED", "ABORTED", "EXPIRED" -> GatewayPaymentStatus.CANCELED;
            case "READY" -> GatewayPaymentStatus.READY;
            case "IN_PROGRESS", "WAITING_FOR_DEPOSIT" -> GatewayPaymentStatus.IN_PROGRESS;
            default -> GatewayPaymentStatus.UNKNOWN;
        };
        return new PaymentInquiryResult(status, tossResponse.paymentKey(), tossResponse.orderId(), tossResponse.totalAmount(), tossResponse.method(), tossResponse.approvedAt());
    }
}
