package com.ureca.snac.infra;

import com.ureca.snac.infra.dto.request.TossCancelRequest;
import com.ureca.snac.infra.dto.request.TossConfirmRequest;
import com.ureca.snac.infra.dto.response.TossCancelResponse;
import com.ureca.snac.infra.dto.response.TossConfirmResponse;
import com.ureca.snac.infra.dto.response.TossInquiryResponse;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

/** 토스페이먼츠 API 호출 */
@Slf4j
@Component
@RequiredArgsConstructor
public class TossPaymentsClient {

    private final RestClient tossPaymentsRestClient;

    /**
     * 결제  승인 API 를 호출하여 최종적으로 결제 완료
     *
     * @param paymentKey 토스페이먼츠가 발급하는 키
     * @param orderId    우리 시스템의 주문번호
     * @param amount     결제 금액
     * @return 결제 승인 후 토스페이먼츠로 받은 응답 정보를 담은 TossConfirmResponse 객체
     */
    public TossConfirmResponse confirmPayment(String paymentKey, String orderId, Long amount) {

        log.info("[외부 API] 토스 페이먼츠 결제 승인 API 호출 시작. 주문번호 : {}", orderId);

        TossConfirmRequest request = new TossConfirmRequest(paymentKey, orderId, amount);

        return tossPaymentsRestClient.post()
                .uri("/v1/payments/confirm")
                .headers(httpHeaders ->
                        httpHeaders.set("Idempotency-Key", "snac-confirm-" + orderId))
                .body(request)
                .retrieve()
                .body(TossConfirmResponse.class);
    }

    /**
     * 결제 취소 API 호출, 응답 TOSS API 명세랑 1:1 매핑
     *
     * @param paymentKey 취소할 결제 키
     * @param reason     취소 이유
     * @param idempotencyKey 멱등키
     * @return TOSS 로부터 받은 응답 객체
     */
    public TossCancelResponse cancelPayment(String paymentKey, String reason, String idempotencyKey) {
        log.info("[외부 API] 토스 페이먼츠 결제 취소 API 호출 시작. 결제 키 : {}", paymentKey);

        TossCancelRequest request = new TossCancelRequest(reason);

        return tossPaymentsRestClient.post()
                .uri("/v1/payments/{paymentKey}/cancel", paymentKey)
                .headers(httpHeaders ->
                        httpHeaders.set("Idempotency-Key", idempotencyKey))
                .body(request)
                .retrieve()
                .body(TossCancelResponse.class);
    }

    /**
     * paymentKey로 결제 정보 조회 API 호출
     *
     * @param paymentKey 결제 키
     * @return 토스페이먼츠 결제 조회 응답
     */
    public TossInquiryResponse inquirePayment(String paymentKey) {
        log.info("[외부 API] 토스 페이먼츠 결제 조회 API 호출 시작. 결제 키 : {}", paymentKey);

        return tossPaymentsRestClient.get()
                .uri("/v1/payments/{paymentKey}", paymentKey)
                .retrieve()
                .body(TossInquiryResponse.class);
    }
}
