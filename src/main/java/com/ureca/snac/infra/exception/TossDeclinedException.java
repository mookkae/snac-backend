package com.ureca.snac.infra.exception;

import com.ureca.snac.common.exception.BusinessException;
import lombok.Getter;

import static com.ureca.snac.common.BaseCode.GATEWAY_PAYMENT_DECLINED;

/**
 * 승인의 목록 밖 손님 거절. 재시도 예외가 아니라 차단기가 세지 않음
 */
@Getter
public class TossDeclinedException extends BusinessException {

    private final TossFailure failure;

    public TossDeclinedException(TossFailure failure) {
        super(GATEWAY_PAYMENT_DECLINED);
        this.failure = failure;
    }
}
