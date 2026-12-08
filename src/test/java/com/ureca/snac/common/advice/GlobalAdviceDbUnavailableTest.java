package com.ureca.snac.common.advice;

import com.ureca.snac.common.ApiResponse;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.transaction.CannotCreateTransactionException;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * DB 커넥션을 얻지 못한 요청이 다시 시도하라는 503을 받는지
 */
@DisplayName("DB 커넥션 실패 응답 단위 테스트")
class GlobalAdviceDbUnavailableTest {

    private final GlobalAdvice advice = new GlobalAdvice();

    // 트랜잭션을 시작하려다 커넥션을 못 빌린 경우(@Transactional 메서드)
    @Test
    @DisplayName("트랜잭션 시작 실패는 일시적으로 처리할 수 없다는 503으로 답한다")
    void transactionStartFailureIsServiceUnavailable() {
        // given
        CannotCreateTransactionException e = new CannotCreateTransactionException("Could not open JPA EntityManager for transaction");

        // when
        ResponseEntity<ApiResponse<?>> response = advice.handleDbUnavailable(e);

        // then
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
        assertThat(response.getBody().getCode()).isEqualTo("SERVICE_TEMPORARILY_UNAVAILABLE_503");
    }

    // 트랜잭션 밖 조회처럼 저장소 호출에서 커넥션을 못 빌린 경우
    @Test
    @DisplayName("저장소 호출의 커넥션 실패도 같은 503으로 답한다")
    void repositoryConnectionFailureIsServiceUnavailable() {
        // given
        DataAccessResourceFailureException e = new DataAccessResourceFailureException("Unable to acquire JDBC Connection");

        // when
        ResponseEntity<ApiResponse<?>> response = advice.handleDbUnavailable(e);

        // then
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
        assertThat(response.getBody().getCode()).isEqualTo("SERVICE_TEMPORARILY_UNAVAILABLE_503");
    }
}
