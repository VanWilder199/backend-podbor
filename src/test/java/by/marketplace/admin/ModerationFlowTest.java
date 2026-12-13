package by.marketplace.admin;

import by.marketplace.AbstractIntegrationTest;
import by.marketplace.TestNotificationSender;
import by.marketplace.admin.dto.AdminReportDetailDto;
import by.marketplace.admin.dto.DeleteReportRequest;
import by.marketplace.admin.dto.ModerationQueueItemDto;
import by.marketplace.admin.dto.ReviseReportRequest;
import by.marketplace.config.AppProperties;
import by.marketplace.jooq.tables.records.ReportRequestsRecord;
import by.marketplace.shared.exception.ErrorCode;
import by.marketplace.auth.service.JwtService;
import by.marketplace.car.AvByParser;
import by.marketplace.car.dto.CarParseData;
import by.marketplace.car.dto.SectionItemInput;
import by.marketplace.car.dto.UpdateConclusionRequest;
import by.marketplace.car.dto.UpdateSectionRequest;
import by.marketplace.car.enums.ItemStatus;
import by.marketplace.car.enums.ReportStatus;
import by.marketplace.inspector.dto.ConfirmUploadRequest;
import by.marketplace.inspector.dto.CreateReportResponse;
import by.marketplace.inspector.dto.MediaKind;
import by.marketplace.inspector.dto.PresignedUrlRequest;
import by.marketplace.inspector.dto.PresignedUrlResponse;
import by.marketplace.inspector.dto.RegisterCarReportRequest;
import by.marketplace.inspector.enums.InspectorStatus;
import by.marketplace.jooq.tables.records.ModerationLogRecord;
import by.marketplace.jooq.tables.records.ReportsRecord;
import by.marketplace.utils.AdminTestUtils;
import by.marketplace.utils.InspectorUtils;
import dev.samstevens.totp.exceptions.CodeGenerationException;
import org.jooq.DSLContext;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.OffsetDateTime;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;

import static by.marketplace.jooq.Tables.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;

/**
 * Интеграционные тесты модерации (admin/reports):
 * аутентификация, GET-эндпоинты и бизнес-логика approve / revise / delete.
 *
 * ФИКСТУРЫ (общие хелперы):
 *   - adminHeaders()           — JWT админа через реальный /admin/auth/login
 *   - createPendingReviewReport() — отчёт доведён до статуса pending_review
 *   - uploadAndConfirmVideo()  — пресайнд + PUT в MinIO + confirm
 */
public class ModerationFlowTest extends AbstractIntegrationTest {

    private static final String ADMIN_EMAIL = "admin@example.com";
    private static final String ADMIN_PASSWORD = "password";
    private static final String ADMIN_TOTP_SECRET = "secret";
    private static final long REPORT_PRICE_BYN = 150000L;

    private final TestRestTemplate restTemplate;
    private final DSLContext dsl;
    private final JwtService jwtService;
    private final PasswordEncoder passwordEncoder;
    private final TestNotificationSender notificationSender;
    private final AppProperties properties;

    @MockitoBean
    private AvByParser avByParser;

    @Autowired
    public ModerationFlowTest(TestRestTemplate restTemplate,
                              DSLContext dsl,
                              JwtService jwtService,
                              PasswordEncoder passwordEncoder, TestNotificationSender notificationSender,AppProperties properties) {
        this.restTemplate = restTemplate;
        this.dsl = dsl;
        this.jwtService = jwtService;
        this.passwordEncoder = passwordEncoder;
        this.notificationSender = notificationSender;
        this.properties = properties;
    }

