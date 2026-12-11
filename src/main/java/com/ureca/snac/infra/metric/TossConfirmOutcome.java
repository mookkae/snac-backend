package com.ureca.snac.infra.metric;

import com.ureca.snac.infra.exception.TossFailure;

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
        REJECTED,
        OTHER;

        public String label() {
            return name().toLowerCase(Locale.ROOT);
        }
    }

    // 토스 실패는 목록 밖 4xx까지 모두 재시도 예외로 올라와서, 종류는 재시도 여부가 아니라 결제사 쪽인지로 정함
    public static TossConfirmOutcome failed(TossFailure failure) {
        return new TossConfirmOutcome(failure.providerSide() ? Kind.PROVIDER_ERROR : Kind.DECLINED, failure.code(), true);
    }

    public static TossConfirmOutcome approved() {
        return new TossConfirmOutcome(Kind.APPROVED, NO_CODE, false);
    }

    public static TossConfirmOutcome declined() {
        return new TossConfirmOutcome(Kind.DECLINED, NO_CODE, false);
    }

    public static TossConfirmOutcome rejected() {
        return new TossConfirmOutcome(Kind.REJECTED, NO_CODE, false);
    }

    public static TossConfirmOutcome other() {
        return new TossConfirmOutcome(Kind.OTHER, NO_CODE, false);
    }
}
