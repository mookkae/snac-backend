package com.ureca.snac.infra;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.ureca.snac.common.exception.ExternalApiException;
import com.ureca.snac.infra.dto.response.TossErrorResponse;
import com.ureca.snac.infra.exception.*;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpMethod;
import org.springframework.http.client.ClientHttpResponse;
import org.springframework.lang.NonNull;
import org.springframework.web.client.ResponseErrorHandler;

import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;

import static com.ureca.snac.common.BaseCode.PAYMENT_GATEWAY_API_ERROR;

/**
 * 토스 API 오류 응답을 infra 예외로 바꿈
 */
@Slf4j
@RequiredArgsConstructor
public class TossPaymentsErrorHandler implements ResponseErrorHandler {

    private final ObjectMapper objectMapper;

    @Override
    public boolean hasError(@NonNull final ClientHttpResponse response) throws IOException {
        return response.getStatusCode().is4xxClientError() ||
                response.getStatusCode().is5xxServerError();
    }

    @Override
    public void handleError(@NonNull final URI url,
                            @NonNull final HttpMethod method,
                            @NonNull final ClientHttpResponse response) throws IOException {
        String responseBody = new String(response.getBody().readAllBytes(),
                StandardCharsets.UTF_8);

        log.error("[외부 API 에러] Toss API 호출 실패 Status : {}, URL : {}, responseBody : {}",
                response.getStatusCode(), url, responseBody);

        TossErrorResponse errorResponse;
        try {
            errorResponse = objectMapper.readValue(responseBody, TossErrorResponse.class);

        } catch (JsonProcessingException e) {
            log.error("[외부 API 에러] 토스 응답 파싱 실패. Raw Body: {}", responseBody);
            throw new TossPaymentsApiCallException();
        }

        TossErrorCode errorCode = TossErrorCode.fromCode(errorResponse.code());
        TossFailure failure = TossFailure.of(response.getStatusCode(), errorResponse.code());

        if (errorCode == TossErrorCode.UNKNOWN && response.getStatusCode().is4xxClientError()) {
            throw new TossUnlistedClientErrorException(failure);
        }

        if (errorCode.isRetryable()) {
            throw new TossRetryableException(failure);
        }

        switch (errorCode) {
            case INVALID_CARD_EXPIRATION:
            case INVALID_CARD_NUMBER:
            case REJECT_CARD_COMPANY:
            case INVALID_STOPPED_CARD:
                throw new TossInvalidCardInfoException();

            case NOT_ENOUGH_BALANCE:
            case EXCEED_MAX_DAILY_PAYMENT_COUNT:
            case EXCEED_MAX_PAYMENT_AMOUNT:
                throw new TossNotEnoughBalanceException();

            case INVALID_API_KEY:
            case UNAUTHORIZED_KEY:
            case INVALID_AUTHORIZATION:
            case FORBIDDEN_REQUEST:
                throw new TossMerchantConfigException(failure);

            case NOT_FOUND_PAYMENT:
                throw new TossPaymentNotFoundException();

            case ALREADY_PROCESSED_PAYMENT:
                throw new TossAlreadyProcessedPaymentException();

            case ALREADY_CANCELED_PAYMENT:
                throw new TossAlreadyCanceledPaymentException();

            case NOT_CANCELABLE_PAYMENT:
            case EXCEED_MAX_REFUND_DUE:
            case NOT_CANCELABLE_AMOUNT:
            case EXCEED_CANCEL_LIMIT:
            case NOT_CANCELABLE_PAYMENT_FOR_DORMANT_USER:
            case REFUND_REJECTED:
            case FAILED_CLOSED_ACCOUNT_REFUND:
                throw new TossNotCancelablePaymentException();

            default:
                throw new ExternalApiException(PAYMENT_GATEWAY_API_ERROR);
        }
    }
}