    @BeforeEach
    void setUp() throws Exception {
        Mockito.when(avByParser.parse(anyString()))
                .thenReturn(new CarParseData("12345678901234567", "Toyota", "Camry", 2020));

        dsl.truncate(REPORTS).cascade().execute();
        dsl.truncate(CARS).cascade().execute();
        dsl.truncate(INSPECTORS).cascade().execute();
        dsl.truncate(ADMINS).cascade().execute();
        dsl.truncate(REPORT_REQUESTS).cascade().execute();
        dsl.truncate(USERS).cascade().execute();

        dsl.insertInto(INSPECTORS)
                .set(INSPECTORS.TELEGRAM_USER_ID, InspectorUtils.USER_ID)
                .set(INSPECTORS.FULL_NAME, InspectorUtils.FIRST_NAME)
                .set(INSPECTORS.PHONE, "375291234567")
                .set(INSPECTORS.EMAIL, "test@test.com")
                .set(INSPECTORS.STATUS, InspectorStatus.VERIFIED.getCode())
                .execute();

        dsl.insertInto(ADMINS)
                .set(ADMINS.EMAIL, ADMIN_EMAIL)
                .set(ADMINS.PASSWORD_HASH, passwordEncoder.encode(ADMIN_PASSWORD))
                .set(ADMINS.TOTP_SECRET, ADMIN_TOTP_SECRET)
                .execute();

        notificationSender.getMessages().clear();
    }

    // ------------------------------------------------------------------
    // Хелперы (фикстуры)
    // ------------------------------------------------------------------

    /** Логин админа через /admin/auth/login и возврат Bearer-заголовков. */
    private HttpHeaders adminHeaders() throws CodeGenerationException {
        return AdminTestUtils.adminHeaders(restTemplate, ADMIN_EMAIL, ADMIN_PASSWORD, ADMIN_TOTP_SECRET);
    }

    /** JWT с ролью BUYER — для проверки 403. */
    private HttpHeaders buyerHeaders() {
        String token = jwtService.generateAccessToken(UUID.randomUUID(), "buyer@example.com", "BUYER");

        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(token);
        return headers;
    }

    /** Регистрирует отчёт, заполняет секции, заливает видео, ставит вывод, отправляет на модерацию. */
    private UUID createPendingReviewReport() throws Exception {
        HttpHeaders inspectorHeaders = inspectorHeaders();

        var request = new RegisterCarReportRequest("https://cars.av.by/auto/toyota/camry/12345678901234567");
        ResponseEntity<CreateReportResponse> created = restTemplate.exchange(
                "/inspector/reports",
                HttpMethod.POST,
                new HttpEntity<>(request, inspectorHeaders),
                CreateReportResponse.class);

        assertThat(created.getStatusCode()).isEqualTo(HttpStatus.OK);
        UUID reportId = created.getBody().reportId();

        var sectionRequest = new UpdateSectionRequest(
                "test summary",
                List.of(new SectionItemInput("brakes", ItemStatus.BAD, "test"),
                        new SectionItemInput("engine", ItemStatus.OK, "test")));

        List<UUID> sectionIds = dsl.select(REPORT_SECTION.ID)
                .from(REPORT_SECTION)
                .where(REPORT_SECTION.REPORT_ID.eq(reportId))
                .fetch(REPORT_SECTION.ID);

        for (UUID sectionId : sectionIds) {
            ResponseEntity<Void> section = restTemplate.exchange(
                    "/inspector/reports/{reportId}/sections/{sectionId}",
                    HttpMethod.PUT,
                    new HttpEntity<>(sectionRequest, inspectorHeaders),
                    Void.class,
                    reportId, sectionId);
            assertThat(section.getStatusCode()).isEqualTo(HttpStatus.NO_CONTENT);
        }

        uploadAndConfirmVideo(reportId, inspectorHeaders);

        var conclusion = new UpdateConclusionRequest("Good condition overall", REPORT_PRICE_BYN);
        ResponseEntity<Void> conclusionResponse = restTemplate.exchange(
                "/inspector/reports/{reportId}/conclusion",
                HttpMethod.PUT,
                new HttpEntity<>(conclusion, inspectorHeaders),
                Void.class,
                reportId);
        assertThat(conclusionResponse.getStatusCode()).isEqualTo(HttpStatus.NO_CONTENT);

        ResponseEntity<Void> submit = restTemplate.exchange(
                "/inspector/reports/{reportId}/submit",
                HttpMethod.POST,
                new HttpEntity<>(inspectorHeaders),
                Void.class,
                reportId);
        assertThat(submit.getStatusCode()).isEqualTo(HttpStatus.NO_CONTENT);

        return reportId;
    }

