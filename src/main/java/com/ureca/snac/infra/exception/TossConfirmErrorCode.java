package com.ureca.snac.infra.exception;

import lombok.Getter;
import lombok.RequiredArgsConstructor;

import java.util.Arrays;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;

import static com.ureca.snac.infra.exception.TossConfirmErrorCode.Group.*;

/**
 * 토스 문서 결제 승인 오류 표의 코드와 묶음
 */
@Getter
@RequiredArgsConstructor
public enum TossConfirmErrorCode {

    // 결제사 쪽: 승인 5xx와 문서상 카드사·PG 오류인 400
    FAILED_INTERNAL_SYSTEM_PROCESSING(PROVIDER_SIDE),
    FAILED_PAYMENT_INTERNAL_SYSTEM_PROCESSING(PROVIDER_SIDE),
    FAILED_CARD_COMPANY_RESPONSE(PROVIDER_SIDE),
    UNKNOWN_PAYMENT_ERROR(PROVIDER_SIDE),
    CARD_PROCESSING_ERROR(PROVIDER_SIDE),
    PROVIDER_ERROR(PROVIDER_SIDE),

    // 손님 쪽 이유의 거절
    REJECT_CARD_PAYMENT(CUSTOMER_DECLINE),
    REJECT_ACCOUNT_PAYMENT(CUSTOMER_DECLINE),
    REJECT_TOSSPAY_INVALID_ACCOUNT(CUSTOMER_DECLINE),
    NOT_AVAILABLE_BANK(CUSTOMER_DECLINE),
    NOT_AVAILABLE_PAYMENT(CUSTOMER_DECLINE),
    INVALID_REJECT_CARD(CUSTOMER_DECLINE),
    INVALID_CARD_LOST_OR_STOLEN(CUSTOMER_DECLINE),
    INVALID_PASSWORD(CUSTOMER_DECLINE),
    INVALID_CARD_INSTALLMENT_PLAN(CUSTOMER_DECLINE),
    INVALID_ACCOUNT_INFO_RE_REGISTER(CUSTOMER_DECLINE),
    NOT_ALLOWED_POINT_USE(CUSTOMER_DECLINE),
    NOT_SUPPORTED_INSTALLMENT_PLAN_CARD_OR_MERCHANT(CUSTOMER_DECLINE),
    NOT_SUPPORTED_MONTHLY_INSTALLMENT_PLAN(CUSTOMER_DECLINE),
    RESTRICTED_TRANSFER_ACCOUNT(CUSTOMER_DECLINE),
    EXCEED_MAX_CARD_INSTALLMENT_PLAN(CUSTOMER_DECLINE),
    EXCEED_MAX_ONE_DAY_WITHDRAW_AMOUNT(CUSTOMER_DECLINE),
    EXCEED_MAX_ONE_TIME_WITHDRAW_AMOUNT(CUSTOMER_DECLINE),
    EXCEED_MAX_AMOUNT(CUSTOMER_DECLINE),
    EXCEED_MAX_MONTHLY_PAYMENT_AMOUNT(CUSTOMER_DECLINE),
    EXCEED_MAX_AUTH_COUNT(CUSTOMER_DECLINE),
    EXCEED_MAX_ONE_DAY_AMOUNT(CUSTOMER_DECLINE),
    FDS_ERROR(CUSTOMER_DECLINE),

    // 인증 키·가맹점 등록 정보 오류(INVALID_AUTHORIZATION은 표 밖 목록 안 코드)
    INVALID_REQUEST(MERCHANT_CONFIG),
    NOT_FOUND_TERMINAL_ID(MERCHANT_CONFIG),
    INVALID_UNREGISTERED_SUBMALL(MERCHANT_CONFIG),
    NOT_REGISTERED_BUSINESS(MERCHANT_CONFIG),
    INVALID_AUTHORIZE_AUTH(MERCHANT_CONFIG),
    INCORRECT_BASIC_AUTH_FORMAT(MERCHANT_CONFIG),
    INVALID_API_KEY(MERCHANT_CONFIG),
    UNAUTHORIZED_KEY(MERCHANT_CONFIG),
    INVALID_AUTHORIZATION(MERCHANT_CONFIG),
    FORBIDDEN_REQUEST(MERCHANT_CONFIG);

    public enum Group {
        PROVIDER_SIDE,
        CUSTOMER_DECLINE,
        MERCHANT_CONFIG
    }

    private static final Map<String, TossConfirmErrorCode> BY_NAME = Arrays.stream(values())
            .collect(Collectors.toUnmodifiableMap(Enum::name, Function.identity()));

    private final Group group;

    public static Optional<Group> groupOf(String code) {
        return Optional.ofNullable(BY_NAME.get(code)).map(TossConfirmErrorCode::getGroup);
    }

    public static Set<String> codesOf(Group group) {
        return Arrays.stream(values())
                .filter(code -> code.group == group)
                .map(Enum::name)
                .collect(Collectors.toUnmodifiableSet());
    }
}
