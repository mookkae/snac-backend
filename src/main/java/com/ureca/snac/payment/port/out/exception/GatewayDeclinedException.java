package com.ureca.snac.payment.port.out.exception;

import static com.ureca.snac.common.BaseCode.GATEWAY_PAYMENT_DECLINED;

public class GatewayDeclinedException extends PortGatewayException {

    public GatewayDeclinedException() {
        super(GATEWAY_PAYMENT_DECLINED);
    }
}