    private HttpHeaders inspectorHeaders() throws Exception {
        String data = InspectorUtils.buildValidInitData(System.currentTimeMillis() / 1000, InspectorUtils.USER_ID);

        HttpHeaders headers = new HttpHeaders();
        headers.set("X-Telegram-Data", data);
        return headers;
    }

    private void uploadAndConfirmVideo(UUID reportId, HttpHeaders inspectorHeaders) {
        var presignedRequest = new PresignedUrlRequest(null, "clip.mp4", "video/mp4");
        ResponseEntity<PresignedUrlResponse> presigned = restTemplate.exchange(
                "/inspector/media/presigned-url/{reportId}",
                HttpMethod.POST,
                new HttpEntity<>(presignedRequest, inspectorHeaders),
                PresignedUrlResponse.class,
                reportId);
        assertThat(presigned.getStatusCode()).isEqualTo(HttpStatus.OK);

        HttpHeaders putHeaders = new HttpHeaders();
        putHeaders.setContentType(MediaType.parseMediaType("video/mp4"));
        byte[] fileBody = "fake-video-content".getBytes(StandardCharsets.UTF_8);

        ResponseEntity<Void> putResponse = restTemplate.exchange(
                URI.create(presigned.getBody().uploadUrl()),
                HttpMethod.PUT,
                new HttpEntity<>(fileBody, putHeaders),
                Void.class);
        assertThat(putResponse.getStatusCode()).isEqualTo(HttpStatus.OK);

        var confirmRequest = new ConfirmUploadRequest(null, presigned.getBody().s3Key(), MediaKind.VIDEO);
        ResponseEntity<Void> confirm = restTemplate.exchange(
                "/inspector/media/confirm-upload/{reportId}",
                HttpMethod.POST,
                new HttpEntity<>(confirmRequest, inspectorHeaders),
                Void.class,
                reportId);
        assertThat(confirm.getStatusCode()).isEqualTo(HttpStatus.NO_CONTENT);
    }

    // ------------------------------------------------------------------
    // Базовые тесты
    // ------------------------------------------------------------------

    @Test
    void queue_withoutToken_shouldReturnUnauthorized() {
        ResponseEntity<ProblemDetail> response = restTemplate.exchange(
                "/admin/reports/queue",
                HttpMethod.GET,
                HttpEntity.EMPTY,
                ProblemDetail.class);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(response.getBody().getProperties().get("errorCode")).isEqualTo(ErrorCode.UNAUTHORIZED.getCode());
    }

    @Test
    void queue_withBuyerJwt_shouldReturnForbidden() {
        ResponseEntity<ProblemDetail> response = restTemplate.exchange(
                "/admin/reports/queue",
                HttpMethod.GET,
                new HttpEntity<>(buyerHeaders()),
                ProblemDetail.class);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(response.getBody().getProperties().get("errorCode")).isEqualTo(ErrorCode.FORBIDDEN.getCode());

    }

    @Test
    void queue_withAdminJwt_shouldReturnPendingReviewReport() throws Exception {
        UUID reportId = createPendingReviewReport();

        ResponseEntity<ModerationQueueItemDto[]> response = restTemplate.exchange(
                "/admin/reports/queue",
                HttpMethod.GET,
                new HttpEntity<>(adminHeaders()),
                ModerationQueueItemDto[].class);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(response.getBody()).isNotNull();

        List<ModerationQueueItemDto> queue = Arrays.asList(response.getBody());
        assertThat(queue)
                .extracting(item -> item.report().id())
                .contains(reportId);

        ModerationQueueItemDto item = queue.stream()
                .filter(i -> i.report().id().equals(reportId))
                .findFirst()
                .orElseThrow();

        ReportsRecord report = dsl.selectFrom(REPORTS)
                .where(REPORTS.ID.eq(reportId))
                .fetchOne();

        assertThat(item.report().priceByn()).isEqualTo(REPORT_PRICE_BYN);
        assertThat(item.report().versionNo()).isEqualTo(1);
        assertThat(item.report().submittedAt()).isNotNull();
        assertThat(item.report().resubmitted()).isFalse();

        assertThat(item.car().id()).isEqualTo(report.getCarId());
        assertThat(item.car().vin()).isEqualTo("12345678901234567");
        assertThat(item.car().make()).isEqualTo("Toyota");
        assertThat(item.car().model()).isEqualTo("Camry");
        assertThat(item.car().year()).isEqualTo(2020);

        assertThat(item.inspector().id()).isEqualTo(report.getInspectorId());
        assertThat(item.inspector().fullName()).isEqualTo(InspectorUtils.FIRST_NAME);
        assertThat(item.inspector().status()).isNotBlank();
    }

