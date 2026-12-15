package dev.mahindra.swiftcart.api;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.CannotGetJdbcConnectionException;

class ApiExceptionHandlerTest {

    private final ApiExceptionHandler handler = new ApiExceptionHandler();

    @Test
    void anUnreachableDatabaseIsARetryable503NotA500() {
        ResponseEntity<ProblemDetail> response =
                handler.storeUnavailable(new CannotGetJdbcConnectionException("Connection is not available"));

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
        assertThat(response.getHeaders().getFirst(HttpHeaders.RETRY_AFTER)).isEqualTo("2");
        assertThat(response.getBody().getProperties()).containsEntry("code", "store_unavailable");
    }

    @Test
    void aQueryTimeoutIsAlsoRetryable() {
        ResponseEntity<ProblemDetail> response = handler.storeUnavailable(new QueryTimeoutException("timed out"));

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
    }

    @Test
    void anApiExceptionKeepsItsStatusCodeAndRetryAfter() {
        ResponseEntity<ProblemDetail> response =
                handler.api(ApiException.unavailable("inventory_unavailable", "Inventory is briefly unavailable"));

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
        assertThat(response.getHeaders().getFirst(HttpHeaders.RETRY_AFTER)).isEqualTo("2");
        assertThat(response.getBody().getProperties()).containsEntry("code", "inventory_unavailable");
    }
}
