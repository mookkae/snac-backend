package com.ureca.snac.payment.service;

import com.ureca.snac.member.entity.Member;
import com.ureca.snac.payment.dto.PaymentCancelResponse;
import com.ureca.snac.payment.entity.Payment;

/** 결제 도메인 서비스 */
public interface PaymentService {
    /**
     * 결제 위한 사전 준비 PENDING 상태 Payment 객체
     * 결제 생성에 집중
     *
     * @param amount 결제 요청 금액
     * @return 생성된 객체
     */
    Payment preparePayment(Member member, Long amount);

    /**
     * 결제 취소 기능
     * JWT 인증 주체에는 회원 ID가 없어 이메일로 요청자를 조회한다
     *
     * @param paymentKey  취소할 결제 키 (Toss 발급)
     * @param reason      취소 사유
     * @param memberEmail 취소 요청자 이메일
     * @return 결제 취소의 상세 정보 PaymentCancelResponse DTO
     */
    PaymentCancelResponse cancelPayment(String paymentKey, String reason, String memberEmail);

    /**
     * Payment를 CANCELED 상태로 변경
     * Auto-Cancel 등 외부 취소 성공 후 DB 반영 용도
     */
    void markAsCanceled(Long paymentId, String reason);

    /**
     * 결제 확정 전 검증
     * MoneyService에서 외부 API 호출 전 검증 용도 별도 메서드로 분리
     *
     * @param orderId    주문 ID
     * @param paymentKey 결제창에서 받은 결제 키 (승인 전에 남김)
     * @param amount     결제 금액
     * @param memberId 결제 요청자 ID
     * @return 검증된 Payment 엔티티
     */
    Payment findAndValidateForConfirmation(String orderId, String paymentKey, Long amount, Long memberId);
}
