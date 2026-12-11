package com.ureca.snac.infra.exception;

import com.ureca.snac.infra.exception.TossConfirmErrorCode.Group;
import org.springframework.http.HttpStatusCode;

import java.util.HashSet;
import java.util.Set;

/**
 * 토스가 돌려준 오류 코드와, 그것이 결제사(토스·카드사·PG) 쪽 오류인지
 */
public record TossFailure(
        String code,
        boolean providerSide
) {

    private static final String NO_RESPONSE = "NO_RESPONSE";

    public TossFailure {
        if (code == null || code.isBlank()) {
            throw new IllegalArgumentException("토스 실패 코드는 비어 있을 수 없다");
        }
    }

    // 4xx라도 문서상 카드사·PG 오류면 결제사 쪽
    public static TossFailure of(HttpStatusCode status, String code) {
        return new TossFailure(code, status.is5xxServerError() || in(Group.PROVIDER_SIDE, code));
    }

    private static boolean in(Group group, String code) {
        return TossConfirmErrorCode.groupOf(code).filter(group::equals).isPresent();
    }

    public static TossFailure noResponse() {
        return new TossFailure(NO_RESPONSE, true);
    }

    // 문서에 있는 결제사 쪽 코드와 응답 없음
    public static Set<String> documentedProviderSideCodes() {
        Set<String> codes = new HashSet<>(TossConfirmErrorCode.codesOf(Group.PROVIDER_SIDE));
        codes.add(NO_RESPONSE);
        return Set.copyOf(codes);
    }

    public boolean customerDecline() {
        return in(Group.CUSTOMER_DECLINE, code);
    }

    public boolean merchantConfig() {
        return in(Group.MERCHANT_CONFIG, code);
    }
}