    @Test
    void queue_afterRevisionAndResubmit_shouldMarkResubmitted() throws Exception {
        UUID reportId = createPendingReviewReport();

        restTemplate.exchange(
                "/admin/reports/{id}/revise",
                HttpMethod.POST,
                new HttpEntity<>(new ReviseReportRequest("Нужно больше фото"), adminHeaders()),
                Void.class,
                reportId);

        ResponseEntity<Void> submit = restTemplate.exchange(
                "/inspector/reports/{reportId}/submit",
                HttpMethod.POST,
                new HttpEntity<>(inspectorHeaders()),
                Void.class,
                reportId);
        assertThat(submit.getStatusCode()).isEqualTo(HttpStatus.NO_CONTENT);

        ResponseEntity<ModerationQueueItemDto[]> response = restTemplate.exchange(
                "/admin/reports/queue",
                HttpMethod.GET,
                new HttpEntity<>(adminHeaders()),
                ModerationQueueItemDto[].class);

        assertThat(Arrays.asList(response.getBody()))
                .filteredOn(i -> i.report().id().equals(reportId))
                .singleElement()
                .satisfies(i -> assertThat(i.report().resubmitted()).isTrue());
    }

    @Test
    void getReportDetail_withAdminJwt_shouldReturnReportAndEmptyHistory() throws Exception {
        UUID reportId = createPendingReviewReport();
        UUID reportId2 = createPendingReviewReport();

        UUID buyerId = dsl.insertInto(USERS)
                .set(USERS.EMAIL, "buyer@example.com")
                .returning(USERS.ID)
                .fetchOne(USERS.ID);

        insertPurchase(reportId, buyerId, "paid", "token1");
        insertPurchase(reportId2, buyerId, "pending", "token1");

        ResponseEntity<AdminReportDetailDto> response = restTemplate.exchange(
                "/admin/reports/{id}",
                HttpMethod.GET,
                new HttpEntity<>(adminHeaders()),
                AdminReportDetailDto.class,
                reportId);


        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        AdminReportDetailDto body = response.getBody();
        assertThat(body).isNotNull();
        assertThat(body.report()).isNotNull();
        assertThat(body.paidPurchasesCount()).isEqualTo(1);
        assertThat(body.history()).isEmpty();

        ReportsRecord report = dsl.selectFrom(REPORTS)
                .where(REPORTS.ID.eq(reportId))
                .fetchOne();

        assertThat(body.status()).isEqualTo(ReportStatus.PENDING_REVIEW.getCode());
        assertThat(body.versionNo()).isEqualTo(1);
        assertThat(body.inspectorId()).isEqualTo(report.getInspectorId());

        assertThat(body.createdAt()).isNotNull();
        assertThat(body.submittedAt()).isNotNull();
        assertThat(body.deletedAt()).isNull();

        assertThat(body.report().globalMedia()).hasSize(1);
        var video = body.report().globalMedia().get(0);
        assertThat(video.kind()).isEqualTo("VIDEO");
        assertThat(video.url()).isNotBlank().contains("reports/" + reportId + "/clip.mp4");

        var car = dsl.selectFrom(CARS)
                .where(CARS.ID.eq(report.getCarId()))
                .fetchOne();

        assertThat(body.car()).isNotNull();
        assertThat(body.car().id()).isEqualTo(car.getId());
        assertThat(body.car().vin()).isEqualTo(car.getVin());
        assertThat(body.car().make()).isEqualTo(car.getMake());
        assertThat(body.car().model()).isEqualTo(car.getModel());
        assertThat(body.car().year()).isEqualTo(car.getYear());
        assertThat(body.car().avbyListingUrl()).isEqualTo(car.getAvbyListingUrl());

        var inspector = dsl.selectFrom(INSPECTORS)
                .where(INSPECTORS.ID.eq(report.getInspectorId()))
                .fetchOne();

        assertThat(body.inspector()).isNotNull();
        assertThat(body.inspector().id()).isEqualTo(inspector.getId());
        assertThat(body.inspector().fullName()).isEqualTo(inspector.getFullName());
        assertThat(body.inspector().phone()).isEqualTo(inspector.getPhone());
        assertThat(body.inspector().email()).isEqualTo(inspector.getEmail());
        assertThat(body.inspector().status()).isEqualTo(inspector.getStatus());
        assertThat(body.company()).isNull();
    }

