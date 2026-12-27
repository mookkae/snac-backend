package com.ureca.snac.payment.service;

import com.ureca.snac.common.notification.SlackNotifier;
import com.ureca.snac.common.notification.dto.SlackAttachment;
import com.ureca.snac.common.notification.dto.SlackField;
import com.ureca.snac.common.notification.dto.SlackMessage;
import com.ureca.snac.payment.event.alert.AutoCancelFailureEvent;
import com.ureca.snac.payment.event.alert.CompensationFailureEvent;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.List;

@Slf4j
@Component
@RequiredArgsConstructor
public class PaymentAlertNotifier {

    private final SlackNotifier slackNotifier;

    public void alertAutoCancelFailure(AutoCancelFailureEvent event) {
        List<SlackField> fields = List.of(
                SlackField.of("Payment ID", String.valueOf(event.paymentId())),
                SlackField.of("Payment Key", event.paymentKey()),
                SlackField.of("Order ID", event.orderId()),
                SlackField.of("Amount", event.amount() + "원"),
                SlackField.longField("DB Error", event.dbErrorMessage()),
                SlackField.longField("Cancel Error", event.cancelErrorMessage()),
                SlackField.longField("조치",
                        """
                                대사 스케줄러가 자동 복구를 시도합니다.
                                스케줄러 복구 실패 알림 수신 시:
                                1. Toss 관리자 콘솔에서 결제 상태 확인
                                2. 수동 취소 또는 DB 동기화 결정
                                3. Payment ID로 DB 상태 확인
                                """)
        );
        SlackAttachment attachment = SlackAttachment.danger(fields);
        SlackMessage message = SlackMessage.of("CRITICAL: 결제 자동취소 실패", attachment);

        log.error("[CRITICAL] Auto-Cancel 실패! paymentKey: {}, orderId: {}",
                event.paymentKey(), event.orderId());
        slackNotifier.sendAsync(message);
    }

    public void alertCompensationFailure(CompensationFailureEvent event) {
        List<SlackField> fields = List.of(
                SlackField.of("Payment ID", String.valueOf(event.paymentId())),
                SlackField.of("Member ID", String.valueOf(event.memberId())),
                SlackField.of("Payment Key", event.paymentKey()),
                SlackField.of("Order ID", event.orderId()),
                SlackField.of("Amount", event.amount() + "원"),
                SlackField.of("Cancel Reason", event.cancelReason()),
                SlackField.of("Canceled At", event.canceledAt().toString()),
                SlackField.longField("Original Error", event.originalErrorMessage()),
                SlackField.longField("Compensation Error", event.compensationErrorMessage()),
                SlackField.longField("조치",
                        """
                                1. Toss 관리자 콘솔에서 취소 상태 확인
                                2. DB에서 Payment 상태 확인 (CANCELED 여부)
                                3. Wallet 잔액 수동 조정 필요
                                4. AssetHistory 기록 수동 추가
                                """)
        );
        SlackAttachment attachment = SlackAttachment.danger(fields);
        SlackMessage message = SlackMessage.of("CRITICAL: 결제 취소 보상 처리 실패", attachment);

        log.error("[CRITICAL] 보상 처리 실패! paymentId: {}, memberId: {}, amount: {}",
                event.paymentId(), event.memberId(), event.amount());
        slackNotifier.sendAsync(message);
    }

    public void alertTossCircuitOpened() {
        List<SlackField> fields = List.of(
                SlackField.longField("상태", "토스 승인·사용자 취소가 연달아 실패하거나 느려, 충전 승인과 사용자 취소를 토스에 보내지 않음(자동 환불은 그대로 보냄). 손님은 결제 시스템 장애 안내를 받음"),
                SlackField.longField("조치", "토스 상태 확인, 길어지면 손님 공지. 차단 전에 답을 못 받은 충전·취소는 직접 처리하지 말 것: 토스가 회복되면 대사가 토스에 물어 끝내고, 오래 남으면 \"확정되지 못한 결제\"·\"끝나지 못한 취소\" 알림이 따로 옴. 차단기는 정해진 시간 뒤 시험 호출로 회복을 확인함")
        );
        SlackAttachment attachment = SlackAttachment.danger(fields);
        SlackMessage message = SlackMessage.of("CRITICAL: 토스 장애로 충전 승인과 사용자 취소를 멈춤", attachment);

        log.error("[토스 차단] 차단기 열림");
        slackNotifier.sendAsync(message);
    }

