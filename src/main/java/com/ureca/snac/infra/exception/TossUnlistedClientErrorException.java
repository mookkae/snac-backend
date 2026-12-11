package com.ureca.snac.infra.exception;

/**
 * 목록에 없는 코드의 4xx. 재시도 예외로 두어 승인·자동 환불은 재시도하고, 사용자 취소만 거절로 다룬다
 */
public class TossUnlistedClientErrorException extends TossRetryableException {

    public TossUnlistedClientErrorException(TossFailure failure) {
        super(failure);
    }
}
