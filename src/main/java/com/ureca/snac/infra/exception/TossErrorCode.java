package com.ureca.snac.infra.exception;

import lombok.Getter;
import lombok.RequiredArgsConstructor;

@Getter
@RequiredArgsConstructor
public enum TossErrorCode {
    // 4xx 사용자 입력/상태 문제
    INVALID_CARD_EXPIRATION("INVALID_CARD_EXPIRATION", false),
    INVALID_CARD_NUMBER("INVALID_CARD_NUMBER", false),
    INVALID_CARD_INFO("INVALID_CARD_INFO", false),
    INVALID_CVV("INVALID_CVV", false),
    REJECT_CARD_COMPANY("REJECT_CARD_COMPANY", false),
    NOT_ENOUGH_BALANCE("NOT_ENOUGH_BALANCE", false),
    INVALID_STOPPED_CARD("INVALID_STOPPED_CARD", false),
    EXCEED_MAX_DAILY_PAYMENT_COUNT("EXCEED_MAX_DAILY_PAYMENT_COUNT", false),
    EXCEED_MAX_PAYMENT_AMOUNT("EXCEED_MAX_PAYMENT_AMOUNT", false),
    INVALID_AMOUNT("INVALID_AMOUNT", false),
    BELOW_MINIMUM_AMOUNT("BELOW_MINIMUM_AMOUNT", false),

    // 인증·설정 문제
    INVALID_API_KEY("INVALID_API_KEY", false),
    UNAUTHORIZED_KEY("UNAUTHORIZED_KEY", false),
    INVALID_AUTHORIZATION("INVALID_AUTHORIZATION", false),
    FORBIDDEN_REQUEST("FORBIDDEN_REQUEST", false),
    NOT_FOUND_PAYMENT("NOT_FOUND_PAYMENT", false),
    NOT_FOUND_PAYMENT_SESSION("NOT_FOUND_PAYMENT_SESSION", false),

    // 5xx 일시 장애
    PROVIDER_ERROR("PROVIDER_ERROR", true),
    FAILED_INTERNAL_SYSTEM_PROCESSING("FAILED_INTERNAL_SYSTEM_PROCESSING", true),
    UNKNOWN_PAYMENT_ERROR("UNKNOWN_PAYMENT_ERROR", true),
    SERVICE_UNAVAILABLE("SERVICE_UNAVAILABLE", true),
    TIMEOUT("TIMEOUT", true),
    PG_PROVIDER_ERROR("PG_PROVIDER_ERROR", true),

    // 이미 처리된 케이스
    ALREADY_PROCESSED_PAYMENT("ALREADY_PROCESSED_PAYMENT", false),
    ALREADY_CANCELED_PAYMENT("ALREADY_CANCELED_PAYMENT", false),
    NOT_CANCELABLE_PAYMENT("NOT_CANCELABLE_PAYMENT", false),
    // 이유가 정해진 취소 거절이라 다시 보내도 같은 답
    EXCEED_MAX_REFUND_DUE("EXCEED_MAX_REFUND_DUE", false),
    NOT_CANCELABLE_AMOUNT("NOT_CANCELABLE_AMOUNT", false),
    EXCEED_CANCEL_LIMIT("EXCEED_CANCEL_LIMIT", false),
    NOT_CANCELABLE_PAYMENT_FOR_DORMANT_USER("NOT_CANCELABLE_PAYMENT_FOR_DORMANT_USER", false),
    REFUND_REJECTED("REFUND_REJECTED", false),
    FAILED_CLOSED_ACCOUNT_REFUND("FAILED_CLOSED_ACCOUNT_REFUND", false),

    // 거절이 아니라 처리 중이라 같은 키로 다시 물으면 첫 결과
    IDEMPOTENT_REQUEST_PROCESSING("IDEMPOTENT_REQUEST_PROCESSING", true),

    UNKNOWN("UNKNOWN_ERROR", true);

    private final String code;
    private final boolean retryable;

    public static TossErrorCode fromCode(String codeString) {
        for (TossErrorCode errorCode : TossErrorCode.values()) {
            if (errorCode.getCode().equals(codeString)) {
                return errorCode;
            }
        }
        return UNKNOWN;
    }
}
