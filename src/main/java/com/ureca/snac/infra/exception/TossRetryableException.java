package com.ureca.snac.infra.exception;

import com.ureca.snac.common.exception.ExternalApiException;
import lombok.Getter;

import static com.ureca.snac.common.BaseCode.PAYMENT_GATEWAY_TRANSIENT_ERROR;

@Getter
public class TossRetryableException extends ExternalApiException {

    private final TossFailure failure;

    public TossRetryableException(TossFailure failure) {
        super(PAYMENT_GATEWAY_TRANSIENT_ERROR);
        this.failure = failure;
    }
}
