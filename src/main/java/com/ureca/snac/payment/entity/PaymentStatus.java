package com.ureca.snac.payment.entity;

public enum PaymentStatus {
    /** 토스 승인 전 */
    PENDING {
        @Override
        public boolean canTransitionTo(PaymentStatus next) {
            return next == SUCCESS || next == CANCELED || next == RECONCILING;
        }
    },
    /** 대사가 환불하려고 차지함 */
    RECONCILING {
        @Override
        public boolean canTransitionTo(PaymentStatus next) {
            return next == CANCELED;
        }
    },
    /** 승인 완료 */
    SUCCESS {
        @Override
        public boolean canTransitionTo(PaymentStatus next) {
            return next == CANCEL_REQUESTED || next == CANCELED;
        }
    },
    /** 취소 요청, 머니 동결 */
    CANCEL_REQUESTED {
        @Override
        public boolean canTransitionTo(PaymentStatus next) {
            return next == SUCCESS || next == CANCELED || next == CANCEL_RECONCILING;
        }
    },
    /** 대사가 취소하려고 차지함, 머니 동결 */
    CANCEL_RECONCILING {
        @Override
        public boolean canTransitionTo(PaymentStatus next) {
            return next == SUCCESS || next == CANCELED;
        }
    },
    /** 취소 완료 */
    CANCELED {
        @Override
        public boolean canTransitionTo(PaymentStatus next) {
            return false;
        }
    };

    public abstract boolean canTransitionTo(PaymentStatus next);
}