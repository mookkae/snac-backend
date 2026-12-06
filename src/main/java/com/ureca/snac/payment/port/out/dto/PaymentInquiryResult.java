package com.ureca.snac.payment.port.out.dto;

import java.time.OffsetDateTime;
import java.util.Objects;

public record PaymentInquiryResult(
        GatewayPaymentStatus status,
        String paymentKey,
        String orderId,
        Long totalAmount,
        String method,
        OffsetDateTime approvedAt
) {
    public boolean isDone() {
        return status == GatewayPaymentStatus.DONE;
    }

    // paymentKey는 브라우저가 보낸 값이라 조회 결과가 이 주문의 결제인지 확인
    public boolean isFor(String orderId) {
        return Objects.equals(this.orderId, orderId);
    }

    public boolean isCanceledOrFailed() {
        return status == GatewayPaymentStatus.CANCELED || status == GatewayPaymentStatus.FAILED;
    }
}
