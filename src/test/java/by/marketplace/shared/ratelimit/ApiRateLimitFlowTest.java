package by.marketplace.shared.ratelimit;

import by.marketplace.AbstractIntegrationTest;
import org.jooq.DSLContext;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;

import java.net.URI;

import static org.assertj.core.api.Assertions.assertThat;

public class ApiRateLimitFlowTest extends AbstractIntegrationTest {
    private final TestRestTemplate restTemplate;
    private final DSLContext dsl;

    @Autowired
    public ApiRateLimitFlowTest(TestRestTemplate restTemplate, DSLContext dsl) {
        this.restTemplate = restTemplate;
        this.dsl = dsl;
    }

    @BeforeEach
    void setUp() {
        dsl.truncate("rate_limits").cascade().execute();
    }

    @Test
    void reportsView_sixtyFirstRequest_returnsTooManyRequestsWithRetryAfter() {
        URI uri = URI.create("/reports/view?token=bogus-token");

        for (int i = 0; i < 60; i++) {
            ResponseEntity<ProblemDetail> response = restTemplate.getForEntity(uri, ProblemDetail.class);
            assertThat(response.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        }

        ResponseEntity<ProblemDetail> blocked = restTemplate.getForEntity(uri, ProblemDetail.class);

        assertThat(blocked.getStatusCode()).isEqualTo(HttpStatus.TOO_MANY_REQUESTS);
        assertThat(blocked.getHeaders().getFirst("Retry-After")).isEqualTo("60");
    }

    @Test
    void nonRateLimitedPath_isNotBlocked() {
        URI uri = URI.create("/admin/me");

        for (int i = 0; i < 61; i++) {
            ResponseEntity<ProblemDetail> response = restTemplate.getForEntity(uri, ProblemDetail.class);
            assertThat(response.getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        }
    }
}