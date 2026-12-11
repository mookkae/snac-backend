package com.ureca.snac.infra.metric;

import com.ureca.snac.infra.exception.TossConfirmErrorCode;
import com.ureca.snac.infra.exception.TossConfirmErrorCode.Group;
import com.ureca.snac.infra.exception.TossFailure;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * 토스 승인 시도 하나의 결과. 알림 라벨이 되는 종류와 코드
 */
public record TossConfirmOutcome(
        Kind kind,
        String code,
        boolean retryable
) {

    private static final String NO_CODE = "NONE";

    public enum Kind {
        APPROVED,
        PROVIDER_ERROR,
        DECLINED,
        MERCHANT_CONFIG,
        REJECTED,
        OTHER;

        public String label() {
            return name().toLowerCase(Locale.ROOT);
        }
    }

    public static TossConfirmOutcome approved() {
        return new TossConfirmOutcome(Kind.APPROVED, NO_CODE, false);
    }

    // 다시 묻는 목록 밖 4xx도 있어 종류는 결제사 쪽 여부로 정함
    public static TossConfirmOutcome failed(TossFailure failure) {
        return new TossConfirmOutcome(failure.providerSide() ? Kind.PROVIDER_ERROR : Kind.DECLINED, failure.code(), true);
    }

    public static TossConfirmOutcome declined() {
        return new TossConfirmOutcome(Kind.DECLINED, NO_CODE, false);
    }

    // 다시 묻지 않아 첫 시도가 곧 주문의 결과
    public static TossConfirmOutcome declined(TossFailure failure) {
        return new TossConfirmOutcome(Kind.DECLINED, failure.code(), false);
    }

    public static TossConfirmOutcome merchantConfig(TossFailure failure) {
        return new TossConfirmOutcome(Kind.MERCHANT_CONFIG, failure.code(), false);
    }

    public static TossConfirmOutcome rejected() {
        return new TossConfirmOutcome(Kind.REJECTED, NO_CODE, false);
    }

    public static TossConfirmOutcome other() {
        return new TossConfirmOutcome(Kind.OTHER, NO_CODE, false);
    }

    // 알림이 보는 결과: 알려진 결제사 쪽 오류와 설정 오류
    public static List<TossConfirmOutcome> alerted() {
        List<TossConfirmOutcome> outcomes = new ArrayList<>();
        TossFailure.documentedProviderSideCodes().forEach(code -> outcomes.add(new TossConfirmOutcome(Kind.PROVIDER_ERROR, code, false)));
        TossConfirmErrorCode.codesOf(Group.MERCHANT_CONFIG).forEach(code -> outcomes.add(new TossConfirmOutcome(Kind.MERCHANT_CONFIG, code, false)));
        return outcomes;
    }
}
