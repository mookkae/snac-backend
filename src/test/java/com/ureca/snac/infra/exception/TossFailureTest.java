package com.ureca.snac.infra.exception;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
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

    // 토스 문서: CARD_PROCESSING_ERROR "카드사에서 오류가 발생했습니다.", PROVIDER_ERROR "일시적인 오류가 발생했습니다."
    @ParameterizedTest(name = "400 {0} 은 결제사 쪽 오류다")
    @ValueSource(strings = {"CARD_PROCESSING_ERROR", "PROVIDER_ERROR"})
    @DisplayName("문서가 카드사·PG 오류라 한 400은 결제사 쪽 오류다")
    void providerSideClientErrors(String code) {
        // given & when
        TossFailure failure = TossFailure.of(HttpStatus.BAD_REQUEST, code);

        // then
        assertThat(failure.providerSide()).isTrue();
    }

    // 토스 문서: NOT_AVAILABLE_BANK "은행 서비스 시간이 아닙니다.", REJECT_CARD_PAYMENT "한도초과 혹은 잔액부족",
    // INVALID_CARD_NUMBER "카드번호를 다시 확인해주세요."
    @ParameterizedTest(name = "{1} {0} 은 손님 쪽 거절이다")
    @CsvSource({"NOT_AVAILABLE_BANK, 403", "REJECT_CARD_PAYMENT, 403", "INVALID_CARD_NUMBER, 400"})
    @DisplayName("손님 쪽 4xx는 결제사 쪽 오류가 아니다")
    void customerSideClientErrors(String code, int status) {
        // given & when
        TossFailure failure = TossFailure.of(HttpStatusCode.valueOf(status), code);

        // then
        assertThat(failure.providerSide()).isFalse();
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
}