    @Test
    void getReportDetail_withInspectorCompany_shouldReturnCompany() throws Exception {
        UUID reportId = createPendingReviewReport();
        UUID inspectorId = dsl.select(REPORTS.INSPECTOR_ID)
                .from(REPORTS)
                .where(REPORTS.ID.eq(reportId))
                .fetchOne(REPORTS.INSPECTOR_ID);

        UUID companyId = dsl.insertInto(INSPECTOR_COMPANIES)
                .set(INSPECTOR_COMPANIES.NAME, "Test Company")
                .set(INSPECTOR_COMPANIES.CITY, "Minsk")
                .set(INSPECTOR_COMPANIES.LOGO_URL, "https://example.com/logo.png")
                .returning(INSPECTOR_COMPANIES.ID)
                .fetchOne(INSPECTOR_COMPANIES.ID);

        dsl.update(INSPECTORS)
                .set(INSPECTORS.COMPANY_ID, companyId)
                .where(INSPECTORS.ID.eq(inspectorId))
                .execute();

        ResponseEntity<AdminReportDetailDto> response = restTemplate.exchange(
                "/admin/reports/{id}",
                HttpMethod.GET,
                new HttpEntity<>(adminHeaders()),
                AdminReportDetailDto.class,
                reportId);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        var company = response.getBody().company();
        assertThat(company).isNotNull();
        assertThat(company.id()).isEqualTo(companyId);
        assertThat(company.name()).isEqualTo("Test Company");
        assertThat(company.city()).isEqualTo("Minsk");
        assertThat(company.logoUrl()).isEqualTo("https://example.com/logo.png");
    }

    @Test
    void getReportDetail_whenInspectorMissing_shouldReturnInspectorNotFound() throws Exception {
        UUID reportId = createPendingReviewReport();

        dsl.update(REPORTS)
                .set(REPORTS.INSPECTOR_ID, (UUID) null)
                .where(REPORTS.ID.eq(reportId))
                .execute();

        ResponseEntity<ProblemDetail> response = restTemplate.exchange(
                "/admin/reports/{id}",
                HttpMethod.GET,
                new HttpEntity<>(adminHeaders()),
                ProblemDetail.class,
                reportId);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(response.getBody().getProperties().get("errorCode"))
                .isEqualTo(ErrorCode.INSPECTOR_NOT_FOUND.toString());
    }

    @Test
    void getReportDetail_whenCarMissing_shouldReturnCarNotFound() throws Exception {
        UUID reportId = createPendingReviewReport();

        dsl.update(REPORTS)
                .set(REPORTS.CAR_ID, (UUID) null)
                .where(REPORTS.ID.eq(reportId))
                .execute();

        ResponseEntity<ProblemDetail> response = restTemplate.exchange(
                "/admin/reports/{id}",
                HttpMethod.GET,
                new HttpEntity<>(adminHeaders()),
                ProblemDetail.class,
                reportId);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(response.getBody().getProperties().get("errorCode"))
                .isEqualTo(ErrorCode.CAR_NOT_FOUND.toString());
    }