    public void alertReconciliationAutoCanceled(Long paymentId, String orderId, Long amount, String paymentKey) {
        List<SlackField> fields = List.of(
                SlackField.of("Payment ID", String.valueOf(paymentId)),
                SlackField.of("Payment Key", paymentKey),
                SlackField.of("Order ID", orderId),
                SlackField.of("Amount", amount + "원"),
                SlackField.longField("조치", "자동 취소 완료. 추가 조치 불필요")
        );
        SlackAttachment attachment = SlackAttachment.warning(fields);
        SlackMessage message = SlackMessage.of("대사: 미결 결제 자동 취소 완료", attachment);

        log.warn("[대사] 자동 취소 완료. paymentId: {}, orderId: {}", paymentId, orderId);
        slackNotifier.sendAsync(message);
    }

    // 문구가 복구 완료라 동결을 푼 뒤에만 호출
    public void alertCancellationRejectedByGateway(Long paymentId, String orderId, Long amount,
                                                String paymentKey, String source) {
        List<SlackField> fields = List.of(
                SlackField.of("Payment ID", String.valueOf(paymentId)),
                SlackField.of("Payment Key", paymentKey),
                SlackField.of("Order ID", orderId),
                SlackField.of("Amount", amount + "원"),
                SlackField.of("발생 경로", source),
                SlackField.longField("처리 결과", "frozen 해제 + Payment SUCCESS 복구 완료"),
                SlackField.longField("조치",
                        """
                                1. 앱 로그 '[외부 API 에러]'에서 토스의 거절 이유 확인
                                2. 사용자에게 취소 불가 안내 필요
                                3. 토스 콘솔에서 대신 취소할 때는 먼저 손님 머니를 같은 금액만큼 빼고, 취소된 뒤 Payment를 CANCELED로 바꿀 것. 앱은 콘솔 취소를 모르므로, 그대로 두면 환불과 머니가 함께 남거나 나중에 머니가 또 빠질 수 있음
                                """)
        );
        SlackAttachment attachment = SlackAttachment.warning(fields);
        SlackMessage message = SlackMessage.of("WARNING: Toss 취소 거절 - frozen 복구 완료", attachment);

        log.warn("[취소 거절] Toss NOT_CANCELABLE. frozen 복구 완료. paymentId: {}, source: {}",
                paymentId, source);
        slackNotifier.sendAsync(message);
    }

    public void alertReconciliationRefundRejected(Long paymentId, String orderId, Long amount, String paymentKey) {
        List<SlackField> fields = List.of(
                SlackField.of("Payment ID", String.valueOf(paymentId)),
                SlackField.of("Payment Key", paymentKey),
                SlackField.of("Order ID", orderId),
                SlackField.of("Amount", amount + "원"),
                SlackField.longField("상태", "손님은 결제했지만 머니도 환불도 못 받음(토스 DONE, Payment RECONCILING). 대사가 환불을 계속 다시 시도하고, 거절되는 동안 이 알림이 반복됨"),
                SlackField.longField("조치",
                        """
                                1. 앱 로그 '[외부 API 에러]'에서 토스의 거절 이유 확인
                                2. 토스 콘솔에서 취소되면 DB는 고치지 말 것. 대사가 맞춤
                                3. 토스 밖에서 돌려줄 때는 먼저 Payment를 CANCELED로 바꿀 것. 그대로 두면 거절이 풀렸을 때 대사가 또 환불함
                                """)
        );
        SlackAttachment attachment = SlackAttachment.danger(fields);
        SlackMessage message = SlackMessage.of("CRITICAL: 충전 환불을 토스가 거절", attachment);

        log.error("[CRITICAL] 대사 충전 환불 거절! paymentId: {}, orderId: {}", paymentId, orderId);
        slackNotifier.sendAsync(message);
    }

    public void alertReconciliationCancelFailed(Long paymentId, String orderId, Long amount,
                                                String paymentKey, String errorMessage) {
        List<SlackField> fields = List.of(
                SlackField.of("Payment ID", String.valueOf(paymentId)),
                SlackField.of("Payment Key", paymentKey),
                SlackField.of("Order ID", orderId),
                SlackField.of("Amount", amount + "원"),
                SlackField.longField("Error", errorMessage),
                SlackField.longField("조치",
                        """
                                1. Toss 관리자 콘솔에서 결제 상태 확인
                                2. 수동 취소 또는 DB 동기화 결정
                                3. Payment ID로 DB 상태 확인
                                """)
        );
        SlackAttachment attachment = SlackAttachment.danger(fields);
        SlackMessage message = SlackMessage.of("CRITICAL: 대사 자동 취소 실패", attachment);

        log.error("[CRITICAL] 대사 자동 취소 실패! paymentId: {}, orderId: {}, error: {}",
                paymentId, orderId, errorMessage);
        slackNotifier.sendAsync(message);
    }
}