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

    // 4xx인데 토스 문서 설명이 카드사·PG 쪽 오류인 승인 코드
    private static final Set<String> PROVIDER_SIDE_CLIENT_ERRORS = Set.of("CARD_PROCESSING_ERROR", "PROVIDER_ERROR");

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
}
