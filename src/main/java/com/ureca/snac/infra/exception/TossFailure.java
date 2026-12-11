package com.ureca.snac.infra.exception;

import org.springframework.http.HttpStatusCode;

import java.util.Set;

/**
 * 토스가 돌려준 오류 코드와, 그것이 결제사(토스·카드사·PG) 쪽 오류인지
 */
public record TossFailure(
        String code,
        boolean providerSide
) {

    // 4xx지만 토스 문서상 카드사·PG 쪽 오류
    private static final Set<String> PROVIDER_SIDE_CLIENT_ERRORS = Set.of("CARD_PROCESSING_ERROR", "PROVIDER_ERROR");

    // 승인의 목록 밖 손님 쪽 거절(토스 문서)
    private static final Set<String> CUSTOMER_DECLINES = Set.of(
            "REJECT_CARD_PAYMENT", "REJECT_ACCOUNT_PAYMENT", "REJECT_TOSSPAY_INVALID_ACCOUNT",
            "NOT_AVAILABLE_BANK", "NOT_AVAILABLE_PAYMENT", "INVALID_REJECT_CARD", "INVALID_CARD_LOST_OR_STOLEN",
            "INVALID_PASSWORD", "INVALID_CARD_INSTALLMENT_PLAN", "INVALID_ACCOUNT_INFO_RE_REGISTER",
            "NOT_ALLOWED_POINT_USE", "NOT_SUPPORTED_INSTALLMENT_PLAN_CARD_OR_MERCHANT",
            "NOT_SUPPORTED_MONTHLY_INSTALLMENT_PLAN", "RESTRICTED_TRANSFER_ACCOUNT",
            "EXCEED_MAX_CARD_INSTALLMENT_PLAN", "EXCEED_MAX_ONE_DAY_WITHDRAW_AMOUNT",
            "EXCEED_MAX_ONE_TIME_WITHDRAW_AMOUNT", "EXCEED_MAX_AMOUNT", "EXCEED_MAX_MONTHLY_PAYMENT_AMOUNT",
            "EXCEED_MAX_AUTH_COUNT", "EXCEED_MAX_ONE_DAY_AMOUNT", "FDS_ERROR");

    // 승인의 목록 밖 인증 키·가맹점 등록 정보 오류(토스 문서)
    private static final Set<String> MERCHANT_CONFIG_ERRORS = Set.of(
            "INVALID_REQUEST", "NOT_FOUND_TERMINAL_ID", "INVALID_UNREGISTERED_SUBMALL", "NOT_REGISTERED_BUSINESS",
            "INVALID_AUTHORIZE_AUTH", "INCORRECT_BASIC_AUTH_FORMAT");

    public TossFailure {
        if (code == null || code.isBlank()) {
            throw new IllegalArgumentException("토스 실패 코드는 비어 있을 수 없다");
        }
    }

    public static TossFailure of(HttpStatusCode status, String code) {
        return new TossFailure(code, status.is5xxServerError() || PROVIDER_SIDE_CLIENT_ERRORS.contains(code));
    }

    public static TossFailure noResponse() {
        return new TossFailure("NO_RESPONSE", true);
    }

    public boolean customerDecline() {
        return CUSTOMER_DECLINES.contains(code);
    }

    public boolean merchantConfig() {
        return MERCHANT_CONFIG_ERRORS.contains(code);
    }
}