    @Test
    void approveReport_withAdminJwt_shouldPublishAndNotify() throws Exception {
        UUID reportId = createPendingReviewReport();

        // покупатель должен существовать ДО approve — approve читает report_requests внутри себя
        ReportsRecord report = dsl.selectFrom(REPORTS)
                .where(REPORTS.ID.eq(reportId))
                .fetchOne();

        UUID buyerId = dsl.insertInto(USERS)
                .set(USERS.EMAIL, "buyer@example.com")
                .returning(USERS.ID)
                .fetchOne(USERS.ID);

        dsl.insertInto(REPORT_REQUESTS)
                .set(REPORT_REQUESTS.CAR_ID, report.getCarId())
                .set(REPORT_REQUESTS.BUYER_ID, buyerId)
                .set(REPORT_REQUESTS.EMAIL, "buyer@example.com")
                .execute();

        ResponseEntity<Void> response = restTemplate.exchange(
                "/admin/reports/{id}/approve",
                HttpMethod.POST,
                new HttpEntity<>(adminHeaders()),
                Void.class,
                reportId);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);

        ReportsRecord approved = dsl.selectFrom(REPORTS)
                .where(REPORTS.ID.eq(reportId))
                .fetchOne();

        ModerationLogRecord moderationLog = dsl.selectFrom(MODERATION_LOG)
                .where(MODERATION_LOG.REPORT_ID.eq(reportId))
                .fetchOne();

        assertThat(approved.getStatus()).isEqualTo(ReportStatus.PUBLISHED.getCode());
        assertThat(moderationLog.getAction()).isEqualTo("approve");
        assertThat(moderationLog.getReportId()).isEqualTo(reportId);

        String carUrl = properties.frontendUrl() + "/cars/" + report.getCarId();

