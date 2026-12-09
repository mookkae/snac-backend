package com.ureca.snac.payment.port.out;

import com.ureca.snac.payment.port.out.dto.PaymentCancelResult;
import com.ureca.snac.payment.port.out.dto.PaymentConfirmResult;
import com.ureca.snac.payment.port.out.dto.PaymentInquiryResult;

/**
 * 외부 결제 게이트웨이 포트
 * infra DTO·예외가 이 경계 밖으로 노출되지 않도록 어댑터에서 도메인 타입으로 변환한다.
 */
public interface PaymentGatewayPort {

    /**
     * 결제 승인을 요청한다.
     *
     * @param paymentKey 결제 건 식별키
     * @param orderId    우리 시스템의 고유 주문번호
     * @param amount     승인할 금액
     * @return 도메인 표준 승인 결과
     */
    PaymentConfirmResult confirmPayment(String paymentKey, String orderId, Long amount);

    /**
     * 결제 취소를 요청한다. 상한·차단기를 지나지 않아 토스 장애 중에도 보내야 하는 자동 환불이 쓴다.
     *
     * @param paymentKey 결제건 식별키
     * @param reason     취소 사유
     * @return 우리 시스템의 표준 결제 취소응답 DTO
     */
    PaymentCancelResult cancelPayment(String paymentKey, String reason);

    /**
     * 사용자가 요청한 결제 취소. 토스 상한·차단기를 승인과 함께 지난다.
     * 자동 환불과 대사는 막지 않으므로 cancelPayment·cancelPaymentAttempt를 쓴다.
     *
     * @param paymentKey 결제건 식별키
     * @param reason     취소 사유
     * @return 우리 시스템의 표준 결제 취소응답 DTO
     */
    PaymentCancelResult cancelPaymentByUser(String paymentKey, String reason);

    /**
     * 결제 취소를 한 번의 시도로 요청한다. 토스는 같은 멱등키에 첫 응답을 다시 주므로 시도마다 새 attemptId를 넘긴다.
     *
     * @param paymentKey 결제건 식별키
     * @param reason     취소 사유
     * @param attemptId  시도 식별값
     * @return 우리 시스템의 표준 결제 취소응답 DTO
     */
    PaymentCancelResult cancelPaymentAttempt(String paymentKey, String reason, String attemptId);

    /**
     * paymentKey로 결제 상태를 조회한다. 결제위젯 시크릿 키로는 주문번호 조회를 부를 수 없다.
     *
     * @param paymentKey 결제건 식별키
     * @return 도메인 표준 조회 결과
     */
    PaymentInquiryResult inquirePayment(String paymentKey);
}
