package by.marketplace.inspector;

import by.marketplace.AbstractIntegrationTest;
import by.marketplace.car.AvByParser;
import by.marketplace.car.dto.CarParseData;
import by.marketplace.inspector.dto.CreateReportResponse;
import by.marketplace.inspector.dto.InspectorDto;
import by.marketplace.inspector.dto.RegisterCarReportRequest;
import by.marketplace.inspector.dto.RegisterInspectorRequest;
import by.marketplace.inspector.enums.InspectorStatus;
import by.marketplace.shared.exception.ErrorCode;
import by.marketplace.utils.InspectorUtils;
import org.jooq.DSLContext;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.http.*;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import static by.marketplace.jooq.Tables.INSPECTORS;
import static by.marketplace.jooq.Tables.CARS;
import static by.marketplace.jooq.Tables.REPORTS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;

/**
 * B-03: гейт доступа по статусу подборщика (InspectorStatusFilter).
 * Покрывает: lifecycle-ручки не гейтятся, verified пропускается,
 * no-auth → 401, неизвестный статус в БД → fail-closed 403.
 */
public class InspectorStatusGateTest extends AbstractIntegrationTest {

    private static final String AVBY_URL = "https://cars.av.by/auto/toyota/camry/12345678901234567";

    private final TestRestTemplate restTemplate;
    private final DSLContext dsl;

    @MockitoBean
    private AvByParser avByParser;

    @Autowired
    public InspectorStatusGateTest(TestRestTemplate restTemplate, DSLContext dsl) {
        this.restTemplate = restTemplate;
        this.dsl = dsl;
    }

    @BeforeEach
    void setUp() {
        Mockito.when(avByParser.parse(anyString()))
                .thenReturn(new CarParseData("12345678901234567", "Toyota", "Camry", 2020));
        dsl.truncate(INSPECTORS).cascade().execute();
        dsl.truncate(CARS).cascade().execute();
    }

    private void insertInspector(String status) {
        var data = new RegisterInspectorRequest(InspectorUtils.FIRST_NAME, "+375291234567", "test@test.com");
        dsl.insertInto(INSPECTORS)
                .set(INSPECTORS.TELEGRAM_USER_ID, InspectorUtils.USER_ID)
                .set(INSPECTORS.FULL_NAME, data.fullName())
                .set(INSPECTORS.PHONE, data.phone())
                .set(INSPECTORS.EMAIL, data.email())
                .set(INSPECTORS.STATUS, status)
                .execute();
    }

    private HttpHeaders validHeaders() throws Exception {
        HttpHeaders headers = new HttpHeaders();
        headers.set("X-Telegram-Data",
                InspectorUtils.buildValidInitData(System.currentTimeMillis() / 1000, InspectorUtils.USER_ID));
        return headers;
    }

    @Test
    void pendingInspector_lifecycleEndpointsStillWork() throws Exception {
        insertInspector(InspectorStatus.PENDING.getCode());

        ResponseEntity<InspectorDto> response = restTemplate.exchange(
                "/inspector/",
                HttpMethod.GET,
                new HttpEntity<>(validHeaders()),
                InspectorDto.class
        );

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(response.getBody().fullName()).isEqualTo(InspectorUtils.FIRST_NAME);
    }

    @Test
    void verifiedInspector_canCreateReport() throws Exception {
        insertInspector(InspectorStatus.VERIFIED.getCode());

        var request = new RegisterCarReportRequest(AVBY_URL);

        ResponseEntity<CreateReportResponse> response = restTemplate.exchange(
                "/inspector/reports",
                HttpMethod.POST,
                new HttpEntity<>(request, validHeaders()),
                CreateReportResponse.class
        );

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(response.getBody().reportId()).isNotNull();
        assertThat(dsl.fetchCount(REPORTS)).isEqualTo(1);
    }

    @Test
    void noAuth_reportEndpoint_returns401() throws Exception {
        var request = new RegisterCarReportRequest(AVBY_URL);

        ResponseEntity<ProblemDetail> response = restTemplate.exchange(
                "/inspector/reports",
                HttpMethod.POST,
                new HttpEntity<>(request), // без X-Telegram-Data
                ProblemDetail.class
        );

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(response.getBody().getProperties().get("errorCode"))
                .isEqualTo(ErrorCode.UNAUTHORIZED.getCode());
    }

    @Test
    void unknownStatusInDb_failClosed_returnsNotVerified() throws Exception {
        insertInspector("approved"); // значение, которого нет в enum

        var request = new RegisterCarReportRequest(AVBY_URL);

        ResponseEntity<ProblemDetail> response = restTemplate.exchange(
                "/inspector/reports",
                HttpMethod.POST,
                new HttpEntity<>(request, validHeaders()),
                ProblemDetail.class
        );

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(response.getBody().getProperties().get("errorCode"))
                .isEqualTo(ErrorCode.INSPECTOR_NOT_VERIFIED.getCode());
    }
}