        assertThat(notificationSender.getMessages()).containsExactly(
                "test@test.com: Ваш отчёт одобрен и опубликован: " + carUrl,
                "buyer@example.com: Ваш запрос на отчёт был одобрен: " + carUrl
        );
    }

    @Test
    void  approveReport_shouldMarkRequestsNotified_andNotNotifyTwice() throws Exception {
        UUID reportId = createPendingReviewReport();

        // покупатель должен существовать ДО approve — approve читает report_requests внутри себя
        ReportsRecord report = dsl.selectFrom(REPORTS)
                .where(REPORTS.ID.eq(reportId))
                .fetchOne();

        UUID buyerId = dsl.insertInto(USERS)
                .set(USERS.EMAIL, "buyer@example.com")
                .returning(USERS.ID)
                .fetchOne(USERS.ID);

        UUID buyerId2 = dsl.insertInto(USERS)
                .set(USERS.EMAIL, "buyer2@example.com")
                .returning(USERS.ID)
                .fetchOne(USERS.ID);

        dsl.insertInto(REPORT_REQUESTS)
                .set(REPORT_REQUESTS.CAR_ID, report.getCarId())
                .set(REPORT_REQUESTS.BUYER_ID, buyerId)
                .set(REPORT_REQUESTS.EMAIL, "buyer@example.com")
                .execute();

        dsl.insertInto(REPORT_REQUESTS)
                .set(REPORT_REQUESTS.CAR_ID, report.getCarId())
                .set(REPORT_REQUESTS.BUYER_ID, buyerId2)
                .set(REPORT_REQUESTS.EMAIL, "buyer2@example.com")
                .execute();

        ResponseEntity<AdminReportDetailDto> detailBefore = restTemplate.exchange(
                "/admin/reports/{id}",
                HttpMethod.GET,
                new HttpEntity<>(adminHeaders()),
                AdminReportDetailDto.class,
                reportId);

        assertThat(detailBefore.getBody().waitingBuyersCount()).isEqualTo(2);

        ResponseEntity<Void> response = restTemplate.exchange(
                "/admin/reports/{id}/approve",
                HttpMethod.POST,
                new HttpEntity<>(adminHeaders()),
                Void.class,
                reportId);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);

        ReportsRecord approved = dsl.selectFrom(REPORTS)
                .where(REPORTS.ID.eq(reportId))
                .fetchOne();

        var reportRequests = dsl.selectFrom(REPORT_REQUESTS)
                .where(REPORT_REQUESTS.CAR_ID.eq(report.getCarId()))
                .fetch();

        ModerationLogRecord moderationLog = dsl.selectFrom(MODERATION_LOG)
                .where(MODERATION_LOG.REPORT_ID.eq(reportId))
                .fetchOne();

        assertThat(reportRequests).hasSize(2);
        reportRequests.forEach(r -> assertThat(r.getNotifiedAt()).isNotNull());

        assertThat(approved.getStatus()).isEqualTo(ReportStatus.PUBLISHED.getCode());
        assertThat(moderationLog.getAction()).isEqualTo("approve");
        assertThat(moderationLog.getReportId()).isEqualTo(reportId);

        String carUrl = properties.frontendUrl() + "/cars/" + report.getCarId();

        assertThat(notificationSender.getMessages()).containsExactlyInAnyOrder(
                "test@test.com: Ваш отчёт одобрен и опубликован: " + carUrl,
                "buyer@example.com: Ваш запрос на отчёт был одобрен: " + carUrl,
                "buyer2@example.com: Ваш запрос на отчёт был одобрен: " + carUrl
        );

        ResponseEntity<AdminReportDetailDto> response2 = restTemplate.exchange(
                "/admin/reports/{id}",
                HttpMethod.GET,
                new HttpEntity<>(adminHeaders()),
                AdminReportDetailDto.class,
                reportId);

        assertThat(response2.getBody().waitingBuyersCount()).isZero();

        // второй отчёт по той же машине: уже уведомлённым покупателям письма повторно не уходят
        notificationSender.getMessages().clear();

        UUID secondReportId = createPendingReviewReport();
        ReportsRecord secondReport = dsl.selectFrom(REPORTS)
                .where(REPORTS.ID.eq(secondReportId))
                .fetchOne();
        assertThat(secondReport.getCarId()).isEqualTo(report.getCarId());

        ResponseEntity<Void> secondApprove = restTemplate.exchange(
                "/admin/reports/{id}/approve",
                HttpMethod.POST,
                new HttpEntity<>(adminHeaders()),
                Void.class,
                secondReportId);

        assertThat(secondApprove.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(notificationSender.getMessages()).containsExactly(
                "test@test.com: Ваш отчёт одобрен и опубликован: " + carUrl
        );
    }

    @Test
    void approveReport_secondApprove_shouldReturnConflict() throws Exception {
        UUID reportId = createPendingReviewReport();

        ResponseEntity<Void> first = restTemplate.exchange(
                "/admin/reports/{id}/approve",
                HttpMethod.POST,
                new HttpEntity<>(adminHeaders()),
                Void.class,
                reportId);
        assertThat(first.getStatusCode()).isEqualTo(HttpStatus.OK);

        ResponseEntity<ProblemDetail> second = restTemplate.exchange(
                "/admin/reports/{id}/approve",
                HttpMethod.POST,
                new HttpEntity<>(adminHeaders()),
                ProblemDetail.class,
                reportId);

        assertThat(second.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(second.getBody().getProperties().get("errorCode"))
                .isEqualTo(ErrorCode.REPORT_NOT_PENDING_REVIEW.toString());
    }

    @Test
    void reviseReport_shouldSetRevisionRequired_allowEditing_andResubmit() throws Exception {
        UUID reportId = createPendingReviewReport();

        ResponseEntity<Void> revise = restTemplate.exchange(
                "/admin/reports/{id}/revise",
                HttpMethod.POST,
                new HttpEntity<>(new ReviseReportRequest("Нужно больше фото"), adminHeaders()),
                Void.class,
                reportId);

        assertThat(revise.getStatusCode()).isEqualTo(HttpStatus.OK);

        // статус -> revision_required
        String status = dsl.select(REPORTS.STATUS).from(REPORTS)
                .where(REPORTS.ID.eq(reportId))
                .fetchOne(REPORTS.STATUS);
        assertThat(status).isEqualTo(ReportStatus.REVISION_REQUIRED.getCode());

        // причина сохранилась в moderation_log
        ModerationLogRecord log = dsl.selectFrom(MODERATION_LOG)
                .where(MODERATION_LOG.REPORT_ID.eq(reportId))
                .fetchOne();
        assertThat(log.getAction()).isEqualTo("revise");
        assertThat(log.getReason()).isEqualTo("Нужно больше фото");

        // инспектор получил уведомление с причиной
        assertThat(notificationSender.getMessages()).containsExactly(
                "test@test.com: Отчёт требует правок: Нужно больше фото"
        );

        // requireEditableReport пропускает revision_required -> правка проходит
        HttpHeaders inspectorHeaders = inspectorHeaders();
        var conclusion = new UpdateConclusionRequest("Updated conclusion", 200000L);
        ResponseEntity<Void> edit = restTemplate.exchange(
                "/inspector/reports/{reportId}/conclusion",
                HttpMethod.PUT,
                new HttpEntity<>(conclusion, inspectorHeaders),
                Void.class,
                reportId);
        assertThat(edit.getStatusCode()).isEqualTo(HttpStatus.NO_CONTENT);

        // повторный submit снова переводит в pending_review
        ResponseEntity<Void> submit = restTemplate.exchange(
                "/inspector/reports/{reportId}/submit",
                HttpMethod.POST,
                new HttpEntity<>(inspectorHeaders),
                Void.class,
                reportId);
        assertThat(submit.getStatusCode()).isEqualTo(HttpStatus.NO_CONTENT);

        String resubmitted = dsl.select(REPORTS.STATUS).from(REPORTS)
                .where(REPORTS.ID.eq(reportId))
                .fetchOne(REPORTS.STATUS);
        assertThat(resubmitted).isEqualTo(ReportStatus.PENDING_REVIEW.getCode());
    }

    @Test
    void deleteReport_shouldSoftDelete_hiddenFromInspector_visibleToAdmin() throws Exception {
        UUID reportId = createPendingReviewReport();

        ResponseEntity<Void> delete = restTemplate.exchange(
                "/admin/reports/{id}/delete",
                HttpMethod.POST,
                new HttpEntity<>(new DeleteReportRequest("Мошенничество"), adminHeaders()),
                Void.class,
                reportId);

        assertThat(delete.getStatusCode()).isEqualTo(HttpStatus.OK);

        // soft delete: deleted_at проставлен, статус не меняется
        OffsetDateTime deletedAt = dsl.select(REPORTS.DELETED_AT).from(REPORTS)
                .where(REPORTS.ID.eq(reportId))
                .fetchOne(REPORTS.DELETED_AT);
        assertThat(deletedAt).isNotNull();

        // инспектор больше не видит отчёт
        HttpHeaders inspectorHeaders = inspectorHeaders();
        ResponseEntity<ProblemDetail> inspectorGet = restTemplate.exchange(
                "/inspector/reports/{reportId}",
                HttpMethod.GET,
                new HttpEntity<>(inspectorHeaders),
                ProblemDetail.class,
                reportId);
        assertThat(inspectorGet.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(inspectorGet.getBody().getProperties().get("errorCode"))
                .isEqualTo(ErrorCode.REPORT_NOT_FOUND.toString());

        // админ видит отчёт для аудита
        ResponseEntity<AdminReportDetailDto> adminGet = restTemplate.exchange(
                "/admin/reports/{id}",
                HttpMethod.GET,
                new HttpEntity<>(adminHeaders()),
                AdminReportDetailDto.class,
                reportId);
        assertThat(adminGet.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(adminGet.getBody().deletedAt()).isNotNull();

        // инспектор получил уведомление о удалении
        assertThat(notificationSender.getMessages()).containsExactly(
                "test@test.com: Ваш отчёт удалён: Мошенничество"
        );

        // повторный delete -> 409
        ResponseEntity<ProblemDetail> secondDelete = restTemplate.exchange(
                "/admin/reports/{id}/delete",
                HttpMethod.POST,
                new HttpEntity<>(new DeleteReportRequest("again"), adminHeaders()),
                ProblemDetail.class,
                reportId);
        assertThat(secondDelete.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(secondDelete.getBody().getProperties().get("errorCode"))
                .isEqualTo(ErrorCode.REPORT_ALREADY_DELETED.toString());
    }

    private UUID insertPurchase(UUID reportId, UUID buyerId, String status, String token) {
        return dsl.insertInto(PURCHASES)
                .set(PURCHASES.REPORT_ID, reportId)
                .set(PURCHASES.BUYER_ID, buyerId)
                .set(PURCHASES.STATUS, status)
                .set(PURCHASES.AMOUNT_BYN, 100000L)
                .set(PURCHASES.BEPAID_CHECKOUT_TOKEN, token)
                .returning(PURCHASES.ID)
                .fetchOne(PURCHASES.ID);
    }

}