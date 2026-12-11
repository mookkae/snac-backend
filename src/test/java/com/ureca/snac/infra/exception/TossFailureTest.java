package com.ureca.snac.infra.exception;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.http.HttpStatus;
import org.springframework.http.HttpStatusCode;

import static org.assertj.core.api.Assertions.assertThat;

class TossFailureTest {

    @Test
    @DisplayName("5xx 오류는 결제사 쪽 오류다")
    void serverErrorIsProviderSide() {
        // given & when
        TossFailure failure = TossFailure.of(HttpStatus.INTERNAL_SERVER_ERROR, "FAILED_CARD_COMPANY_RESPONSE");

        // then
        assertThat(failure.providerSide()).isTrue();
        assertThat(failure.code()).isEqualTo("FAILED_CARD_COMPANY_RESPONSE");
    }

    // 문서상 카드사·PG 오류인 400
    @ParameterizedTest(name = "400 {0} 은 결제사 쪽 오류다")
    @EnumSource(value = TossConfirmErrorCode.class, names = {"CARD_PROCESSING_ERROR", "PROVIDER_ERROR"})
    @DisplayName("문서가 카드사·PG 오류라 한 400은 결제사 쪽 오류다")
    void providerSideClientErrors(TossConfirmErrorCode code) {
        // given & when
        TossFailure failure = TossFailure.of(HttpStatus.BAD_REQUEST, code.name());

        // then
        assertThat(failure.providerSide()).isTrue();
    }

    @Test
    @DisplayName("응답 없이 끊긴 것은 결제사 쪽 오류이고 코드는 NO_RESPONSE다")
    void noResponseIsProviderSide() {
        // given & when
        TossFailure failure = TossFailure.noResponse();

        // then
        assertThat(failure.code()).isEqualTo("NO_RESPONSE");
        assertThat(failure.providerSide()).isTrue();
    }

    // 은행 시간 밖, 한도·잔액 부족, 카드번호 오류
    @ParameterizedTest(name = "{1} {0} 은 손님 쪽 거절이다")
    @CsvSource({"NOT_AVAILABLE_BANK, 403", "REJECT_CARD_PAYMENT, 403", "INVALID_CARD_NUMBER, 400"})
    @DisplayName("손님 쪽 4xx는 결제사 쪽 오류가 아니다")
    void customerSideClientErrors(String code, int status) {
        // given & when
        TossFailure failure = TossFailure.of(HttpStatusCode.valueOf(status), code);

        // then
        assertThat(failure.providerSide()).isFalse();
    }

    // 잔액·한도 부족, 은행 시간 밖, 계좌 잔액 부족, 위험 거래 제한, 일일 한도 초과
    @ParameterizedTest(name = "403 {0} 은 손님 거절이다")
    @EnumSource(value = TossConfirmErrorCode.class,
            names = {"REJECT_CARD_PAYMENT", "NOT_AVAILABLE_BANK", "REJECT_ACCOUNT_PAYMENT", "FDS_ERROR", "EXCEED_MAX_ONE_DAY_AMOUNT"})
    @DisplayName("목록 밖 손님 거절 코드는 손님 거절이다")
    void customerDeclines(TossConfirmErrorCode code) {
        // given & when
        TossFailure failure = TossFailure.of(HttpStatus.FORBIDDEN, code.name());

        // then
        assertThat(failure.customerDecline()).isTrue();
    }

    // 처리 중·뜻 모호·표에 없는 코드와 결제사 쪽 오류는 다시 묻는다
    @ParameterizedTest(name = "{1} {0} 은 손님 거절이 아니다")
    @CsvSource({"IDEMPOTENT_REQUEST_PROCESSING, 409", "ALREADY_PROCESSING_REQUEST, 400", "UNAPPROVED_ORDER_ID, 400",
            "SOMETHING_NEW, 400", "CARD_PROCESSING_ERROR, 400"})
    @DisplayName("다시 묻는 코드와 결제사 쪽 코드는 손님 거절이 아니다")
    void retriedCodesAreNotCustomerDeclines(String code, int status) {
        // given & when
        TossFailure failure = TossFailure.of(HttpStatusCode.valueOf(status), code);

        // then
        assertThat(failure.customerDecline()).isFalse();
    }

    // 단말기·서브몰·사업자·인증 방식 등 가맹점 등록 정보 오류
    @ParameterizedTest(name = "{0} 은 가맹점 설정 오류다")
    @EnumSource(value = TossConfirmErrorCode.class, names = {"NOT_FOUND_TERMINAL_ID", "INVALID_UNREGISTERED_SUBMALL",
            "NOT_REGISTERED_BUSINESS", "INVALID_AUTHORIZE_AUTH", "INCORRECT_BASIC_AUTH_FORMAT", "INVALID_REQUEST"})
    @DisplayName("가맹점 설정 코드는 가맹점 설정 오류이고 손님 거절이 아니다")
    void merchantConfigErrors(TossConfirmErrorCode code) {
        // given & when
        TossFailure failure = TossFailure.of(HttpStatus.BAD_REQUEST, code.name());

        // then
        assertThat(failure.merchantConfig()).isTrue();
        assertThat(failure.customerDecline()).isFalse();
    }
}
