package com.ureca.snac.infra.exception;

import com.ureca.snac.common.exception.ExternalApiException;
import lombok.Getter;

import static com.ureca.snac.common.BaseCode.PAYMENT_GATEWAY_CONFIG_ERROR;

/**
 * 인증 키·가맹점 등록 정보 오류. 다시 물어도 같은 답이라 재시도 예외가 아님
 */
@Getter
public class TossMerchantConfigException extends ExternalApiException {

    private final TossFailure failure;

    public TossMerchantConfigException(TossFailure failure) {
        super(PAYMENT_GATEWAY_CONFIG_ERROR);
        this.failure = failure;
    }
}
